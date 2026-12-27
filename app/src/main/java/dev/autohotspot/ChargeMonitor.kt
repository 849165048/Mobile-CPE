package dev.autohotspot

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Hysteresis charging control. The UI only exposes the toggle; this loop owns
 * the 80/30 thresholds and never writes a node unless the power state and the
 * current sysfs value justify a change.
 */
internal class ChargeMonitor(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val root = RootClient(app)
    private val prefs = Preferences.get(app)
    private var lastPublished: ChargeControlState? = null
    private var lastErrorAt = 0L
    private var lastAction = "init"

    fun start() {
        scope.launch {
            while (true) {
                runOnce()
                delay(2_500L)
            }
        }
    }

    private suspend fun runOnce() {
        val options = prefs.read()
        val battery = Router.state.value
        val level = battery.batteryLevel
        val plugged = battery.batteryCharging

        val status = withTimeoutOrNull(9_000L) {
            root.request("charge", data = JSONObject().put("action", "status"))
                .optJSONObject("charge")
        }

        if (status == null) {
            val now = System.currentTimeMillis()
            if (now - lastErrorAt > 30_000L) {
                lastErrorAt = now
                AppDiagnostics.record("charge.error", JSONObject().put("reason", "root 充电节点状态读取超时或失败"))
            }
            val current = lastPublished ?: ChargeControlState()
            publish(current.copy(
                enabled = options.chargeLimitEnabled,
                charging = plugged,
                level = level,
                reason = "Root 通道暂不可用，将自动重试"
            ))
            return
        }

        val supported = status.optBoolean("supported", false)
        val actualAllowed = status.optBoolean("enabled", true)
        val actualPaused = status.optBoolean("paused", !actualAllowed)
        val reason = status.optString("reason").ifEmpty { null }
        val path = status.optString("path").ifEmpty { null }
        val revision = status.optLong("revision", 0L)

        var targetAllowed = actualAllowed
        var action = "hold"
        if (!options.chargeLimitEnabled) {
            targetAllowed = true
            if (!actualAllowed) action = "resume-off"
        } else if (level != null) {
            when {
                level >= STOP_AT -> {
                    targetAllowed = false
                    if (plugged && actualAllowed) action = "pause"
                }
                level <= RESUME_AT -> {
                    targetAllowed = true
                    if (!actualAllowed) action = "resume-low"
                }
                else -> {
                    // 30–80% is a dead band: preserve the current charging state.
                    targetAllowed = !actualPaused
                }
            }
        }

        var finalAllowed = actualAllowed
        var finalPaused = actualPaused
        var finalReason = reason
        var finalPath = path
        var finalRevision = revision

        val shouldWrite = supported && level != null &&
            (targetAllowed != actualAllowed) &&
            (plugged || targetAllowed || !options.chargeLimitEnabled)
        if (shouldWrite) {
            val writeResult = withTimeoutOrNull(9_000L) {
                root.request(
                    "charge",
                    data = JSONObject()
                        .put("action", "set")
                        .put("enabled", targetAllowed)
                ).optJSONObject("charge")
            }
            val writeOk = writeResult?.optBoolean("applied", false) == true
            if (writeOk) {
                finalAllowed = writeResult.optBoolean("enabled", targetAllowed)
                finalPaused = writeResult.optBoolean("paused", !finalAllowed)
                finalReason = writeResult.optString("reason").ifEmpty { null }
                finalPath = writeResult.optString("path").ifEmpty { finalPath }
                finalRevision = writeResult.optLong("revision", revision)
                action = if (targetAllowed) "resume" else "pause"
                AppDiagnostics.record("charge.write", JSONObject().apply {
                    put("action", action)
                    put("level", level)
                    put("charging", plugged)
                    put("allowed", finalAllowed)
                    put("path", finalPath ?: JSONObject.NULL)
                })
            } else {
                action = "write-failed"
                finalReason = writeResult?.optString("reason")
                    ?.takeIf { it.isNotEmpty() }
                    ?: "充电节点写入失败，可能被系统或厂商保护"
                AppDiagnostics.record("charge.error", JSONObject().apply {
                    put("action", action)
                    put("level", level)
                    put("message", finalReason ?: "unknown")
                })
            }
        } else if (!supported && options.chargeLimitEnabled) {
            action = "unsupported"
        }

        val next = ChargeControlState(
            supported = if (supported) true else false,
            chargingAllowed = finalAllowed,
            paused = finalPaused && plugged,
            charging = plugged,
            level = level,
            reason = finalReason,
            path = finalPath,
            revision = finalRevision
        )
        val changed = lastPublished != next || action != lastAction
        publish(next)
        if (changed && (action != "hold" || options.chargeLimitEnabled)) {
            AppDiagnostics.record("charge.state", JSONObject().apply {
                put("enabled", options.chargeLimitEnabled)
                put("supported", next.supported ?: JSONObject.NULL)
                put("allowed", next.chargingAllowed)
                put("paused", next.paused)
                put("charging", plugged)
                put("level", level ?: JSONObject.NULL)
                put("action", action)
                put("reason", finalReason ?: JSONObject.NULL)
                put("path", finalPath ?: JSONObject.NULL)
            })
        }
        lastAction = action
    }

    private fun publish(state: ChargeControlState) {
        lastPublished = state
        Router.update { it.copy(charge = state) }
    }

    override fun close() {
        scope.cancel()
        root.close()
    }

    companion object {
        const val STOP_AT = 80
        const val RESUME_AT = 30
    }
}
