package dev.autohotspot

import android.content.Context
import kotlinx.coroutines.*

/**
 * SoC temperature for the panel. Tries the cheap in-process sysfs read first and
 * only spins up a root channel when this ROM hides the thermal nodes from apps,
 * so an ordinary install does not pay for an extra su process.
 */
internal class ThermalMonitor(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var root: RootClient? = null
    private var published: Double? = null
    private var publishedSet = false

    init {
        scope.launch {
            while (isActive) {
                val celsius = try { readOnce() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { null }
                publish(celsius)
                delay(10_000)
            }
        }
    }

    private suspend fun readOnce(): Double? {
        direct()?.let { return it }
        val client = root ?: runCatching { RootClient(app) }.getOrNull()?.also { root = it } ?: return null
        val reply = client.request("thermal")
        if (!reply.optBoolean("ok", false) || reply.isNull("celsius")) return null
        val celsius = reply.optDouble("celsius", Double.NaN)
        return celsius.takeIf { it.isFinite() && it > 0.0 }
    }

    private fun direct(): Double? {
        val probe = runCatching { ThermalProbe.read(false) }.getOrNull() ?: return null
        if (probe.isNull("celsius")) return null
        val celsius = probe.optDouble("celsius", Double.NaN)
        return celsius.takeIf { it.isFinite() && it > 0.0 }
    }

    private fun publish(celsius: Double?) {
        // One decimal on screen, so ignore sub-0.1 jitter and repeated "unavailable".
        val rounded = celsius?.let { Math.round(it * 10.0) / 10.0 }
        if (publishedSet && ((rounded == null && published == null) || (rounded != null && published != null && Math.abs(rounded - published!!) < 0.05))) return
        published = rounded
        publishedSet = true
        Router.update { it.copy(cpuTempC = rounded) }
    }

    override fun close() {
        scope.cancel()
        root?.close()
        root = null
        Router.update { it.copy(cpuTempC = null) }
    }
}