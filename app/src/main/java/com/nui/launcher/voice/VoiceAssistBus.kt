package com.nui.launcher.voice

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 语音助手唤醒状态总线：无障碍服务（[VoiceAssistService]）与桌面（MainActivity）在同一个进程，
 * 用一个极轻量的单例把"语音唤醒中 / 已结束"传过去，由桌面决定隐藏/恢复高德悬浮地图。
 */
object VoiceAssistBus {

    fun interface Listener {
        /** [active] = true 表示语音助手窗口正在前台 */
        fun onVoiceAssistActiveChanged(active: Boolean)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    var active: Boolean = false
        private set

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        listeners.forEach { runCatching { it.onVoiceAssistActiveChanged(value) } }
    }
}