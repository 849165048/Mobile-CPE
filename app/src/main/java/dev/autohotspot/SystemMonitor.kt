package dev.autohotspot

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File

/**
 * Resource figures for the panel: CPU load, core frequency, memory pressure, the power
 * draw the battery is seeing and how long that draw leaves.
 *
 * Everything here is a cheap local read, so it polls on a 2 second beat instead of
 * waiting for a system broadcast: current draw and CPU load change constantly and would
 * look frozen if they only moved on plug events.
 */
internal class SystemMonitor(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val battery = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    private val activity = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    // /proc/stat is cumulative, so load only exists as a delta between two samples.
    private var lastTotal = -1L
    private var lastIdle = -1L

    private var root: RootClient? = null
    private var fallbackAt = 0L
    private var fallbackVolts: Double? = null
    private var fallbackMilliamp: Int? = null

    // Remaining-time estimate: one level sample per minute over a 30 minute window.
    private val samples = ArrayDeque<Pair<Long, Int>>()
    private var ratePercentPerSecond = 0.0

    init {
        scope.launch {
            while (isActive) {
                runCatching { sample() }
                delay(2_000)
            }
        }
    }

    private suspend fun sample() {
        val state = Router.state.value
        val usage = cpuUsage()
        val freq = cpuFreqMhz()
        val memory = memory()
        val power = power(state.batteryVoltageV)
        val estimate = estimate(state.batteryLevel, power.charging, power.milliamp)
        val volts = state.batteryVoltageV ?: power.volts
        val current = power.milliamp
        // Wattage is a magnitude: the direction is already told by the current sign and colour.
        val watts = if (current != null && volts != null && volts > 0)
            Math.round(volts * Math.abs(current) / 1000.0 * 100.0) / 100.0 else null
        if (usage == state.cpuUsagePercent && freq == state.cpuFreqMhz && memory?.first == state.memUsedMb &&
            memory?.second == state.memTotalMb && current == state.batteryCurrentMa && watts == state.batteryPowerW &&
            volts == state.batteryVoltageV && estimate?.first == state.estimateTargetMillis &&
            (estimate?.second ?: false) == state.estimateCharging) return
        Router.update {
            it.copy(
                cpuUsagePercent = usage, cpuFreqMhz = freq,
                memUsedMb = memory?.first, memTotalMb = memory?.second,
                batteryVoltageV = volts, batteryCurrentMa = current, batteryPowerW = watts,
                estimateTargetMillis = estimate?.first, estimateCharging = estimate?.second ?: false
            )
        }
    }

    /** Idle + iowait over total jiffies, between the previous and this sample. */
    private suspend fun cpuUsage(): Int? {
        val line = readProcStat() ?: readProcStatViaRoot()
        val parsed = line?.let { percentFromStat(it) }
        if (parsed != null) return parsed
        // Both jiffy sources are hidden: fall back to how hard the cores are clocked,
        // which is the next best "is the SoC busy" signal on a per-core DVFS SoC.
        return frequencyLoad()
    }

    private fun readProcStat(): String? = runCatching {
        File("/proc/stat").useLines { lines -> lines.firstOrNull { it.startsWith("cpu ") } }
    }.getOrNull()

    private var rootStatClient: RootClient? = null
    private var rootStatFailedAt = 0L

    /** procfs is hidden from apps on many ROMs, but the root helper reads it in one call. */
    private suspend fun readProcStatViaRoot(): String? {
        if (System.currentTimeMillis() - rootStatFailedAt < 60_000L) return null
        val client = rootStatClient ?: runCatching { RootClient(app) }.getOrNull()?.also { rootStatClient = it }
            ?: run { rootStatFailedAt = System.currentTimeMillis(); return null }
        val reply = runCatching { client.request("stat") }.getOrNull()
        val line = reply?.optString("line", "")?.takeIf { it.isNotEmpty() && it.contains("cpu") }
        if (line == null) {
            rootStatFailedAt = System.currentTimeMillis()
            return null
        }
        return line
    }

    private fun percentFromStat(line: String): Int? {
        val values = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (values.size < 4) return null
        val idle = (values.getOrNull(3) ?: 0L) + (values.getOrNull(4) ?: 0L)
        val total = values.sum()
        val previousTotal = lastTotal
        val previousIdle = lastIdle
        lastTotal = total
        lastIdle = idle
        if (previousTotal < 0 || total <= previousTotal) return null
        val deltaTotal = (total - previousTotal).toDouble()
        val deltaIdle = (idle - previousIdle).toDouble()
        return ((1.0 - deltaIdle / deltaTotal) * 100.0).toInt().coerceIn(0, 100)
    }

    /**
     * Last resort when neither procfs source answers: average current clock against each
     * core's top clock. Idle cores sit at their minimum, so the ratio tracks load closely
     * enough for a glance, and it never throws.
     */
    private fun frequencyLoad(): Int? {
        val cores = File("/sys/devices/system/cpu").listFiles { file -> file.name.matches(Regex("cpu\\d+")) } ?: return null
        var sum = 0.0
        var counted = 0
        for (core in cores) {
            val current = runCatching {
                File(core, "cpufreq/scaling_cur_freq").takeIf { it.canRead() }?.readText()?.trim()?.toDoubleOrNull()
            }.getOrNull() ?: continue
            val max = runCatching {
                listOf("cpufreq/cpuinfo_max_freq", "cpufreq/scaling_max_freq")
                    .map { File(core, it) }
                    .firstOrNull { it.canRead() }?.readText()?.trim()?.toDoubleOrNull()
            }.getOrNull() ?: continue
            if (max <= 0.0) continue
            sum += (current / max).coerceIn(0.0, 1.0)
            counted++
        }
        if (counted == 0) return null
        return ((sum / counted) * 100.0).toInt().coerceIn(0, 100)
    }

    /**
     * Highest currently-clocked core, in MHz. Reporting the fastest core rather than an
     * average matches how the SoC actually behaves: cores ramp independently and the big
     * core is what a glance is looking for.
     */
    private fun cpuFreqMhz(): Int? {
        val cores = File("/sys/devices/system/cpu").listFiles { file -> file.name.matches(Regex("cpu\\d+")) } ?: return null
        var best = 0
        for (core in cores) {
            val raw = runCatching {
                File(core, "cpufreq/scaling_cur_freq").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull()
            }.getOrNull() ?: continue
            val mhz = (raw / 1000).toInt()
            if (mhz > best) best = mhz
        }
        return best.takeIf { it > 0 }
    }

    private fun memory(): Pair<Int, Int>? {
        val manager = activity ?: return null
        val info = ActivityManager.MemoryInfo()
        runCatching { manager.getMemoryInfo(info) }.onFailure { return null }
        if (info.totalMem <= 0) return null
        val total = (info.totalMem / 1048576L).toInt()
        val used = ((info.totalMem - info.availMem) / 1048576L).toInt()
        return used to total
    }

    private data class Power(val volts: Double?, val milliamp: Int?, val charging: Boolean)

    /**
     * Three paths, cheapest first: the framework property, the power_supply nodes (readable
     * in-process on a few ROMs), then the same nodes through the root helper. A sensor that
     * is not present stays null instead of becoming 0, and the root attempt is throttled so
     * an unsupported device does not spawn a process every two seconds.
     */
    private suspend fun power(knownVolts: Double?): Power {
        // Direction comes from the framework, not from the sign of current_now: several
        // vendor kernels report the draw as a positive magnitude while unplugged.
        val charging = chargingNow()
        var milliamp = currentMilliAmp()
        var volts = knownVolts
        val now = System.currentTimeMillis()
        if (milliamp == null || volts == null) {
            if (now - fallbackAt > 15_000L) {
                fallbackAt = now
                val direct = runCatching { PowerProbe.read() }.getOrNull()
                fallbackVolts = direct?.optDouble("volts", Double.NaN)?.takeIf { it.isFinite() && it > 0 }
                fallbackMilliamp = direct?.optInt("milliamp", Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE && it != 0 }
                if (milliamp == null && fallbackMilliamp == null) {
                    val client = root ?: runCatching { RootClient(app) }.getOrNull()?.also { root = it }
                    val reply: JSONObject? = client?.let { runCatching { it.request("power") }.getOrNull() }
                    fallbackVolts = reply?.optDouble("volts", Double.NaN)?.takeIf { it.isFinite() && it > 0 } ?: fallbackVolts
                    fallbackMilliamp = reply?.optInt("milliamp", Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE && it != 0 } ?: fallbackMilliamp
                }
            }
            if (milliamp == null) milliamp = fallbackMilliamp
            if (volts == null) volts = fallbackVolts
        }
        if (milliamp != null) milliamp = if (charging) Math.abs(milliamp) else -Math.abs(milliamp)
        return Power(volts, milliamp, charging)
    }

    /** Charging as the system defines it: plugged and moving charge, not a current sign. */
    private fun chargingNow(): Boolean {
        val byManager = runCatching { battery?.isCharging == true }.getOrDefault(false)
        return byManager || Router.state.value.batteryCharging
    }

    /**
     * BATTERY_PROPERTY_CURRENT_NOW is documented in microamps, but several vendors report
     * milliamps, so the unit is inferred from magnitude.
     */
    private fun currentMilliAmp(): Int? {
        val raw = runCatching { battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) }.getOrNull()
        if (raw == null || raw == Int.MIN_VALUE || raw == 0) return null
        val milli = if (Math.abs(raw) > 12_000) raw / 1000 else raw
        return milli.takeIf { Math.abs(it) in 1..12_000 }
    }

    /**
     * Remaining time. The charge counter moves continuously, so it answers on the very first
     * poll even at a near-idle 87 mA; the level-drift window is only the fallback for phones
     * that hide the counter, and it now needs two minutes and one percent instead of half an
     * hour. Returns null rather than a guess when neither source can say anything.
     */
    private fun estimate(level: Int?, charging: Boolean, milliamp: Int?): Pair<Long, Boolean>? {
        val now = System.currentTimeMillis()
        counterEstimate(level, charging, milliamp, now)?.let { return it }
        return driftEstimate(level, charging, now)
    }

    private fun counterEstimate(level: Int?, charging: Boolean, milliamp: Int?, now: Long): Pair<Long, Boolean>? {
        val micro = runCatching { battery?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) }.getOrNull()
        if (micro == null || micro <= 0L) return null
        val milli = Math.abs(milliamp ?: return null)
        if (milli < 1) return null
        val hours = if (charging) {
            if (level == null || level <= 0) return null
            // Capacity is not published either, so infer it from the counter and the level.
            val full = micro.toDouble() * 100.0 / level
            (full - micro) / (milli * 1000.0)
        } else {
            micro.toDouble() / (milli * 1000.0)
        }
        if (!hours.isFinite() || hours <= 0.0 || hours > 40.0) return null
        if (hours < 0.0167) return null // under a minute left: the dash is honest
        return (now + (hours * 3_600_000.0).toLong()) to charging
    }

    /**
     * Fallback: extrapolate from how fast the level actually moves. Integer percent is the
     * only resolution available here, so the window is two minutes and one percent — short
     * enough to answer while the phone is idle, tight enough not to swing wildly.
     */
    private fun driftEstimate(level: Int?, charging: Boolean, now: Long): Pair<Long, Boolean>? {
        if (level == null) return null
        if (samples.isEmpty() || now - samples.last().first >= 60_000L) samples.addLast(now to level)
        while (samples.size > 2 && now - samples.first().first > 30 * 60_000L) samples.removeFirst()
        val first = samples.first()
        val last = samples.last()
        val span = (last.first - first.first) / 1000.0
        val delta = (last.second - first.second).toDouble()
        if (span < 120.0 || Math.abs(delta) < 1.0) return null
        val observed = delta / span
        ratePercentPerSecond = if (ratePercentPerSecond == 0.0) observed else ratePercentPerSecond * 0.6 + observed * 0.4
        val rate = ratePercentPerSecond
        if (Math.abs(rate) < 0.0001) return null
        val remainingSeconds = if (rate < 0) level / -rate else (100 - level) / rate
        if (remainingSeconds <= 0 || remainingSeconds > 40 * 3600) return null
        return (now + (remainingSeconds * 1000).toLong()) to (rate > 0)
    }

    override fun close() {
        scope.cancel()
        root?.close()
        root = null
        rootStatClient?.close()
        rootStatClient = null
        Router.update { it.copy(cpuUsagePercent = null, cpuFreqMhz = null, memUsedMb = null, memTotalMb = null,
            batteryCurrentMa = null, batteryPowerW = null, estimateTargetMillis = null, estimateCharging = false) }
    }
}