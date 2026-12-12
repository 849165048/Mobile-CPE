package dev.autohotspot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/**
 * Battery level for the panel header. The value comes from the sticky
 * ACTION_BATTERY_CHANGED broadcast, so the first frame already shows a reading
 * instead of waiting for the next percentage change.
 */
internal class BatteryMonitor(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private var registered = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent != null) publish(intent)
        }
    }

    fun start() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        val sticky = runCatching {
            if (Build.VERSION.SDK_INT >= 33)
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") app.registerReceiver(receiver, filter)
        }.getOrNull()
        registered = true
        sticky?.let(::publish)
    }

    private fun publish(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) (level * 100f / scale).toInt().coerceIn(0, 100) else null
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val charging = when (intent.action) {
            Intent.ACTION_POWER_CONNECTED -> true
            Intent.ACTION_POWER_DISCONNECTED -> false
            else -> status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        }
        Router.update { current ->
            val next = percent ?: current.batteryLevel
            if (next == current.batteryLevel && charging == current.batteryCharging) current
            else current.copy(batteryLevel = next, batteryCharging = charging)
        }
    }

    /** Falls back to the power manager when no sticky broadcast was delivered. */
    fun probe() {
        if (Router.state.value.batteryLevel != null) return
        runCatching {
            val manager = app.getSystemService(PowerManager::class.java)
            val fraction = manager?.getBatteryCapacity()?.takeIf { it in 0.0..100.0 } ?: return
            Router.update { it.copy(batteryLevel = fraction.toInt().coerceIn(0, 100)) }
        }
    }

    override fun close() {
        if (!registered) return
        registered = false
        runCatching { app.unregisterReceiver(receiver) }
    }
}