package dev.autohotspot

import android.content.Context
import kotlinx.coroutines.*
import org.json.JSONObject

/**
 * SoC temperature for the panel. Tries the cheap in-process sysfs read first and
 * only spins up a root channel when this ROM hides the thermal nodes from apps,
 * so an ordinary install does not pay for an extra su process.
 *
 * The reading carries its provenance (which node answered, and why nothing did),
 * because a dash on the panel is useless without knowing whether the ROM exposes
 * a CPU zone at all.
 */
internal class ThermalMonitor(context: Context) : AutoCloseable {
    private data class Reading(val celsius: Double?, val source: String, val reason: String?)

    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var root: RootClient? = null
    private var published: Double? = null
    private var publishedSet = false
    private var publishedSource: String? = null

    init {
        scope.launch {
            while (isActive) {
                val reading = try { readOnce() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { Reading(null, "unavailable", error.message) }
                publish(reading)
                // First successful sample is worth a faster retry: the panel would
                // otherwise sit on a dash for a whole polling interval.
                delay(if (reading.celsius == null && published == null) 3_000 else 10_000)
            }
        }
    }

    private suspend fun readOnce(): Reading {
        probe(runCatching { ThermalProbe.read(false) }.getOrNull())?.let { return it }
        val client = root ?: runCatching { RootClient(app) }.getOrNull()?.also { root = it }
            ?: return Reading(null, "unavailable", "Root 通道不可用")
        return probe(client.request("thermal")) ?: Reading(null, "unavailable", "Root 回包无温度字段")
    }

    private fun probe(reply: JSONObject?): Reading? {
        if (reply == null) return null
        val source = reply.optString("source", "unavailable").ifEmpty { "unavailable" }
        if (!reply.optBoolean("ok", false) || reply.isNull("celsius"))
            return Reading(null, source, reply.optString("reason", "").ifEmpty { null })
        val celsius = reply.optDouble("celsius", Double.NaN)
        if (!celsius.isFinite() || celsius <= 0.0) return null
        return Reading(celsius, source, null)
    }

    private fun publish(reading: Reading) {
        // One decimal on screen, so ignore sub-0.1 jitter and repeated "unavailable".
        val rounded = reading.celsius?.let { Math.round(it * 10.0) / 10.0 }
        val unchanged = publishedSet &&
            ((rounded == null && published == null) || (rounded != null && published != null && Math.abs(rounded - published!!) < 0.05)) &&
            reading.source == publishedSource
        if (unchanged) return
        published = rounded
        publishedSet = true
        publishedSource = reading.source
        Router.update { it.copy(cpuTempC = rounded, cpuTempSource = reading.source, cpuTempReason = reading.reason) }
        AppDiagnostics.record("thermal.read", JSONObject().apply {
            put("source", reading.source)
            put("celsius", reading.celsius ?: JSONObject.NULL)
            reading.reason?.let { put("reason", it) }
        })
    }

    override fun close() {
        scope.cancel()
        root?.close()
        root = null
        Router.update { it.copy(cpuTempC = null, cpuTempSource = null, cpuTempReason = null) }
    }
}