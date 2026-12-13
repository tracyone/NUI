package com.nui.launcher.nav

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import com.nui.launcher.voice.NuiTts

/**
 * 高德 → NUI 的"隧道播报"通道。
 *
 * 背景：高德 9.5 通用版没有可自定义文本的语音通道（`se.playText()` 是 `di` 空实现，
 * 引擎的 `AndroidAudioControl.playByTextToSpeech` 全程不调用），所以隧道播报改由高德
 * 发一条定向广播，NUI 用自己的系统语音（[NuiTts]）开口。
 *
 * 协议（高德侧 `com.nui.amapbridge.TunnelMode.notifyNui`）：
 * ```
 * action = com.nui.amap.TUNNEL_VOICE
 * package = com.nui.launcher          // 定向广播，不受隐式广播限制
 * extra   event = "enter" | "exit"
 * extra   text  = "自动隧道模式" | "退出隧道模式"   // 可选，缺省用本文件的默认文案
 * extra   src   = "amap"
 * extra   ts    = 发送时刻（毫秒）
 * ```
 * 同一事件 4 秒内只播一次（高德侧 ARM 是秒级回调，虽有状态机防重入，这里再兜一层）。
 */
object AmapTunnelSignal {
    private const val TAG = "AmapTunnelSignal"

    const val ACTION = "com.nui.amap.TUNNEL_VOICE"
    private const val DEDUPE_MS = 4000L

    private var lastEvent = ""
    private var lastAt = 0L

    fun filter(): IntentFilter = IntentFilter(ACTION)

    /** 收到广播后调用；返回是否真的播报了 */
    fun onReceive(context: Context, intent: Intent?): Boolean {
        if (intent == null || intent.action != ACTION) return false
        val event = intent.getStringExtra("event")?.trim().orEmpty()
        if (event != "enter" && event != "exit") {
            Log.w(TAG, "ignore event=$event")
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (event == lastEvent && now - lastAt < DEDUPE_MS) {
            Log.i(TAG, "dedupe $event")
            return false
        }
        val text = intent.getStringExtra("text")?.takeIf { it.isNotBlank() }
            ?: if (event == "enter") "自动隧道模式" else "退出隧道模式"
        lastEvent = event
        lastAt = now
        Log.i(TAG, "speak($event): $text")
        // NuiTts 内部是全局单例引擎，这里按官方用法每次 new 即可
        NuiTts(context.applicationContext).speak(text)
        return true
    }
}
