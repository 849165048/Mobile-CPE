package dev.autohotspot;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.telephony.*;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Optional radio observations use their own ROOT session; modem I/O never blocks tethering. */
final class RootCellularBackend implements AutoCloseable {
    private final Context context;
    private final ExecutorService modem = Executors.newSingleThreadExecutor();
    private RootRadioObserver observer;
    private int sub = -1, slot = -1;
    private String binding = "", channelError = "PENDING", ambrStatus = "PENDING";
    private long epoch, nextObserver, nextAmbr, apnRevision = -1;
    private boolean pending, closed;
    private JSONObject ambr;
    private long dumpAt;
    private JSONObject telephonyDump;

    RootCellularBackend(Context context) throws Exception {
        AndroidPlatform.initializeTelephony();
        this.context = context;
    }
    synchronized JSONObject snapshot() throws Exception {
        long now = SystemClock.elapsedRealtime();
        try {
            int selected = RadioSubscription.active();
            TelephonyManager phone = context.getSystemService(TelephonyManager.class);
            if (phone == null || selected < 0) { reset(-1); return unavailable("NO_SIM"); }
            phone = phone.createForSubscriptionId(selected);
            if (phone.getSimState() != TelephonyManager.SIM_STATE_READY) { reset(-1); return unavailable("NO_SIM"); }
            if (sub != selected) reset(selected);
            try { slot = (Integer) SubscriptionManager.class.getMethod("getSlotIndex", int.class).invoke(null, sub); }
            catch (ReflectiveOperationException unsupportedSlot) { slot = -1; }
            String operatorName = phone.getNetworkOperatorName();
            int dataRat = RootRadioObserver.integer(phone, "getDataNetworkType");
            JSONObject radio = radioExtras(phone, dataRat, operatorName);
            String current = sub + ":" + slot + ":" + operatorName + ":" + dataRat;
            if (!current.equals(binding)) { binding = current; epoch++; ambr = null; nextAmbr = 0; ambrStatus = "PENDING"; }
            if (observer == null && now >= nextObserver) {
                nextObserver = now + 300_000;
                try { observer = new RootRadioObserver(sub); channelError = "PENDING"; }
                catch (Exception | LinkageError unsupported) { channelError = "UNSUPPORTED"; }
            }
            JSONObject state = observer == null ? unavailable(channelError) : observer.state();
            if (dataRat == TelephonyManager.NETWORK_TYPE_UNKNOWN) state.put("channelsKnown", false)
                .put("channels", new org.json.JSONArray()).put("channelStatus", "NO_CHANNELS");
            if (observer != null && observer.revision() != apnRevision) {
                apnRevision = observer.revision(); epoch++; ambr = null; nextAmbr = 0; ambrStatus = "PENDING";
            }
            String apn = observer == null || dataRat == TelephonyManager.NETWORK_TYPE_UNKNOWN ? "" : observer.apn();
            if (apn.isEmpty()) { ambr = null; ambrStatus = "NO_CONTEXT"; }
            else if (!pending && now >= nextAmbr) {
                pending = true;
                final long token = epoch; final int selectedSlot = slot, selectedSub = sub;
                final long revision = apnRevision;
                modem.submit(() -> query(token, revision, selectedSlot, selectedSub, apn));
            }
            if (ambr != null && now - ambr.optLong("observed") > 90_000) { ambr = null; ambrStatus = "STALE"; }
            state.put("subscription", sub).put("slot", slot).put("ambrStatus", ambrStatus)
                .put("operator", radio.optString("operator", ""))
                .put("networkType", radio.optInt("networkType", -1))
                .put("dbm", radio.has("dbm") ? radio.optInt("dbm") : JSONObject.NULL)
                .put("signalLevel", radio.has("signalLevel") ? radio.optInt("signalLevel") : JSONObject.NULL)
                .put("radioSource", radio.optString("source", "telephony"))
                .put("ambr", ambr == null ? JSONObject.NULL : new JSONObject(ambr.toString()));
            return state;
        } catch (Exception | LinkageError unavailable) {
            reset(-1); return unavailable("UNAVAILABLE", unavailable);
        }
    }

    private JSONObject radioExtras(TelephonyManager phone, int dataRat, String operator) throws Exception {
        JSONObject result = new JSONObject();
        String name = operator == null ? "" : operator.trim();
        int rat = dataRat;
        int dbm = Integer.MIN_VALUE;
        int level = -1;
        try {
            SignalStrength strength = phone.getSignalStrength();
            if (strength != null) {
                level = strength.getLevel();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    for (CellSignalStrength cell : strength.getCellSignalStrengths()) {
                        int value = cell.getDbm();
                        if (value >= -160 && value <= -20) dbm = Math.max(dbm, value);
                    }
                } else {
                    // Some vendor frameworks hide SignalStrength#getDbm from the
                    // SDK stub even though the method exists on the device.
                    try {
                        java.lang.reflect.Method getDbm = strength.getClass().getMethod("getDbm");
                        Object legacy = getDbm.invoke(strength);
                        if (legacy instanceof Integer) {
                            int legacyDbm = (Integer) legacy;
                            if (legacyDbm >= -160 && legacyDbm <= -20) dbm = legacyDbm;
                        }
                    } catch (Exception ignored) {
                        // dumpsys telephony.registry provides the fallback.
                    }
                }
            }
        } catch (Exception | LinkageError ignored) {
            // Signal values are optional; operator and RAT are more important.
        }

        if (name.isEmpty() || rat == TelephonyManager.NETWORK_TYPE_UNKNOWN || dbm == Integer.MIN_VALUE) {
            JSONObject dump = telephonyDump();
            if (name.isEmpty()) name = dump.optString("operator", "");
            if (rat == TelephonyManager.NETWORK_TYPE_UNKNOWN) rat = dump.optInt("networkType", rat);
            if (dbm == Integer.MIN_VALUE && dump.has("dbm")) dbm = dump.optInt("dbm", Integer.MIN_VALUE);
            if (level < 0 && dump.has("signalLevel")) level = dump.optInt("signalLevel", -1);
            if (dump.optBoolean("available", false)) result.put("source", "dumpsys");
        }

        result.put("operator", name)
            .put("networkType", rat)
            .put("signalLevel", level);
        if (dbm != Integer.MIN_VALUE) result.put("dbm", dbm);
        return result;
    }

    private JSONObject telephonyDump() throws Exception {
        long now = SystemClock.elapsedRealtime();
        if (telephonyDump != null && now - dumpAt < 30_000L) return telephonyDump;
        JSONObject result = new JSONObject();
        Process process = null;
        try {
            process = new ProcessBuilder("dumpsys", "telephony.registry")
                .redirectErrorStream(true).start();
            StringBuilder text = new StringBuilder();
            final Process running = process;
            Thread reader = new Thread(() -> {
                try (BufferedReader input = new BufferedReader(
                        new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buffer = new char[4096];
                    int read;
                    while ((read = input.read(buffer)) > 0 && text.length() < 256_000) {
                        text.append(buffer, 0, read);
                    }
                } catch (Exception ignored) {
                    // A closed pipe after timeout is expected.
                }
            }, "telephony-dump-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = process.waitFor(3, TimeUnit.SECONDS);
            if (!finished) process.destroyForcibly();
            reader.join(750);
            String output = text.toString();
            result.put("available", !output.isEmpty());
            result.put("operator", firstGroup(output,
                "mOperatorAlphaLong=([^,\\r\\n]+)",
                "mOperatorAlphaShort=([^,\\r\\n]+)").trim());
            String rat = firstGroup(output, "mDataNetworkType=(\\d+)");
            if (!rat.isEmpty()) result.put("networkType", Integer.parseInt(rat));
            String dbm = firstGroup(output, "mDbm=(-?\\d+)");
            if (!dbm.isEmpty()) {
                int value = Integer.parseInt(dbm);
                if (value >= -160 && value <= -20) result.put("dbm", value);
            }
            String level = firstGroup(output, "mSignalStrengthLevel=(\\d+)");
            if (!level.isEmpty()) result.put("signalLevel", Integer.parseInt(level));
        } catch (Exception | LinkageError ignored) {
            result.put("available", false);
        } finally {
            if (process != null) process.destroyForcibly();
        }
        telephonyDump = result;
        dumpAt = now;
        return result;
    }

    private static String firstGroup(String text, String... patterns) {
        for (String expression : patterns) {
            Matcher matcher = Pattern.compile(expression).matcher(text);
            if (matcher.find()) return matcher.group(1).trim();
        }
        return "";
    }
    private void query(long token, long revision, int slot, int subscription, String apn) {
        JSONObject result = null; String status;
        try { result = ModemAmbrReader.read(slot, apn); status = "OK"; }
        catch (AmbrProtocol.Unavailable unavailable) { status = unavailable.status; }
        catch (Exception | LinkageError unavailable) { status = "UNAVAILABLE"; }
        synchronized (this) {
            pending = false;
            if (closed || token != epoch || observer == null || revision != observer.revision() || !apn.equalsIgnoreCase(observer.apn())) return;
            ambrStatus = status; ambr = result;
            nextAmbr = SystemClock.elapsedRealtime() + (result != null ? 60_000 :
                status.equals("NO_CONTEXT") ? 30_000 : status.equals("BUSY") || status.equals("NO_AMBR") ? 60_000 : 300_000);
            if (result != null) try { result.put("observed", SystemClock.elapsedRealtime()).put("subscription", subscription); }
            catch (Exception invalid) { ambr = null; ambrStatus = "UNAVAILABLE"; }
        }
    }
    private JSONObject unavailable(String status) throws Exception {
        return unavailable(status, null);
    }

    private JSONObject unavailable(String status, Throwable error) throws Exception {
        JSONObject result = new JSONObject().put("subscription", sub).put("slot", slot)
            .put("channelsKnown", false)
            .put("channelStatus", status).put("ambrStatus", status);
        if (error != null) {
            result.put("errorClass", error.getClass().getName())
                .put("errorMessage", error.getMessage() == null ? JSONObject.NULL : error.getMessage());
        }
        return result;
    }
    private void reset(int nextSub) {
        if (observer != null) observer.close();
        observer = null; sub = nextSub; slot = -1; epoch++; ambr = null; binding = ""; apnRevision = -1;
        nextObserver = nextAmbr = 0; channelError = ambrStatus = "PENDING";
    }
    @Override public synchronized void close() { closed = true; reset(-1); modem.shutdownNow(); }
}
