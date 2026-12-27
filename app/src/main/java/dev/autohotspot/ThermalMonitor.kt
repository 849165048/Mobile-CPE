package dev.autohotspot

import android.content.Context
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.concurrent.TimeUnit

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
    private data class Reading(
        val celsius: Double?,
        val source: String,
        val reason: String?,
        val detail: JSONObject? = null
    )

    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var root: RootClient? = null
    private var published: Double? = null
    private var publishedSet = false
    private var publishedSource: String? = null

    init {
        scope.launch {
            while (isActive) {
                val reading = try {
                    // A root prompt nobody answers must not stall the panel forever.
                    withTimeoutOrNull(8_000L) { readOnce() }
                        ?: Reading(null, "unavailable", "温度读取超时，请在 root 管理器中给 MCPE 授权")
                }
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
        var failure: Reading? = null
        val directReply = runCatching { ThermalProbe.read(false) }.getOrNull()
        probe(directReply)?.let { direct ->
            if (direct.celsius != null) return direct.copy(detail = directReply)
            failure = direct.copy(detail = directReply)
        }

        // A failed ordinary sysfs probe must not stop the root HAL/helper path.
        shellReading()?.let { shell ->
            if (shell.celsius != null) return shell
            if (failure == null || failure?.source == "unavailable") failure = shell
        }

        val client = root ?: runCatching { RootClient(app) }.getOrNull()?.also { root = it }
        if (client == null) {
            return failure ?: Reading(null, "unavailable", "Root 通道不可用")
        }

        val rootReply = runCatching { client.request("thermal") }.getOrNull()
        val rootReading = probe(rootReply)
        if (rootReading?.celsius != null) return rootReading.copy(detail = rootReply)
        if (rootReading != null) failure = rootReading.copy(detail = rootReply)
        return failure ?: Reading(null, "unavailable", "Root 回包无温度字段", rootReply)
    }

    private var shellTriedAt = 0L

    /**
     * Plain `su -c` read of the thermal zones. It skips the whole helper bootstrap, so it
     * still answers on ROMs where the app_process session cannot start, and it costs one
     * short-lived process at most every half minute.
     */
    private suspend fun shellReading(): Reading? {
        val now = System.currentTimeMillis()
        if (now - shellTriedAt < 30_000L) return null
        shellTriedAt = now
        return withContext(Dispatchers.IO) {
            val script = "for z in /sys/class/thermal/thermal_zone*; do " +
                "echo \"Z ${'$'}{z##*/} ${'$'}(cat ${'$'}z/type 2>/dev/null) ${'$'}(cat ${'$'}z/temp 2>/dev/null)\"; done"
            val output = runCatching {
                val process = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
                // Wait first: an unauthorised su sits on its grant prompt and never closes
                // stdout, so reading the stream up front would hang the whole monitor.
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    return@runCatching null
                }
                process.inputStream.bufferedReader().use { it.readText() }
            }.getOrNull() ?: return@withContext null
            val detail = JSONObject().put("shell", output.take(4000))
            val picked = pickShellZone(output)
            return@withContext if (picked != null) {
                picked.copy(detail = detail)
            } else {
                Reading(null, "su-shell", "Root shell 未解析出可读温度节点", detail)
            }
        }
    }

    private fun pickShellZone(output: String): Reading? {
        var best: Reading? = null
        for (line in output.lineSequence()) {
            if (!line.startsWith("Z ")) continue
            val parts = line.trim().split(" ")
            if (parts.size < 4) continue
            val temp = parts.last().toDoubleOrNull() ?: continue
            var celsius = temp
            if (celsius > 1000) celsius /= 1000.0 else if (celsius > 150) celsius /= 10.0
            if (!celsius.isFinite() || celsius <= 0.0 || celsius > 150.0) continue
            val name = (parts.getOrNull(2) ?: parts[1]).lowercase()
            if (listOf("battery", "charger", "usb", "gpu", "skin", "flash", "wifi", "cam", "disp", "vbat",
                    "trip", "crit", "thresh", "limit", "shutdown")
                    .any { name.contains(it) }) continue
            val preferred = listOf("usr", "cpu", "soc", "tsens", "ap-therm", "cluster", "big", "little", "mtktscpu")
                .any { name.contains(it) }
            val candidate = Reading(celsius, "su:" + parts.getOrNull(2).orEmpty(), null)
            if (preferred) return candidate
            if (best == null || celsius > (best?.celsius ?: 0.0)) best = candidate
        }
        return best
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
            reading.detail?.optJSONArray("zones")?.let { put("zones", it) }
            reading.detail?.optString("shell")?.takeIf { it.isNotEmpty() }?.let { put("shell", it) }
        })
    }

    override fun close() {
        scope.cancel()
        root?.close()
        root = null
        Router.update { it.copy(cpuTempC = null, cpuTempSource = null, cpuTempReason = null) }
    }
}