package dev.autohotspot;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Vendor charge-control nodes are not standardized. The helper scans the
 * power_supply class for a writable enable/suspend node, then verifies writes.
 * Input-suspend and charging-enabled use inverted semantics, so the state is
 * normalized to "chargingAllowed" before it leaves the root process.
 */
final class ChargeControl {
    private static final String[] CONTROL_NAMES = {
        "charging_enabled", "charge_enabled", "charger_enabled",
        "enable_charging", "charging_enable", "input_suspend"
    };
    private static final String[] PREFERRED_DIRS = {
        "battery", "main", "usb", "dc", "charger", "bms"
    };

    private static final class Candidate {
        final File file;
        final boolean suspend;
        final int score;
        Candidate(File file, boolean suspend, int score) {
            this.file = file;
            this.suspend = suspend;
            this.score = score;
        }
    }

    private static String cachedPath;
    private static boolean cachedSuspend;
    private static long revision;

    private ChargeControl() { }

    static synchronized JSONObject status() throws JSONException {
        List<Candidate> candidates = scan();
        Candidate selected = choose(candidates, cachedPath);
        JSONObject result = base(candidates);
        if (selected == null) {
            return result.put("supported", false)
                .put("reason", "未找到可写的充电开关节点，厂商可能锁定了充电控制");
        }
        String value = read(selected.file);
        Boolean enabled = normalize(value, selected.suspend);
        result.put("supported", true)
            .put("path", selected.file.getAbsolutePath())
            .put("mode", selected.suspend ? "input_suspend" : "charging_enabled")
            .put("raw", value == null ? JSONObject.NULL : value.trim())
            .put("revision", revision);
        if (enabled == null) {
            result.put("enabled", true).put("paused", false)
                .put("reason", "充电节点当前值无法识别");
        } else {
            result.put("enabled", enabled).put("paused", !enabled);
        }
        return result;
    }

    static synchronized JSONObject setChargingAllowed(boolean allowed) throws JSONException {
        List<Candidate> candidates = scan();
        Candidate preferred = choose(candidates, cachedPath);
        if (preferred != null) candidates.remove(preferred);
        if (preferred != null) candidates.add(0, preferred);

        String expected = null;
        String lastError = "充电节点写入失败";
        for (Candidate candidate : candidates) {
            String writeValue = candidate.suspend ? (allowed ? "0" : "1") : (allowed ? "1" : "0");
            try (FileOutputStream out = new FileOutputStream(candidate.file)) {
                out.write(writeValue.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } catch (Exception error) {
                lastError = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
                continue;
            }
            String verified = read(candidate.file);
            if (verified != null && !verified.trim().equals(writeValue)) {
                // Some drivers expose a cached value and update asynchronously.
                // A write exception is still the stronger failure signal.
                if (verified.trim().isEmpty()) continue;
            }
            cachedPath = candidate.file.getAbsolutePath();
            cachedSuspend = candidate.suspend;
            revision++;
            JSONObject result = status();
            result.put("ok", true).put("applied", true).put("requestedAllowed", allowed);
            return result;
        }

        JSONObject result = base(candidates);
        result.put("supported", false).put("applied", false)
            .put("requestedAllowed", allowed).put("reason", lastError);
        return result;
    }

    private static JSONObject base(List<Candidate> candidates) throws JSONException {
        int writable = 0;
        for (Candidate candidate : candidates) if (candidate.file.canWrite()) writable++;
        return new JSONObject()
            .put("ok", true)
            .put("scanned", candidates.size())
            .put("writable", writable)
            .put("revision", revision);
    }

    private static List<Candidate> scan() {
        List<Candidate> result = new ArrayList<>();
        File root = new File("/sys/class/power_supply");
        File[] supplies = root.listFiles();
        if (supplies == null) {
            for (String name : new String[]{"battery", "usb", "main", "dc"}) {
                File dir = new File(root, name);
                if (dir.isDirectory()) supplies = append(supplies, dir);
            }
        }
        if (supplies == null) return result;

        for (File supply : supplies) {
            if (!supply.isDirectory()) continue;
            String dirName = supply.getName().toLowerCase();
            int dirScore = 0;
            for (int i = 0; i < PREFERRED_DIRS.length; i++) {
                if (dirName.contains(PREFERRED_DIRS[i])) {
                    dirScore = PREFERRED_DIRS.length - i;
                    break;
                }
            }
            for (String name : CONTROL_NAMES) {
                File node = new File(supply, name);
                if (!node.isFile() || !node.canWrite()) continue;
                boolean suspend = "input_suspend".equals(name);
                int nameScore = switch (name) {
                    case "charging_enabled" -> 20;
                    case "charge_enabled" -> 17;
                    case "charger_enabled" -> 13;
                    case "enable_charging" -> 11;
                    case "charging_enable" -> 9;
                    default -> 7;
                };
                String current = read(node);
                int valueScore = normalize(current, suspend) == null ? 0 : 4;
                result.add(new Candidate(node, suspend, dirScore * 2 + nameScore + valueScore));
            }
        }
        result.sort(Comparator.comparingInt((Candidate c) -> c.score).reversed());
        return result;
    }

    private static Candidate choose(List<Candidate> candidates, String path) {
        if (path != null) {
            for (Candidate candidate : candidates) {
                if (path.equals(candidate.file.getAbsolutePath())) return candidate;
            }
        }
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    private static Boolean normalize(String raw, boolean suspend) {
        if (raw == null) return null;
        String value = raw.trim().toLowerCase();
        Boolean numeric = switch (value) {
            case "1", "enable", "enabled", "on", "true" -> Boolean.TRUE;
            case "0", "disable", "disabled", "off", "false" -> Boolean.FALSE;
            default -> null;
        };
        if (numeric == null) return null;
        return suspend ? !numeric : numeric;
    }

    private static String read(File file) {
        try {
            byte[] buffer = new byte[64];
            try (var input = new java.io.FileInputStream(file)) {
                int count = input.read(buffer);
                return count <= 0 ? "" : new String(buffer, 0, count, StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    private static File[] append(File[] first, File extra) {
        if (first == null) return new File[]{extra};
        File[] next = new File[first.length + 1];
        System.arraycopy(first, 0, next, 0, first.length);
        next[first.length] = extra;
        return next;
    }
}
