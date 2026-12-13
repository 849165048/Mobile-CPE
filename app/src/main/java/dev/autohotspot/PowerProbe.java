package dev.autohotspot;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Battery voltage and current straight from the power_supply nodes.
 *
 * The framework properties (EXTRA_VOLTAGE, BATTERY_PROPERTY_CURRENT_NOW) are the cheap
 * path, but some vendor kernels leave them empty while the sysfs nodes still carry the
 * real numbers. Reading them needs root on most devices, so the same code runs inside
 * the root helper; the in-app call is only a best-effort first try.
 */
public final class PowerProbe {
    private PowerProbe() { }

    private static final String SUPPLY = "/sys/class/power_supply";
    private static final String[] CHANNELS = { "battery", "bms", "batt", "main", "0" };

    public static JSONObject read() {
        JSONObject result = new JSONObject();
        try {
            File supply = new File(SUPPLY);
            File[] entries = supply.listFiles();
            if (entries != null) {
                for (String channel : CHANNELS) {
                    for (File entry : entries) {
                        if (!entry.getName().equals(channel)) continue;
                        JSONObject reading = from(entry);
                        if (reading != null) {
                            reading.put("ok", true).put("source", "sysfs:" + entry.getName());
                            return reading;
                        }
                    }
                }
                // Unnamed vendor channels: pick the first directory that looks like a battery.
                for (File entry : entries) {
                    String type = readText(new File(entry, "type"));
                    if (type == null || !type.toLowerCase(java.util.Locale.ROOT).contains("battery")) continue;
                    JSONObject reading = from(entry);
                    if (reading != null) {
                        reading.put("ok", true).put("source", "sysfs:" + entry.getName());
                        return reading;
                    }
                }
            }
            result.put("ok", true).put("source", "unavailable").put("reason", "没有可读的 power_supply 节点");
        } catch (Exception error) {
            try {
                result.put("ok", false).put("reason", String.valueOf(error.getMessage()));
            } catch (Exception ignored) { }
        }
        return result;
    }

    private static JSONObject from(File channel) {
        Double volt = micro(readText(new File(channel, "voltage_now")));
        Double amp = micro(readText(new File(channel, "current_now")));
        Double average = micro(readText(new File(channel, "current_average")));
        if (volt == null && amp == null) return null;
        try {
            JSONObject result = new JSONObject();
            if (volt != null) result.put("volts", Math.round(volt / 1000.0) / 1000.0);
            Double current = amp != null ? amp : average;
            // Microamps are the kernel unit; some vendor nodes report milliamps or amps.
            if (current != null) result.put("milliamp", Math.round(current / 1000.0));
            Double full = micro(readText(new File(channel, "charge_full")));
            if (full == null) full = micro(readText(new File(channel, "charge_full_design")));
            if (full != null) result.put("chargeFullMah", Math.round(full / 1000.0));
            return result;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Nodes report micro units; anything absurdly small is a different scale. */
    private static Double micro(String raw) {
        if (raw == null) return null;
        try {
            double value = Double.parseDouble(raw.trim());
            if (Math.abs(value) < 1) return null;
            return value;
        } catch (NumberFormatException error) {
            return null;
        }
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