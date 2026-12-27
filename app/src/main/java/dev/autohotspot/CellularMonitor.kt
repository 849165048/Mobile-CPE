package dev.autohotspot

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import org.json.JSONObject

/** Radio collection owns a separate ROOT channel and cannot stall the sharing reconciler. */
internal class CellularMonitor(context: Context) : AutoCloseable {
    private val root = RootClient(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastState: String? = null
    init {
        scope.launch {
            while (isActive) {
                val value = try {
                    val raw = root.request("cellular").getJSONObject("cellular")
                    val fingerprint = raw.toString()
                    if (lastState != fingerprint) {
                        lastState = fingerprint
                        AppDiagnostics.record("cellular.state", raw)
                    }
                    val cellular = CellularInfo.parse(raw, SystemClock.elapsedRealtime())
                    publishRadio(raw)
                    cellular
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (unavailable: Exception) {
                    AppDiagnostics.record("cellular.error", JSONObject().apply {
                        put("type", unavailable.javaClass.name)
                        put("message", unavailable.message ?: "")
                    })
                    CellularInfo(channelStatus = "ROOT_UNAVAILABLE", ambrStatus = "ROOT_UNAVAILABLE")
                }
                Router.update { it.copy(cellular = value) }
                delay(5000)
            }
        }
    }
    private fun publishRadio(raw: JSONObject) {
        val operator = raw.optString("operator", "").trim()
        val networkType = raw.optInt("networkType", -1)
        val dbm = if (raw.has("dbm") && !raw.isNull("dbm")) raw.optInt("dbm", Int.MIN_VALUE) else Int.MIN_VALUE
        val level = if (raw.has("signalLevel") && !raw.isNull("signalLevel")) raw.optInt("signalLevel", -1) else -1
        val generation = radioGeneration(networkType)
        if (operator.isEmpty() && generation == null && dbm == Int.MIN_VALUE && level < 0) return

        Router.update { current ->
            current.copy(
                operator = operator.ifEmpty { current.operator },
                generation = generation ?: current.generation,
                dbm = dbm.takeIf { it in -160..-20 } ?: current.dbm,
                signal = level.takeIf { it in 0..4 } ?: current.signal
            )
        }
    }

    private fun radioGeneration(type: Int): String? = when (type) {
        20 -> "5G SA"
        13, 19 -> "4G"
        3, 5, 6, 8, 9, 10, 12, 14, 15 -> "3G"
        1, 2, 4, 7, 11, 16 -> "2G"
        else -> null
    }

    override fun close() {
        scope.cancel(); root.close()
        Router.update { it.copy(cellular = CellularInfo(channelStatus = "PAUSED", ambrStatus = "PAUSED")) }
    }
}
