package dev.autohotspot;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SoC temperature probe shared by the app process and the root helper.
 *
 * Chain of custody: thermal sysfs first (cheap, works unrooted on many ROMs),
 * then the Thermal HAL dump when running as root. When neither yields a value
 * the caller gets {@code celsius: null} and the panel prints a dash instead of
 * inventing a number.
 */
public final class ThermalProbe {
    private ThermalProbe() { }

    private static final String SYSFS = "/sys/class/thermal";
    private static final String[] PREFERRED = { "cpu", "soc", "tsens", "ap-therm", "cluster", "big", "little", "mtktscpu" };
    private static final String[] REJECTED = { "battery", "charger", "usb", "gpu", "skin", "back", "front", "flash", "pa-", "wifi", "cam", "disp" };
    private static final Pattern VALUE = Pattern.compile("mValue=(-?[0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern NAME = Pattern.compile("mName=([A-Za-z0-9_.\\-]+)");
    private static final Pattern TYPE = Pattern.compile("mType=([A-Za-z0-9_.\\-]+)");

    /** @param includeHals allow shelling out to dumpsys; false keeps the app process cheap. */
    public static JSONObject read(boolean includeHals) {
        JSONObject result = new JSONObject();
        Reading sysfs = fromSysfs();
        if (sysfs != null) return describe(result, sysfs.celsius, "sysfs:" + sysfs.name);
        if (includeHals) {
            Reading hal = fromThermalService();
            if (hal != null) return describe(result, hal.celsius, "thermalservice:" + hal.name);
        }
        result.put("ok", true);
        result.put("celsius", JSONObject.NULL);
        result.put("source", "unavailable");
        return result;
    }

    private static JSONObject describe(JSONObject target, double celsius, String source) {
        try {
            target.put("ok", true);
            target.put("celsius", Math.round(celsius * 10.0) / 10.0);
            target.put("source", source);
        } catch (Exception ignored) { }
        return target;
    }

    private static final class Reading {
        final double celsius;
        final String name;
        Reading(double celsius, String name) { this.celsius = celsius; this.name = name; }
    }

    private static Reading fromSysfs() {
        File root = new File(SYSFS);
        File[] zones = root.listFiles();
        if (zones == null) return null;
        Reading best = null;
        int bestScore = 0;
        Reading hottest = null;
        for (File zone : zones) {
            if (!zone.getName().startsWith("thermal_zone")) continue;
            String type = readText(new File(zone, "type"));
            if (type == null) continue;
            Double celsius = parseTemp(readText(new File(zone, "temp")));
            if (celsius == null) continue;
            String lower = type.toLowerCase(java.util.Locale.ROOT);
            if (containsAny(lower, REJECTED)) continue;
            if (hottest == null || celsius > hottest.celsius) hottest = new Reading(celsius, type);
            int score = 0;
            for (int i = 0; i < PREFERRED.length; i++) if (lower.contains(PREFERRED[i])) score += PREFERRED.length - i;
            if (score > bestScore || (score == bestScore && score > 0 && best != null && celsius > best.celsius)) {
                bestScore = score;
                best = new Reading(celsius, type);
            }
        }
        // No named match: the hottest remaining zone is the closest proxy for SoC heat.
        return best != null ? best : hottest;
    }

    private static Reading fromThermalService() {
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/dumpsys", "thermalservice").redirectErrorStream(true).start();
            if (!process.waitFor(4, TimeUnit.SECONDS)) { process.destroy(); return null; }
            StringBuilder dump = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) dump.append(line).append('\n');
            }
            Reading best = null;
            Reading hottest = null;
            for (String line : dump.toString().split("\n")) {
                Matcher value = VALUE.matcher(line);
                if (!value.find()) continue;
                Double celsius = parseTemp(value.group(1));
                if (celsius == null) continue;
                Matcher name = NAME.matcher(line);
                Matcher type = TYPE.matcher(line);
                String label = (name.find() ? name.group(1) : "") + " " + (type.find() ? type.group(1) : "");
                String lower = label.toLowerCase(java.util.Locale.ROOT).trim();
                if (containsAny(lower, REJECTED)) continue;
                if (hottest == null || celsius > hottest.celsius) hottest = new Reading(celsius, label.trim());
                if (containsAny(lower, PREFERRED) && (best == null || celsius > best.celsius)) best = new Reading(celsius, label.trim());
            }
            return best != null ? best : hottest;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (process != null) process.destroy();
        }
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