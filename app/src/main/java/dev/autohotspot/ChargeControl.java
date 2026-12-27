package dev.autohotspot;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Vendor charging-control nodes are not standardized. This helper scans the
 * power_supply class, common vendor battery classes and a shallow device tree
 * for binary enable/disable nodes, current-limit nodes, standard charge
 * thresholds and charge behaviour. Every candidate and write error is exposed
 * to the diagnostics so a "no node" result can be distinguished from a
 * read-only/SELinux failure.
 *
 * The state is normalized to "chargingAllowed" before it leaves root.
 */
final class ChargeControl {
    private static final String[] EXTRA_DIRS = {
        "/sys/class/qcom-battery",
        "/sys/class/qcom-charger",
        "/sys/class/charger",
        "/sys/class/charge_pump",
        "/sys/class/battery"
    };

    private static final String[] CONTROL_KEYWORDS = {
        "charging_enabled", "charge_enabled", "charger_enabled",
        "enable_charging", "charging_enable", "charge_enable", "enable_charge",
        "chg_enable", "charger_enable", "input_suspend",
        "charge_disable", "charging_disabled", "disable_charging",
        "disable_charge", "charge_stop", "stop_charging", "charge_control"
    };

    private static final String[] EXCLUDED_KEYWORDS = {
        "capacity", "counter", "full", "design", "now", "voltage", "temp",
        "time", "energy", "resistance", "cycle", "health", "technology",
        "model", "serial", "status", "online", "present", "type", "scope",
        "usb_type", "protocol", "max_voltage", "constant_charge", "current_max"
    };

    private static final String[] PREFERRED_DIRS = {
        "battery", "main", "usb", "dc", "charger", "bms", "qcom"
    };

    private enum Kind {
        ENABLE, DISABLE, LIMIT, CHARGE_LIMIT, CURRENT,
        THRESHOLD_END, THRESHOLD_START, BEHAVIOR, UNKNOWN
    }

    private static final class Candidate {
        final File file;
        final Kind kind;
        final boolean activeLow;
        final boolean writable;
        final int score;
        String value;

        Candidate(File file, Kind kind, boolean activeLow, boolean writable, int score, String value) {
            this.file = file;
            this.kind = kind;
            this.activeLow = activeLow;
            this.writable = writable;
            this.score = score;
            this.value = value;
        }

        String mode() {
            switch (kind) {
                case THRESHOLD_END: return "charge_control_end_threshold";
                case THRESHOLD_START: return "charge_control_start_threshold";
                case BEHAVIOR: return "charge_behaviour";
                case LIMIT: return "current_limit";
                case CHARGE_LIMIT: return "charge_control_limit";
                case CURRENT: return "constant_charge_current";
                case DISABLE: return activeLow ? "active_low_disable" : "disable";
                case ENABLE: return activeLow ? "active_low_enable" : "enable";
                default: return "unknown";
            }
        }
    }

    private static final class Scan {
        final List<Candidate> candidates = new ArrayList<>();
        final JSONArray dirs = new JSONArray();
        final JSONObject entries = new JSONObject();
    }

    private static String cachedPath;
    private static Kind cachedKind;
    private static long revision;

    private static String savedEndPath;
    private static String savedStartPath;
    private static String savedBehaviorPath;
    private static Integer savedEndThreshold;
    private static Integer savedStartThreshold;
    private static String savedBehavior;

    private static final int SAFETY_RESUME_AT = 10;
    private static final int FALLBACK_CHARGE_CURRENT_UA = 1_000_000;
    private static final int FALLBACK_INPUT_CURRENT_UA = 1_100_000;
    private static final File STORE_DIR = new File("/data/adb/mcpe_charge");
    private static final File ORIG_CURRENT_FILE = new File(STORE_DIR, "orig_ichg");
    private static final File ORIG_INPUT_FILE = new File(STORE_DIR, "orig_iin");
    private static final File ORIG_LIMIT_FILE = new File(STORE_DIR, "orig_limit");
    private static Integer persistedCurrent;
    private static Integer persistedInput;
    private static Integer persistedLimit;

    private ChargeControl() { }

    static synchronized JSONObject status(boolean enabled, Integer level, Boolean plugged,
                                         int stopAt, int resumeAt) throws JSONException {
        Scan scan = scan();
        JSONObject result = buildStatus(scan, level, plugged, stopAt, resumeAt, "hold", null);
        applyStatusPolicy(result, enabled, level, plugged, stopAt, resumeAt);
        return result;
    }

    static synchronized JSONObject applyPolicy(boolean enabled, Integer level, Boolean plugged,
                                              int stopAt, int resumeAt) throws JSONException {
        Scan scan = scan();
        JSONArray attempts = new JSONArray();
        if (plugged != null && !plugged) {
            JSONObject offline = buildStatus(scan, level, plugged, stopAt, resumeAt,
                "offline", null, attempts);
            offline.put("chargerConnected", false);
            offline.put("supported", hasWritableChargeControl(scan));
            offline.put("policyEnabled", enabled);
            offline.put("reason", "未连接充电器，已跳过充电节点写入；插入后自动应用当前策略");
            return offline;
        }
        JSONObject result = applyUnisocChargeManager(
            scan, enabled, level, plugged, stopAt, resumeAt, attempts);
        if (result == null) {
            result = applyThreshold(scan, enabled, level, plugged, stopAt, resumeAt, attempts);
        }
        if (result == null) {
            result = applyBehavior(scan, enabled, level, plugged, stopAt, resumeAt, attempts);
        }
        if (result == null) {
            result = applyBinary(scan, enabled, level, plugged, stopAt, resumeAt, attempts);
        }
        if (result == null) {
            result = buildStatus(scan, level, plugged, stopAt, resumeAt,
                "unsupported", "未找到可写的充电控制节点，厂商可能锁定了充电控制");
        }
        result.put("attempts", attempts);
        return result;
    }

    static synchronized JSONObject setChargingAllowed(boolean allowed) throws JSONException {
        return applyPolicy(allowed, null, null, 80, 20);
    }

    /**
     * Unisoc/Spreadtrum charger-manager on the ZTE 7552N periodically restores
     * its own policy. The reference module therefore keeps rewriting the
     * percentage limit and, while high, forces BQ2560x/battery charge current
     * to zero. The original microamp current is persisted for restore.
     */
    private static JSONObject applyUnisocChargeManager(Scan scan, boolean enabled, Integer level,
                                                      Boolean plugged, int stopAt, int resumeAt,
                                                      JSONArray attempts) throws JSONException {
        Candidate limit = first(scan.candidates, Kind.CHARGE_LIMIT);
        List<Candidate> currentNodes = new ArrayList<>();
        List<Candidate> inputNodes = new ArrayList<>();
        for (Candidate candidate : scan.candidates) {
            if (candidate.kind == Kind.CURRENT) currentNodes.add(candidate);
            if (candidate.kind == Kind.LIMIT
                && candidate.file.getName().equals("input_current_limit")) {
                inputNodes.add(candidate);
            }
        }
        if (limit == null && currentNodes.isEmpty() && inputNodes.isEmpty()) return null;

        boolean online = plugged != null && plugged;
        boolean high = enabled && online && level != null && level >= stopAt;
        boolean low = level != null
            && (level <= resumeAt || level <= SAFETY_RESUME_AT);
        boolean restore = !enabled || low;

        String action;
        if (!enabled) action = "resume-off";
        else if (high) action = "pause";
        else if (low) action = "resume-low";
        else action = "hold";

        String error = null;
        JSONArray warnings = new JSONArray();
        if (limit != null && limit.writable) {
            Integer current = readInt(limit.file);
            Integer desired = null;
            if (restore) {
                desired = restoreLimit();
            } else if (online && level != null && level > resumeAt) {
                // This vendor exposes charge_control_limit in microamps while the
                // charger-manager also accepts the reference module's 80% stop command.
                // It is therefore written as the percentage value on every poll.
                desired = stopAt;
            }
            if (desired != null && (current == null || current != desired)) {
                saveLimitOriginal(current, stopAt);
                String writeError = writeVerified(limit, String.valueOf(desired), attempts, false);
                if (writeError != null) error = writeError;
            }
        }

        for (Candidate currentNode : currentNodes) {
            if (!currentNode.writable) continue;
            Integer current = readInt(currentNode.file);
            Integer desired = null;
            if (high) {
                saveCurrentOriginal(current);
                desired = 0;
            } else if (restore || (enabled && online && current != null && current == 0)) {
                desired = restoreCurrent();
            }
            if (desired != null && (current == null || current != desired)) {
                String writeError = writeVerified(currentNode, String.valueOf(desired), attempts, false);
                if (writeError != null && error == null) error = writeError;
            }
        }

        // The Unisoc charger manager can leave input_current_limit at zero after
        // the high-SOC policy runs. Restoring ICHG alone is then insufficient.
        for (Candidate inputNode : inputNodes) {
            if (!inputNode.writable) continue;
            Integer current = readInt(inputNode.file);
            if (current != null && current > 100_000) saveInputOriginal(current);
            if (current != null && current < 0) continue;

            Integer desired = null;
            if (restore || (enabled && online && !high
                && current != null && current == 0)) {
                desired = restoreInput();
            }
            if (desired != null && (current == null || current != desired)) {
                String writeError = writeVerified(inputNode, String.valueOf(desired), attempts, false);
                if (writeError != null && error == null) error = writeError;
            }
        }

        collectWarnings(attempts, warnings);
        if (error != null) {
            return failure(scan, level, plugged, stopAt, resumeAt,
                "write-failed", error, attempts);
        }

        Integer afterCurrent = batteryCurrentUa();
        boolean chargeFlowing = isChargingCurrent(afterCurrent);
        JSONObject result = buildStatus(scan, level, plugged, stopAt, resumeAt, action, null, attempts);
        result.put("supported", hasWritableChargeControl(scan));
        result.put("policyEnabled", enabled);
        result.put("controlEffective", !high || !chargeFlowing);
        result.put("enabled", !high);
        result.put("paused", high && !chargeFlowing);
        result.put("chargingPaused", high && !chargeFlowing);
        if (enabled && online && level != null && level > resumeAt) {
            result.put("configured", true);
            result.put("policyArmed", true);
        }
        if (high && chargeFlowing) {
            result.put("readbackMismatch", true);
            result.put("reason", "停充指令已写入，但电池仍有约 "
                + (afterCurrent == null ? "未知" : (afterCurrent / 1000) + "mA")
                + " 充电电流；厂商充电管理可能正在接管，应用会继续重试");
        } else if (high) {
            result.put("reason", "已停止电池充电，外部供电保持接入");
        } else if (warnings.length() > 0) {
            result.put("readbackMismatch", true);
            result.put("warnings", warnings);
            result.put("reason", "控制值已写入；充电管理可能动态调整电流/限额，应用会持续按策略重试");
        } else if (!enabled) {
            result.put("reason", "智能充电已关闭，正在恢复原厂充电电流");
        }
        return result;
    }

    private static void applyStatusPolicy(JSONObject result, boolean enabled, Integer level,
                                          Boolean plugged, int stopAt, int resumeAt)
            throws JSONException {
        boolean online = Boolean.TRUE.equals(plugged);
        boolean high = enabled && online && level != null && level >= stopAt;
        boolean low = online && level != null
            && (level <= resumeAt || level <= SAFETY_RESUME_AT);
        Integer current = batteryCurrentUa();
        boolean chargeFlowing = isChargingCurrent(current);

        result.put("supported", hasWritableChargeControl(scan()));
        result.put("policyEnabled", enabled);
        result.put("controlEffective", !high || !chargeFlowing);
        result.put("enabled", !high);
        result.put("paused", high && !chargeFlowing);
        result.put("chargingPaused", high && !chargeFlowing);
        result.put("policyArmed", enabled && online && level != null && level > resumeAt);

        if (!online) {
            result.put("reason", "未连接充电器；插入后自动应用当前策略");
        } else if (high && chargeFlowing) {
            result.put("reason", "停充指令持续重试中，但电池仍有约 "
                + (current == null ? "未知" : (current / 1000) + "mA") + " 充电电流");
        } else if (high) {
            result.put("reason", "已停止电池充电，外部供电保持接入");
        } else if (low) {
            result.put("reason", "已到恢复电量，充电策略正在恢复");
        } else if (enabled) {
            result.put("reason", "智能充电运行中，达到 " + stopAt + "% 后停止");
        } else {
            result.put("reason", "智能充电已关闭，使用原厂充电策略");
        }
    }

    private static boolean hasWritableChargeControl(Scan scan) {
        for (Candidate candidate : scan.candidates) {
            if (candidate.writable && candidate.kind != Kind.UNKNOWN) return true;
        }
        return false;
    }

    private static Integer batteryCurrentUa() {
        return readInt(new File("/sys/class/power_supply/battery/current_now"));
    }

    private static boolean isChargingCurrent(Integer currentUa) {
        // A small positive residual can be measurement noise or the charger's
        // standby current. 50mA is well above the reported idle values.
        return currentUa != null && currentUa > 50_000;
    }

    private static JSONObject applyThreshold(Scan scan, boolean enabled, Integer level,
                                            Boolean plugged, int stopAt, int resumeAt,
                                            JSONArray attempts) throws JSONException {
        Candidate end = first(scan.candidates, Kind.THRESHOLD_END);
        Candidate start = first(scan.candidates, Kind.THRESHOLD_START);
        if (end == null && start == null) return null;

        String error = null;
        boolean changed = false;
        if (end != null && end.writable) {
            Integer current = readInt(end.file);
            int desired = enabled ? stopAt : restoreEnd();
            saveEndOriginal(end, current, stopAt);
            if (current == null || current != desired) {
                error = writeVerified(end, String.valueOf(desired), attempts);
                changed = true;
                if (error != null) return failure(scan, level, plugged, stopAt, resumeAt,
                    "write-failed", error, attempts);
            }
        }
        if (start != null && start.writable) {
            Integer current = readInt(start.file);
            int desired = enabled ? resumeAt : restoreStart();
            saveStartOriginal(start, current, resumeAt);
            if (current == null || current != desired) {
                String writeError = writeVerified(start, String.valueOf(desired), attempts);
                changed = true;
                if (writeError != null) {
                    error = writeError;
                    // The end threshold may already have been applied; report the
                    // partial failure without pretending the whole policy succeeded.
                    return failure(scan, level, plugged, stopAt, resumeAt,
                        "write-failed", error, attempts);
                }
            }
        }

        String action = enabled
            ? (changed ? "configure-threshold" : "hold")
            : (changed ? "restore-threshold" : "hold");
        return buildStatus(scan, level, plugged, stopAt, resumeAt, action, error, attempts);
    }

    private static JSONObject applyBehavior(Scan scan, boolean enabled, Integer level,
                                            Boolean plugged, int stopAt, int resumeAt,
                                            JSONArray attempts) throws JSONException {
        Candidate behavior = first(scan.candidates, Kind.BEHAVIOR);
        if (behavior == null) return null;

        String current = read(behavior.file);
        String desired = current;
        String action = "hold";
        if (enabled) {
            boolean high = plugged != null && plugged && level != null && level >= stopAt;
            boolean low = level != null && level <= resumeAt;
            if (high) {
                desired = "inhibit-charge";
                action = "pause";
            } else if (low && "inhibit-charge".equals(current)) {
                desired = restoreBehavior();
                action = "resume";
            }
        } else if ("inhibit-charge".equals(current) || "force-discharge".equals(current)) {
            desired = restoreBehavior();
            action = "resume-off";
        }

        if (desired == null || desired.equals(current)) {
            return buildStatus(scan, level, plugged, stopAt, resumeAt, action, null, attempts);
        }
        saveBehaviorOriginal(behavior, current);
        String error = writeVerified(behavior, desired, attempts);
        if (error != null) {
            return failure(scan, level, plugged, stopAt, resumeAt, "write-failed", error, attempts);
        }
        return buildStatus(scan, level, plugged, stopAt, resumeAt, action, null, attempts);
    }

    private static JSONObject applyBinary(Scan scan, boolean enabled, Integer level,
                                         Boolean plugged, int stopAt, int resumeAt,
                                         JSONArray attempts) throws JSONException {
        Candidate selected = choose(scan.candidates, cachedPath);
        if (selected == null || selected.kind == Kind.LIMIT
            || selected.kind == Kind.CURRENT || selected.kind == Kind.CHARGE_LIMIT
            || selected.kind == Kind.UNKNOWN
            || selected.kind == Kind.THRESHOLD_END || selected.kind == Kind.THRESHOLD_START
            || selected.kind == Kind.BEHAVIOR) {
            return null;
        }

        Boolean currentAllowed = normalize(selected.value, selected);
        boolean targetAllowed;
        String action;
        if (!enabled) {
            targetAllowed = true;
            action = currentAllowed != null && !currentAllowed ? "resume-off" : "hold";
        } else if (level == null || plugged == null || !plugged) {
            // Do not guess from a percentage when the charger is absent or unknown.
            targetAllowed = currentAllowed == null ? true : currentAllowed;
            action = "hold";
        } else if (level >= stopAt) {
            targetAllowed = false;
            action = currentAllowed == null || currentAllowed ? "pause" : "hold";
        } else if (level <= resumeAt) {
            targetAllowed = true;
            action = currentAllowed != null && !currentAllowed ? "resume-low" : "hold";
        } else {
            targetAllowed = currentAllowed == null ? true : currentAllowed;
            action = "hold";
        }

        if (action.equals("hold") || targetAllowed == currentAllowed) {
            return buildStatus(scan, level, plugged, stopAt, resumeAt, action, null, attempts);
        }

        String lastError = "充电节点写入失败";
        boolean wrote = false;
        for (Candidate candidate : scan.candidates) {
            if (candidate.kind == Kind.LIMIT || candidate.kind == Kind.CURRENT
                || candidate.kind == Kind.CHARGE_LIMIT
                || candidate.kind == Kind.THRESHOLD_END
                || candidate.kind == Kind.THRESHOLD_START
                || candidate.kind == Kind.BEHAVIOR) {
                continue;
            }
            if (!candidate.writable) continue;
            String value = candidate.activeLow
                ? (targetAllowed ? "0" : "1")
                : (targetAllowed ? "1" : "0");
            String error = writeVerified(candidate, value, attempts);
            if (error == null) {
                cachedPath = candidate.file.getAbsolutePath();
                cachedKind = candidate.kind;
                revision++;
                wrote = true;
                break;
            }
            lastError = error;
        }

        if (!wrote) {
            return failure(scan, level, plugged, stopAt, resumeAt,
                "write-failed", lastError, attempts);
        }
        return buildStatus(scan, level, plugged, stopAt, resumeAt, action, null, attempts);
    }

    private static JSONObject buildStatus(Scan scan, Integer level, Boolean plugged,
                                         int stopAt, int resumeAt, String action,
                                         String writeError) throws JSONException {
        return buildStatus(scan, level, plugged, stopAt, resumeAt, action, writeError, null);
    }

    private static JSONObject buildStatus(Scan scan, Integer level, Boolean plugged,
                                         int stopAt, int resumeAt, String action,
                                         String writeError, JSONArray attempts) throws JSONException {
        Candidate end = first(scan.candidates, Kind.THRESHOLD_END);
        Candidate start = first(scan.candidates, Kind.THRESHOLD_START);
        Candidate behavior = first(scan.candidates, Kind.BEHAVIOR);
        Candidate selected = choose(scan.candidates, cachedPath);
        if (selected == null) {
            for (Candidate candidate : scan.candidates) {
                if (candidate.writable && candidate.kind != Kind.LIMIT) {
                    selected = candidate;
                    break;
                }
            }
        }

        JSONObject result = base(scan);
        result.put("uid", android.os.Process.myUid())
            .put("selinux", read("/proc/self/attr/current"))
            .put("enforcing", read("/sys/fs/selinux/enforce"))
            .put("action", action)
            .put("stopThreshold", end == null || readInt(end.file) == null
                ? JSONObject.NULL : readInt(end.file))
            .put("resumeThreshold", start == null || readInt(start.file) == null
                ? JSONObject.NULL : readInt(start.file));

        if (attempts != null) result.put("attempts", attempts);

        if (end != null) {
            Integer endValue = readInt(end.file);
            Integer startValue = start == null ? null : readInt(start.file);
            String batteryStatus = readBatteryStatus(end);
            boolean configured = endValue != null && endValue > 0 && endValue <= stopAt + 2;
            boolean allowed = inferAllowed(level, plugged, endValue, startValue, batteryStatus);
            boolean thresholdWritable = (end != null && end.writable)
                || (start != null && start.writable);
            result.put("mode", "threshold")
                .put("path", end != null ? end.file.getAbsolutePath()
                    : start == null ? JSONObject.NULL : start.file.getAbsolutePath())
                .put("batteryStatus", batteryStatus == null ? JSONObject.NULL : batteryStatus)
                .put("configured", configured)
                .put("protectionActive", configured && !allowed)
                .put("supported", thresholdWritable)
                .put("enabled", allowed)
                .put("paused", !allowed)
                .put("revision", revision);
            if (!thresholdWritable) {
                result.put("reason", "找到充电阈值节点，但 root 写入被拒绝（SELinux 或厂商只读保护）");
            } else if (writeError != null) {
                result.put("reason", writeError);
            }
            return result;
        }

        if (behavior != null) {
            String value = read(behavior.file);
            boolean allowed = !"inhibit-charge".equalsIgnoreCase(value)
                && !"force-discharge".equalsIgnoreCase(value);
            result.put("mode", "charge_behaviour")
                .put("path", behavior.file.getAbsolutePath())
                .put("raw", value == null ? JSONObject.NULL : value)
                .put("configured", "inhibit-charge".equalsIgnoreCase(value))
                .put("protectionActive", !allowed)
                .put("supported", behavior.writable)
                .put("enabled", allowed)
                .put("paused", !allowed)
                .put("revision", revision);
            if (!behavior.writable) {
                result.put("reason", "找到 charge_behaviour 节点，但 root 写入被拒绝");
            } else if (writeError != null) {
                result.put("reason", writeError);
            }
            return result;
        }

        if (selected == null) {
            boolean hasNode = !scan.candidates.isEmpty();
            result.put("supported", false)
                .put("enabled", true)
                .put("paused", false)
                .put("revision", revision)
                .put("reason", hasNode
                    ? "找到充电相关节点，但没有可写的充电开关或阈值节点"
                    : "未在常见电源节点中找到充电控制文件，厂商可能使用私有充电服务");
            return result;
        }

        String value = read(selected.file);
        Integer numericValue = readInt(selected.file);
        Boolean allowed = normalize(value, selected);
        boolean writableControl = selected.writable && selected.kind != Kind.LIMIT
            && selected.kind != Kind.UNKNOWN;
        boolean percentChargeLimit = selected.kind == Kind.CHARGE_LIMIT
            && numericValue != null && numericValue >= 0 && numericValue <= 100;
        boolean configured = Boolean.FALSE.equals(allowed)
            || (percentChargeLimit && numericValue != null
                && numericValue >= Math.max(1, stopAt - 2));
        result.put("mode", selected.mode())
            .put("path", selected.file.getAbsolutePath())
            .put("raw", value == null ? JSONObject.NULL : value.trim())
            .put("configured", configured)
            .put("protectionActive", Boolean.FALSE.equals(allowed))
            .put("supported", writableControl)
            .put("enabled", allowed == null ? true : allowed)
            .put("paused", allowed == null ? false : !allowed)
            .put("revision", revision);
        if (!selected.writable) {
            result.put("reason", "找到充电节点，但 root 写入被拒绝（SELinux、文件权限或厂商只读保护）");
        } else if (selected.kind == Kind.LIMIT) {
            result.put("reason", "仅找到电流限制节点；为避免写入未知单位或最小值，暂未自动控制");
        } else if (writeError != null) {
            result.put("reason", writeError);
        }
        return result;
    }

    private static JSONObject failure(Scan scan, Integer level, Boolean plugged,
                                     int stopAt, int resumeAt, String action,
                                     String error, JSONArray attempts) throws JSONException {
        JSONObject result = buildStatus(scan, level, plugged, stopAt, resumeAt,
            action, error, attempts);
        result.put("supported", false).put("applied", false);
        if (!result.has("reason") || result.optString("reason").isEmpty()) {
            result.put("reason", error);
        }
        return result;
    }

    private static boolean inferAllowed(Integer level, Boolean plugged, Integer end,
                                        Integer start, String batteryStatus) {
        if (plugged == null || !plugged || level == null || end == null) return true;
        if (end >= 1 && end <= 100 && level >= end) return false;
        if (start != null && start >= 0 && start <= 100 && level <= start) return true;
        if (batteryStatus != null) {
            String status = batteryStatus.toLowerCase(Locale.ROOT);
            if (status.contains("not charging") || status.contains("discharging")) return false;
        }
        return true;
    }

    private static String readBatteryStatus(Candidate candidate) {
        File parent = candidate.file.getParentFile();
        if (parent == null) return null;
        return read(new File(parent, "status"));
    }

    private static JSONObject base(Scan scan) throws JSONException {
        int writable = 0;
        JSONArray candidates = new JSONArray();
        for (Candidate candidate : scan.candidates) {
            if (candidate.writable) writable++;
            JSONObject item = new JSONObject();
            item.put("path", candidate.file.getAbsolutePath())
                .put("mode", candidate.mode())
                .put("kind", candidate.kind.name().toLowerCase(Locale.ROOT))
                .put("writable", candidate.writable)
                .put("score", candidate.score)
                .put("value", candidate.value == null ? JSONObject.NULL : candidate.value.trim());
            candidates.put(item);
        }
        JSONObject result = new JSONObject()
            .put("ok", true)
            .put("scanned", scan.candidates.size())
            .put("writable", writable)
            .put("powerSupplies", scan.dirs)
            .put("entries", scan.entries)
            .put("candidates", candidates)
            .put("revision", revision);
        JSONObject telemetry = new JSONObject();
        File battery = new File("/sys/class/power_supply/battery");
        String[] batteryKeys = {
            "status", "capacity", "current_now", "current_avg", "voltage_now",
            "voltage_avg", "online", "charge_type", "health", "temp"
        };
        for (String key : batteryKeys) {
            String value = read(new File(battery, key));
            telemetry.put(key, value == null ? JSONObject.NULL : value.trim());
        }
        for (String supply : new String[]{"ac", "usb", "bq2560x_charger", "interface"}) {
            File dir = new File("/sys/class/power_supply", supply);
            String online = read(new File(dir, "online"));
            String status = read(new File(dir, "status"));
            if (online != null || status != null) {
                JSONObject supplyState = new JSONObject();
                if (online != null) supplyState.put("online", online.trim());
                if (status != null) supplyState.put("status", status.trim());
                telemetry.put(supply, supplyState);
            }
        }
        result.put("batteryTelemetry", telemetry);
        return result;
    }

    private static Scan scan() throws JSONException {
        Scan scan = new Scan();
        Set<String> visited = new HashSet<>();
        List<File> roots = new ArrayList<>();

        File powerSupply = new File("/sys/class/power_supply");
        File[] supplies = powerSupply.listFiles();
        if (supplies != null) {
            for (File supply : supplies) {
                if (supply.isDirectory()) {
                    scan.dirs.put(supply.getName());
                    roots.add(supply);
                }
            }
        } else {
            for (String name : new String[]{"battery", "usb", "main", "dc"}) {
                File dir = new File(powerSupply, name);
                if (dir.isDirectory()) {
                    scan.dirs.put(name);
                    roots.add(dir);
                }
            }
        }
        for (String extra : EXTRA_DIRS) {
            File dir = new File(extra);
            if (dir.isDirectory()) {
                scan.dirs.put(dir.getName());
                roots.add(dir);
            }
        }

        for (File root : roots) {
            walk(root, 2, scan, visited);
        }
        scan.candidates.sort(Comparator.comparingInt((Candidate c) -> c.score).reversed());
        return scan;
    }

    private static void walk(File dir, int depth, Scan scan, Set<String> visited) {
        if (dir == null || !dir.isDirectory() || depth < 0) return;
        String canonical;
        try {
            canonical = dir.getCanonicalPath();
        } catch (Exception ignored) {
            canonical = dir.getAbsolutePath();
        }
        if (!visited.add(canonical)) return;

        File[] children = dir.listFiles();
        if (children == null) return;

        if (depth >= 1 && scan.entries.length() < 96) {
            JSONArray names = new JSONArray();
            int count = 0;
            for (File child : children) {
                if (count++ >= 160) break;
                names.put(child.getName());
            }
            try {
                scan.entries.put(canonical, names);
            } catch (JSONException ignored) {
                // Diagnostics must not break charging control.
            }
        }

        for (File child : children) {
            if (child.isDirectory()) {
                walk(child, depth - 1, scan, visited);
            } else if (child.isFile() && isControlName(child.getName())) {
                String name = child.getName().toLowerCase(Locale.ROOT);
                Kind kind = kindOf(name);
                String value = read(child);
                boolean activeLow = kind == Kind.DISABLE;
                boolean writable = child.canWrite();
                int dirScore = 0;
                String parent = child.getParentFile() == null ? ""
                    : child.getParentFile().getName().toLowerCase(Locale.ROOT);
                for (int i = 0; i < PREFERRED_DIRS.length; i++) {
                    if (parent.contains(PREFERRED_DIRS[i])) {
                        dirScore = PREFERRED_DIRS.length - i;
                        break;
                    }
                }
                int kindScore;
                switch (kind) {
                    case THRESHOLD_END:
                    case THRESHOLD_START:
                    case BEHAVIOR: kindScore = 22; break;
                    case CHARGE_LIMIT:
                    case CURRENT: kindScore = 24; break;
                    case ENABLE:
                    case DISABLE: kindScore = 18; break;
                    case LIMIT: kindScore = 8; break;
                    default: kindScore = 4; break;
                }
                int valueScore = normalize(value, kind, activeLow) == null ? 0 : 4;
                int score = dirScore * 2 + kindScore + valueScore + (writable ? 10 : 0);
                scan.candidates.add(new Candidate(child, kind, activeLow, writable, score, value));
            }
        }
    }

    private static boolean isControlName(String raw) {
        String name = raw.toLowerCase(Locale.ROOT);
        if (isThreshold(name) || isBehavior(name) || isLimit(name)
            || isChargeLimit(name) || isCurrentOverride(name)) {
            return true;
        }
        if (name.contains("current") && !name.contains("limit")) return false;
        for (String excluded : EXCLUDED_KEYWORDS) {
            if (name.contains(excluded)) return false;
        }
        for (String keyword : CONTROL_KEYWORDS) {
            if (name.contains(keyword)) return true;
        }
        return name.contains("charge") && (name.contains("enable") || name.contains("disable")
            || name.contains("suspend") || name.contains("stop") || name.contains("limit"));
    }

    private static boolean isThreshold(String name) {
        return name.contains("end_threshold") || name.contains("stop_threshold")
            || name.contains("start_threshold");
    }

    private static boolean isBehavior(String name) {
        return name.contains("charge_behaviour") || name.contains("charge_behavior");
    }

    private static boolean isLimit(String name) {
        return name.contains("current_limit")
            || (name.contains("current") && name.contains("limit"));
    }

    private static boolean isChargeLimit(String name) {
        return name.contains("charge_control_limit")
            || name.contains("charge_limit")
            || name.contains("battery_limit");
    }

    private static boolean isCurrentOverride(String name) {
        // current_max is a hardware ceiling, not the active charge-current setpoint.
        return !name.contains("current_max")
            && (name.equals("constant_charge_current")
            || name.contains("constant_charge_current")
            || name.equals("charge_current"));
    }

    private static Kind kindOf(String name) {
        if (name.contains("end_threshold") || name.contains("stop_threshold")) {
            return Kind.THRESHOLD_END;
        }
        if (name.contains("start_threshold")) return Kind.THRESHOLD_START;
        if (isBehavior(name)) return Kind.BEHAVIOR;
        if (isCurrentOverride(name)) return Kind.CURRENT;
        if (isChargeLimit(name)) return Kind.CHARGE_LIMIT;
        if (isLimit(name)) return Kind.LIMIT;
        if (name.contains("suspend") || name.contains("disable") || name.contains("stop")
            || name.endsWith("_off") || name.contains("charge_off")) {
            return Kind.DISABLE;
        }
        if (name.contains("enable")) return Kind.ENABLE;
        return Kind.UNKNOWN;
    }

    private static Candidate first(List<Candidate> candidates, Kind kind) {
        for (Candidate candidate : candidates) {
            if (candidate.kind == kind && candidate.writable) return candidate;
        }
        for (Candidate candidate : candidates) {
            if (candidate.kind == kind) return candidate;
        }
        return null;
    }

    private static Candidate choose(List<Candidate> candidates, String path) {
        if (path != null) {
            for (Candidate candidate : candidates) {
                if (path.equals(candidate.file.getAbsolutePath())) return candidate;
            }
        }
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    private static Boolean normalize(String raw, Candidate candidate) {
        return normalize(raw, candidate.kind, candidate.activeLow);
    }

    private static Boolean normalize(String raw, Kind kind, boolean activeLow) {
        if (raw == null) return null;
        String value = raw.trim().toLowerCase(Locale.ROOT);
        Boolean numeric;
        switch (value) {
            case "1":
            case "enable":
            case "enabled":
            case "on":
            case "true":
                numeric = Boolean.TRUE;
                break;
            case "0":
            case "disable":
            case "disabled":
            case "off":
            case "false":
                numeric = Boolean.FALSE;
                break;
            default:
                numeric = null;
                break;
        }
        if (numeric != null) {
            if (activeLow) return !numeric;
            return numeric;
        }
        if (kind == Kind.BEHAVIOR) {
            if (value.contains("inhibit") || value.contains("force-discharge")) return Boolean.FALSE;
            if (value.equals("auto") || value.contains("normal")) return Boolean.TRUE;
        }
        if (kind == Kind.THRESHOLD_END || kind == Kind.THRESHOLD_START
            || kind == Kind.LIMIT || kind == Kind.CHARGE_LIMIT
            || kind == Kind.CURRENT) {
            Integer number = parseInt(raw);
            if (number == null) return null;
            return number > 0;
        }
        return null;
    }

    private static Integer readInt(File file) {
        return parseInt(read(file));
    }

    private static Integer parseInt(String raw) {
        if (raw == null) return null;
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void saveCurrentOriginal(Integer current) {
        if (current == null || current <= 100_000) return;
        if (persistedCurrent != null && persistedCurrent > 0) return;
        Integer stored = loadPositive(ORIG_CURRENT_FILE);
        if (stored != null) {
            persistedCurrent = stored;
            return;
        }
        persistedCurrent = current;
        writeStored(ORIG_CURRENT_FILE, current);
    }

    private static void saveInputOriginal(Integer current) {
        if (current == null || current <= 100_000) return;
        if (persistedInput != null && persistedInput > 0) return;
        Integer stored = loadPositive(ORIG_INPUT_FILE);
        if (stored != null) {
            persistedInput = stored;
            return;
        }
        persistedInput = current;
        writeStored(ORIG_INPUT_FILE, current);
    }

    private static void saveLimitOriginal(Integer current, int highThreshold) {
        if (current == null || current == highThreshold || current == 0) return;
        if (persistedLimit != null) return;
        Integer stored = loadInteger(ORIG_LIMIT_FILE);
        if (stored != null) {
            persistedLimit = stored;
            return;
        }
        persistedLimit = current;
        writeStored(ORIG_LIMIT_FILE, current);
    }

    private static int restoreCurrent() {
        if (persistedCurrent == null) {
            persistedCurrent = loadPositive(ORIG_CURRENT_FILE);
        }
        return persistedCurrent == null ? FALLBACK_CHARGE_CURRENT_UA : persistedCurrent;
    }

    private static int restoreInput() {
        if (persistedInput == null) {
            persistedInput = loadPositive(ORIG_INPUT_FILE);
        }
        return persistedInput == null ? FALLBACK_INPUT_CURRENT_UA : persistedInput;
    }

    private static int restoreLimit() {
        // ZTE/Unisoc exposes this node in microamps and its charger-manager can
        // keep a zero input/current gate after the high-SOC policy runs. A true
        // percentage threshold node is handled by the dedicated threshold path;
        // for this current-limit node, zero is not a reliable "unlimited" value.
        if (persistedLimit != null && persistedLimit > 100) return persistedLimit;
        Integer stored = loadInteger(ORIG_LIMIT_FILE);
        if (stored != null && stored > 100) {
            persistedLimit = stored;
            return stored;
        }
        return FALLBACK_INPUT_CURRENT_UA;
    }

    private static Integer loadPositive(File file) {
        Integer value = loadInteger(file);
        return value != null && value > 0 ? value : null;
    }

    private static Integer loadInteger(File file) {
        if (file == null || !file.isFile()) return null;
        String raw = read(file);
        if (raw == null) return null;
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void writeStored(File file, int value) {
        try {
            if (!STORE_DIR.exists() && !STORE_DIR.mkdirs()) return;
            try (java.io.FileWriter writer = new java.io.FileWriter(file, false)) {
                writer.write(String.valueOf(value));
            }
        } catch (Exception ignored) {
            // The in-memory fallback still allows this run to restore charging.
        }
    }

    private static String writeVerified(Candidate candidate, String expected,
                                        JSONArray attempts) throws JSONException {
        return writeVerified(candidate, expected, attempts, true);
    }

    private static String writeVerified(Candidate candidate, String expected,
                                        JSONArray attempts, boolean exactReadback)
            throws JSONException {
        String error = null;
        try (FileOutputStream out = new FileOutputStream(candidate.file)) {
            out.write(expected.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (Exception writeError) {
            error = writeError.getMessage() == null
                ? writeError.getClass().getSimpleName() : writeError.getMessage();
        }

        String actual = error == null ? read(candidate.file) : null;
        String readbackError = null;
        if (error == null) {
            if (actual == null) {
                readbackError = "写入后无法回读节点";
            } else if (isNumeric(expected) && isNumeric(actual.trim())) {
                int requested = Integer.parseInt(expected.trim());
                int readback = Integer.parseInt(actual.trim());
                if (Math.abs(requested - readback) > 2) {
                    readbackError = "写入后回读值不一致：" + actual.trim();
                }
            } else if (!actual.trim().equalsIgnoreCase(expected.trim())) {
                readbackError = "写入后回读值不一致：" + actual.trim();
            }
        }
        if (readbackError != null && exactReadback) error = readbackError;

        JSONObject attempt = new JSONObject();
        attempt.put("path", candidate.file.getAbsolutePath())
            .put("kind", candidate.kind.name().toLowerCase(Locale.ROOT))
            .put("requested", expected)
            .put("actual", actual == null ? JSONObject.NULL : actual.trim())
            .put("error", error == null ? JSONObject.NULL : error);
        if (readbackError != null && !exactReadback) {
            attempt.put("warning", readbackError);
        }
        attempts.put(attempt);
        if (error == null) {
            cachedPath = candidate.file.getAbsolutePath();
            cachedKind = candidate.kind;
            revision++;
        }
        return error;
    }

    private static void collectWarnings(JSONArray attempts, JSONArray warnings) throws JSONException {
        for (int i = 0; i < attempts.length(); i++) {
            JSONObject attempt = attempts.optJSONObject(i);
            if (attempt == null) continue;
            String warning = attempt.optString("warning", "");
            if (!warning.isEmpty()) {
                warnings.put(attempt.optString("path", "charge node") + ": " + warning);
            }
        }
    }

    private static boolean isNumeric(String value) {
        if (value == null) return false;
        try {
            Integer.parseInt(value.trim());
            return true;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static void saveEndOriginal(Candidate candidate, Integer current, int stopAt) {
        if (!candidate.file.getAbsolutePath().equals(savedEndPath)) {
            savedEndPath = candidate.file.getAbsolutePath();
            savedEndThreshold = current != null && current != stopAt ? current : null;
        }
    }

    private static void saveStartOriginal(Candidate candidate, Integer current, int resumeAt) {
        if (!candidate.file.getAbsolutePath().equals(savedStartPath)) {
            savedStartPath = candidate.file.getAbsolutePath();
            savedStartThreshold = current != null && current != resumeAt ? current : null;
        }
    }

    private static void saveBehaviorOriginal(Candidate candidate, String current) {
        if (!candidate.file.getAbsolutePath().equals(savedBehaviorPath)) {
            savedBehaviorPath = candidate.file.getAbsolutePath();
            savedBehavior = current;
        }
    }

    private static int restoreEnd() {
        return savedEndThreshold == null ? 100 : savedEndThreshold;
    }

    private static int restoreStart() {
        return savedStartThreshold == null ? 0 : savedStartThreshold;
    }

    private static String restoreBehavior() {
        return savedBehavior == null || savedBehavior.trim().isEmpty()
            ? "auto" : savedBehavior.trim();
    }

    private static String read(String path) {
        return read(new File(path));
    }

    private static String read(File file) {
        try {
            byte[] buffer = new byte[128];
            try (var input = new java.io.FileInputStream(file)) {
                int count = input.read(buffer);
                return count <= 0 ? "" : new String(buffer, 0, count, StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
            return null;
        }
    }
}
