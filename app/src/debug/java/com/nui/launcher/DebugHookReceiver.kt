package com.nui.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.nui.launcher.climate.ClimateHost
import com.nui.launcher.settings.KeyMapConfig
import com.nui.launcher.settings.KeyMapRecord
import com.nui.launcher.voice.VoiceAssistBus

/**
 * 调试用入口（只在 debug 包里）：
 *   adb shell am broadcast -a com.nui.launcher.DEBUG --es cmd set_keymap --ei key 131 --es action climate_toggle
 *   adb shell am broadcast -a com.nui.launcher.DEBUG --es cmd climate_toggle
 *   adb shell am broadcast -a com.nui.launcher.DEBUG --es cmd state
 */
class DebugHookReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getStringExtra("cmd")) {
            "set_keymap" -> {
                val key = intent.getIntExtra("key", -1)
                val action = intent.getStringExtra("action") ?: return
                if (key >= 0) KeyMapConfig.add(context, KeyMapRecord(key, action))
                Log.i("NuiDebug", "set_keymap key=$key action=$action")
            }
            "climate_toggle" -> {
                val r = ClimateHost.toggle(context)
                Log.i("NuiDebug", "climate_toggle -> $r, foreground=${VoiceAssistBus.currentPackage}")
            }
            "state" -> Log.i(
                "NuiDebug",
                "foreground=${VoiceAssistBus.currentPackage} voice=${VoiceAssistBus.active} keymap=${KeyMapConfig.load(context)}",
            )
        }
    }
}
