package dev.autohotspot

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import kotlinx.coroutines.*
import java.io.File

/**
 * Resource figures for the second half of the panel: CPU load, core frequency,
 * memory pressure and the power draw the battery is currently seeing.
 *
 * Everything here is a cheap local read, so it polls on a 2 second beat instead of
 * waiting for a system broadcast: current draw and CPU load change constantly and
 * would look frozen if they only moved on plug events.
 */
internal class SystemMonitor(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val battery = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    private val activity = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    // /proc/stat is cumulative, so load only exists as a delta between two samples.
    private var lastTotal = -1L
    private var lastIdle = -1L

    init {
        scope.launch {
            while (isActive) {
                runCatching { sample() }
                delay(2_000)
            }
        }
    }

    private fun sample() {
        val usage = cpuUsage()
        val freq = cpuFreqMhz()
        val memory = memory()
        val current = currentMilliAmp()
        val state = Router.state.value
        val power = if (current != null && state.batteryVoltageV != null && state.batteryVoltageV > 0)
            Math.round(state.batteryVoltageV * current / 1000.0 * 100.0) / 100.0 else null
        if (usage == state.cpuUsagePercent && freq == state.cpuFreqMhz && memory?.first == state.memUsedMb &&
            memory?.second == state.memTotalMb && current == state.batteryCurrentMa && power == state.batteryPowerW) return
        Router.update {
            it.copy(
                cpuUsagePercent = usage, cpuFreqMhz = freq,
                memUsedMb = memory?.first, memTotalMb = memory?.second,
                batteryCurrentMa = current, batteryPowerW = power
            )
        }
    }

    /** Idle + iowait over total jiffies, between the previous and this sample. */
    private fun cpuUsage(): Int? {
        val line = runCatching {
            File("/proc/stat").useLines { lines -> lines.firstOrNull { it.startsWith("cpu ") } }
        }.getOrNull() ?: return null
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
     * Highest currently-clocked core, in MHz. Reporting the fastest core rather than an
     * average matches how the SoC actually behaves: cores ramp independently and the big
     * core is what a glance is looking for.
     */
    private fun cpuFreqMhz(): Int? {
        val cpu = File("/sys/devices/system/cpu")
        val cores = cpu.listFiles { file -> file.name.matches(Regex("cpu\\d+")) } ?: return null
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

    /**
     * BATTERY_PROPERTY_CURRENT_NOW is documented in microamps, but several vendors
     * report milliamps, so the unit is inferred from magnitude. A sensor that is not
     * present returns Int.MIN_VALUE and must stay null rather than become 0.
     */
    private fun currentMilliAmp(): Int? {
        val raw = runCatching { battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) }.getOrNull()
        if (raw == null || raw == Int.MIN_VALUE || raw == 0) return null
        val milli = if (Math.abs(raw) > 12_000) raw / 1000 else raw
        return milli.takeIf { Math.abs(it) in 1..12_000 }
    }

    override fun close() {
        scope.cancel()
        Router.update { it.copy(cpuUsagePercent = null, cpuFreqMhz = null, memUsedMb = null, memTotalMb = null,
            batteryCurrentMa = null, batteryPowerW = null) }
    }
}