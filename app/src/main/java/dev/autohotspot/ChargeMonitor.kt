package dev.autohotspot

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Hysteresis charging control. The UI only exposes the toggle; the root helper
 * owns the actual sysfs policy and supports binary charger nodes, standard
 * charge thresholds and charge behaviour. The 80/20 values are also sent to
 * root so threshold drivers can implement the hysteresis in hardware.
 */
internal class ChargeMonitor(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val root = RootClient(app)
    private val prefs = Preferences.get(app)
    private var lastPublished: ChargeControlState? = null
    private var lastErrorAt = 0L
    private var lastAction = "init"
    private var lastApplyAt = 0L
    private var lastApplySignature = ""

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
        val signature = "${options.chargeLimitEnabled}|$level|$plugged"
        val now = System.currentTimeMillis()
        // Vendor charger-manager rewrites nodes roughly every 15s. Rewriting the
        // same policy every 2.5s only creates noisy sysfs errors; a status poll is
        // enough between ten-second enforcement cycles or policy/state changes.
        val applyNow = now - lastApplyAt >= 10_000L || signature != lastApplySignature
        if (applyNow) {
            lastApplyAt = now
            lastApplySignature = signature
        }

        val reply = withTimeoutOrNull(9_000L) {
            val data = JSONObject()
                .put("action", if (applyNow) "apply" else "status")
                .put("enabled", options.chargeLimitEnabled)
                .put("stopAt", STOP_AT)
                .put("resumeAt", RESUME_AT)
            if (level == null) data.put("level", JSONObject.NULL) else data.put("level", level)
            data.put("plugged", plugged)
            root.request("charge", data = data).optJSONObject("charge")
        }

        if (reply == null) {
            val now = System.currentTimeMillis()
            if (now - lastErrorAt > 30_000L) {
                lastErrorAt = now
                AppDiagnostics.record("charge.error", JSONObject().put(
                    "reason", "root 充电策略读取或写入超时"
                ))
            }
            val current = lastPublished ?: ChargeControlState()
            publish(current.copy(
                charging = plugged,
                level = level,
                reason = "Root 通道暂不可用，将自动重试"
            ))
            return
        }

        val supported = reply.optBoolean("supported", false)
        val allowed = reply.optBoolean("enabled", true)
        val paused = reply.optBoolean("paused", !allowed)
        val action = reply.optString("action", "hold").ifEmpty { "hold" }
        val reason = reply.optString("reason").ifEmpty { null }
        val path = reply.optString("path").ifEmpty { null }
        val revision = reply.optLong("revision", 0L)
        val mode = reply.optString("mode").ifEmpty { null }
        val batteryStatus = reply.optString("batteryStatus").ifEmpty { null }
        val configured = reply.optBoolean("configured", false)
        val controlEffective = if (reply.has("controlEffective")) {
            reply.optBoolean("controlEffective")
        } else null
        val stopThreshold = nullableInt(reply, "stopThreshold")
        val resumeThreshold = nullableInt(reply, "resumeThreshold")

        val next = ChargeControlState(
            supported = if (supported) true else false,
            chargingAllowed = allowed,
            paused = paused && plugged,
            charging = plugged,
            level = level,
            reason = reason,
            path = path,
            revision = revision,
            mode = mode,
            batteryStatus = batteryStatus,
            stopThreshold = stopThreshold,
            resumeThreshold = resumeThreshold,
            configured = configured,
            controlEffective = controlEffective
        )

        val stateChanged = lastPublished != next
        val actionChanged = action != lastAction
        publish(next)

        if (action == "write-failed") {
            AppDiagnostics.record("charge.error", JSONObject().apply {
                put("action", action)
                put("level", level ?: JSONObject.NULL)
                put("charging", plugged)
                put("message", reason ?: "充电节点写入失败")
                put("details", reply)
            })
        } else if (stateChanged || actionChanged) {
            AppDiagnostics.record("charge.state", JSONObject().apply {
                put("enabled", options.chargeLimitEnabled)
                put("supported", next.supported ?: JSONObject.NULL)
                put("allowed", next.chargingAllowed)
                put("paused", next.paused)
                put("configured", configured)
                put("controlEffective", controlEffective ?: JSONObject.NULL)
                put("charging", plugged)
                put("level", level ?: JSONObject.NULL)
                put("action", action)
                put("mode", mode ?: JSONObject.NULL)
                put("batteryStatus", batteryStatus ?: JSONObject.NULL)
                put("stopThreshold", stopThreshold ?: JSONObject.NULL)
                put("resumeThreshold", resumeThreshold ?: JSONObject.NULL)
                put("reason", reason ?: JSONObject.NULL)
                put("path", path ?: JSONObject.NULL)
                if (action != "hold" || !supported) put("details", reply)
            })
        }
        lastAction = action
    }

    private fun nullableInt(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        return runCatching { json.getInt(key) }.getOrNull()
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
        const val RESUME_AT = 20
    }
}
