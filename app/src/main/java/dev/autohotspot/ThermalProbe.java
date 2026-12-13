package dev.autohotspot;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SoC temperature probe shared by the app process and the root helper.
 *
 * Chain of custody: thermal sysfs (plus hwmon) first, then the Thermal HAL dump
 * when running as root. Every failure returns {@code celsius: null} together with
 * a {@code reason} and the zone table that was actually seen, so the panel can
 * print a dash and the diagnostics report can explain why instead of guessing.
 */
public final class ThermalProbe {
    private ThermalProbe() { }

    private static final String THERMAL = "/sys/class/thermal";
    private static final String HWMON = "/sys/class/hwmon";
    private static final String[] PREFERRED = { "usr", "cpu", "soc", "tsens", "ap-therm", "ap_therm", "cluster", "big", "little", "mtktscpu", "silver", "gold" };
    // Threshold zones ("cpu-hw-trip-1" and friends) publish a fixed 95/105 floor, not a
    // reading; they were being picked as the SoC temperature on Xiaomi ROMs.
    private static final String[] REJECTED = { "battery", "charger", "usb", "gpu", "skin", "back", "front", "flash", "pa-", "wifi", "cam", "disp", "quiet", "bcl", "vbat",
            "trip", "crit", "thresh", "limit", "warn", "shutdown", "alert", "cool" };
    private static final Pattern VALUE = Pattern.compile("mValue=(-?[0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern NAME = Pattern.compile("mName=([A-Za-z0-9_.\\-]+)");
    private static final Pattern TYPE = Pattern.compile("mType=([A-Za-z0-9_.\\-]+)");

    /** @param includeHals allow shelling out to dumpsys; false keeps the app process cheap. */
    public static JSONObject read(boolean includeHals) {
        JSONObject result = new JSONObject();
        JSONArray seen = new JSONArray();
        Reading sysfs = fromSysfs(seen);
        if (sysfs != null) return describe(result, sysfs.celsius, "sysfs:" + sysfs.name, null, seen);
        String reason = seen.length() == 0 ? "没有可读的 thermal/hwmon 节点" : "节点存在但没有匹配到 CPU 角色";
        if (includeHals) {
            Reading hal = fromThermalService(seen);
            if (hal != null) return describe(result, hal.celsius, "thermalservice:" + hal.name, null, seen);
            reason = reason + "；Thermal HAL 也没有 CPU 条目";
        }
        return describe(result, null, "unavailable", reason, seen);
    }

    private static JSONObject describe(JSONObject target, Double celsius, String source, String reason, JSONArray seen) {
        try {
            target.put("ok", true);
            target.put("celsius", celsius == null ? JSONObject.NULL : Math.round(celsius * 10.0) / 10.0);
            target.put("source", source);
            if (reason != null) target.put("reason", reason);
            target.put("zones", seen);
        } catch (Exception ignored) { }
        return target;
    }

    private static final class Reading {
        final double celsius;
        final String name;
        Reading(double celsius, String name) { this.celsius = celsius; this.name = name; }
    }

    private static Reading fromSysfs(JSONArray seen) {
        Reading best = null;
        int bestScore = 0;
        Reading hottest = null;
        for (File zone : listZones()) {
            String type = readText(new File(zone, "type"));
            String name = type != null ? type : zone.getName();
            Double celsius = parseTemp(readText(new File(zone, "temp")));
            if (celsius == null) continue;
            note(seen, name, celsius);
            String lower = name.toLowerCase(Locale.ROOT);
            if (containsAny(lower, REJECTED)) continue;
            if (hottest == null || celsius > hottest.celsius) hottest = new Reading(celsius, name);
            int score = 0;
            for (int i = 0; i < PREFERRED.length; i++) if (lower.contains(PREFERRED[i])) score += PREFERRED.length - i;
            if (score > bestScore || (score == bestScore && score > 0 && best != null && celsius > best.celsius)) {
                bestScore = score;
                best = new Reading(celsius, name);
            }
        }
        // No named match: the hottest remaining zone is the closest proxy for SoC heat.
        return best != null ? best : hottest;
    }

    /** thermal_zone* plus hwmon temp inputs, since some ROMs only expose one of the two. */
    private static List<File> listZones() {
        List<File> zones = new ArrayList<>();
        File[] thermal = new File(THERMAL).listFiles();
        if (thermal != null) for (File zone : thermal) if (zone.getName().startsWith("thermal_zone")) zones.add(zone);
        // Some ROMs deny directory listing while the known zone paths still read fine,
        // so fall back to walking the conventional index range directly.
        if (zones.isEmpty()) {
            for (int i = 0; i < 48; i++) {
                File zone = new File(THERMAL, "thermal_zone" + i);
                if (new File(zone, "temp").isFile()) zones.add(zone);
            }
        }
        File[] hwmon = new File(HWMON).listFiles();
        if (hwmon != null) {
            for (File chip : hwmon) {
                File[] inputs = chip.listFiles();
                if (inputs == null) continue;
                String chipName = readText(new File(chip, "name"));
                for (File input : inputs) {
                    // hwmon exposes tempN_input; the readable name lives in tempN_label or the chip's name file.
                    if (!input.getName().matches("temp\\d+_input")) continue;
                    String label = readText(new File(chip, input.getName().replace("_input", "_label")));
                    if (label == null) label = chipName != null ? chipName : chip.getName();
                    zones.add(new Zone(input, label));
                }
            }
        }
        return zones;
    }

    /** A sysfs reading whose display name is not the file name (hwmon case). */
    private static final class Zone extends File {
        private final String label;
        Zone(File file, String label) { super(file.getAbsolutePath()); this.label = label; }
        @Override public String getName() { return label; }
    }

    private static Reading fromThermalService(JSONArray seen) {
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/dumpsys", "thermalservice").redirectErrorStream(true).start();
            final Process running = process;
            final StringBuilder dump = new StringBuilder();
            // Drain while the process runs: dumpsys output easily exceeds the pipe
            // buffer, so waiting first would deadlock until the timeout fires.
            Thread reader = new Thread(() -> {
                try (BufferedReader input = new BufferedReader(new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = input.readLine()) != null) dump.append(line).append('\n');
                } catch (Exception ignored) { }
            });
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(4, TimeUnit.SECONDS)) { process.destroy(); return null; }
            reader.join(500);
            Reading best = null;
            Reading hottest = null;
            int entries = 0;
            for (String line : dump.toString().split("\n")) {
                Matcher value = VALUE.matcher(line);
                if (!value.find()) continue;
                Double celsius = parseTemp(value.group(1));
                if (celsius == null) continue;
                Matcher name = NAME.matcher(line);
                Matcher type = TYPE.matcher(line);
                String label = ((name.find() ? name.group(1) : "") + " " + (type.find() ? type.group(1) : "")).trim();
                if (label.isEmpty()) label = "thermal-" + entries;
                entries++;
                note(seen, "hal:" + label, celsius);
                String lower = label.toLowerCase(Locale.ROOT);
                if (containsAny(lower, REJECTED)) continue;
                if (hottest == null || celsius > hottest.celsius) hottest = new Reading(celsius, label);
                if (containsAny(lower, PREFERRED) && (best == null || celsius > best.celsius)) best = new Reading(celsius, label);
            }
            return best != null ? best : hottest;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static void note(JSONArray seen, String name, double celsius) {
        if (seen.length() >= 24) return;
        try {
            seen.put(name + "=" + Math.round(celsius * 10.0) / 10.0);
        } catch (Exception ignored) { }
    }

    private static boolean containsAny(String text, String[] needles) {
        for (String needle : needles) if (text.contains(needle)) return true;
        return false;
    }

    /** sysfs reports millidegrees; a few odd kernels use deci-degrees or plain Celsius. */
    private static Double parseTemp(String raw) {
        if (raw == null) return null;
        double value;
        try {
            value = Double.parseDouble(raw.trim());
        } catch (NumberFormatException error) {
            return null;
        }
        if (raw.indexOf('.') < 0) {
            if (Math.abs(value) >= 1000d) value /= 1000d;
            else if (Math.abs(value) >= 100d) value /= 10d;
        }
        if (value < -20d || value > 150d) return null;
        return value;
    }

    private static String readText(File file) {
        if (!file.isFile() || !file.canRead()) return null;
        try (FileInputStream stream = new FileInputStream(file)) {
            byte[] buffer = new byte[64];
            int read = stream.read(buffer);
            if (read <= 0) return null;
            return new String(buffer, 0, read, StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) {
            return null;
        }
    }
}