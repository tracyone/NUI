package com.nui.launcher.fuel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import java.util.Locale

/**
 * 油耗统计调试注入入口（adb broadcast，release 包也可用）：
 *
 * adb shell am broadcast -n com.nui.launcher/.fuel.FuelDebugReceiver -a com.nui.launcher.FUEL_DEBUG \
 *   --ef level 86.0 --ef odometer 10090 --ef capacity 47.0 [--ei range 320] [--el time 1760000000000]
 *
 * 可选 --ez reset true 清空统计。数据走与真实采样相同的 FuelRepository.observe 判定逻辑。
 */
class FuelDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        val extras: Bundle? = intent.extras
        Thread({
            try {
                if (boolExtra(extras, "reset")) {
                    FuelRepository.clear(app)
                    Log.i(TAG, "fuel debug reset")
                }
                val level = floatExtra(extras, "level")
                if (level != null) {
                    val snap = FuelRepository.load(app)
                    val odo = floatExtra(extras, "odometer")
                        ?: floatExtra(extras, "odo")
                        ?: snap.currentOdoKm ?: 0f
                    val cap = floatExtra(extras, "capacity")
                        ?: snap.capacityL
                    val range = intExtra(extras, "range") ?: snap.rangeKm
                    val time = longExtra(extras, "time") ?: System.currentTimeMillis()
                    val res = FuelRepository.observe(
                        app,
                        FuelReading(level, odo, cap, range, time),
                    )
                    Log.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "fuel debug sample: level=%.2f odo=%.1f cap=%.1f range=%s time=%d -> %s record=%s",
                            level, odo, cap, range?.toString() ?: "-", time,
                            res.action, res.record?.let { String.format(Locale.US, "+%.2fL", it.addedLiters) } ?: "-"
                        )
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "fuel debug error: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                pending.finish()
            }
        }, "NUI.FuelDebug").apply { isDaemon = true }.start()
    }

    private fun raw(extras: Bundle?, key: String): Any? = extras?.get(key)

    private fun floatExtra(extras: Bundle?, key: String): Float? {
        val v = raw(extras, key) ?: return null
        return when (v) {
            is Number -> v.toFloat().takeIf { it.isFinite() }
            is String -> v.trim().toFloatOrNull()
            else -> null
        }
    }

    private fun intExtra(extras: Bundle?, key: String): Int? {
        val v = raw(extras, key) ?: return null
        return when (v) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    private fun longExtra(extras: Bundle?, key: String): Long? {
        val v = raw(extras, key) ?: return null
        return when (v) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }
    }

    private fun boolExtra(extras: Bundle?, key: String): Boolean {
        val v = raw(extras, key) ?: return false
        return when (v) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true) || v == "1"
            is Number -> v.toInt() != 0
            else -> false
        }
    }

    companion object {
        private const val TAG = "NUI.Fuel"
    }
}