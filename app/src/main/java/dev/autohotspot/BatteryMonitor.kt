package dev.autohotspot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build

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
            // EXTRA_TEMPERATURE is tenths of a degree and only rides on the sticky
            // battery broadcast, so a power plug event must keep the last reading.
            val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            val temperature = if (tenths != Int.MIN_VALUE && tenths > 0) tenths / 10.0 else current.batteryTempC
            // EXTRA_VOLTAGE is millivolts and rides on the same sticky broadcast.
            val millivolts = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
            val voltage = if (millivolts > 0) millivolts / 1000.0 else current.batteryVoltageV
            val next = percent ?: current.batteryLevel
            if (next == current.batteryLevel && charging == current.batteryCharging && voltage == current.batteryVoltageV &&
                temperature == current.batteryTempC) current
            // Voltage has to ride along: it is the only in-process source, and without it
            // the panel can never derive wattage (V × A).
            else current.copy(batteryLevel = next, batteryCharging = charging, batteryTempC = temperature,
                batteryVoltageV = voltage ?: current.batteryVoltageV)
        }
    }

    override fun close() {
        if (!registered) return
        registered = false
        runCatching { app.unregisterReceiver(receiver) }
    }
}