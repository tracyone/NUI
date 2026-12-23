package com.nui.launcher.car

import java.util.concurrent.CopyOnWriteArrayList

/**
 * CarPlay 界面会话状态。
 *
 * 由无障碍服务（VoiceAssistService）根据前台窗口判断 CarPlay 界面是否在前台，
 * 只在进入/退出 CarPlay 界面时切换一次，供桌面执行：
 *  - 进入：切换音频源到 CarPlay、停止高德导航、暂停 NUI 音乐/视频、挂起巡航广播接收；
 *  - 退出：切换音频源到我的音乐、恢复巡航广播接收；导航/音乐不自动恢复。
 */
object CarPlaySession {
    /** 现代车机 CarPlay 界面所在的包（stage-3 的 /system/app/CarPlay/CarPlay.apk） */
    const val UI_PACKAGE = "com.humaxdigital.carplay"

    fun interface Listener {
        fun onCarPlayForegroundChanged(foreground: Boolean)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    var isForeground: Boolean = false
        private set

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun updateForeground(foreground: Boolean) {
        val changed = synchronized(this) {
            if (isForeground == foreground) false else {
                isForeground = foreground
                true
            }
        }
        if (!changed) return
        listeners.forEach { runCatching { it.onCarPlayForegroundChanged(foreground) } }
    }
}
