package com.nui.launcher.voice

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * 语音助手唤醒感知（无障碍服务）。
 *
 * 只做一件事：判断"语音助手窗口是否出现了"，然后通过 [VoiceAssistBus] 通知宿主。
 * 不读取屏幕文字（当前阶段用不上），只依赖 TYPE_WINDOW_STATE_CHANGED 的包名/类名，
 * 所以对语音界面是自绘/WebView 的车机同样有效。
 *
 * 结束判断的三个来源：
 *  1. 别的窗口（桌面/别的应用）成为前台 → 400ms 后判定语音结束；
 *  2. 语音窗口自身还有内容变化 → 延长活跃时长；
 *  3. 最长兜底：[MAX_ACTIVE_MS] 后强制结束，防止卡在"一直隐藏地图"。
 */
class VoiceAssistService : AccessibilityService() {

    companion object {
        private const val TAG = "NuiVoiceAssist"
        /** 语音窗口消失后，等这么久再恢复悬浮地图（避免开口/收尾时闪一下） */
        private const val END_DELAY_MS = 400L
        /** 语音界面有内容变化就延长，超过这个时长没有任何事件则强制结束 */
        private const val MAX_ACTIVE_MS = 15_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var activeSince = 0L
    private var lastVoicePkg: String? = null

    private val endRunnable = Runnable {
        if (!VoiceAssistBus.active) return@Runnable
        Log.d(TAG, "voice end")
        activeSince = 0L
        lastVoicePkg = null
        VoiceAssistBus.setActive(false)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "service connected, enabled=${VoiceAssist.enabled(this)}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val pkg = e.packageName?.toString()
        val cls = e.className?.toString()
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // 只关心窗口切换，不读取屏幕内容
                Log.d(TAG, "window: $pkg / $cls")
                if (!VoiceAssist.enabled(this)) {
                    if (VoiceAssistBus.active) handler.post(endRunnable)
                    return
                }
                if (VoiceAssist.isVoiceWindow(pkg)) {
                    startActive(pkg)
                } else if (VoiceAssistBus.active) {
                    // 有新窗口顶上来（回到桌面/别的应用）：语音界面已经退了
                    handler.removeCallbacks(endRunnable)
                    handler.postDelayed(endRunnable, END_DELAY_MS)
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (VoiceAssistBus.active && pkg != null && pkg == lastVoicePkg) {
                    // 语音界面还在更新（识别文字变化/动效），刷新超时时间
                    handler.removeCallbacks(endRunnable)
                    val elapsed = System.currentTimeMillis() - activeSince
                    if (elapsed < MAX_ACTIVE_MS) handler.postDelayed(endRunnable, MAX_ACTIVE_MS - elapsed)
                }
            }
        }
    }

    private fun startActive(pkg: String?) {
        handler.removeCallbacks(endRunnable)
        lastVoicePkg = pkg
        if (!VoiceAssistBus.active) {
            activeSince = System.currentTimeMillis()
            Log.d(TAG, "voice start: $pkg")
            VoiceAssistBus.setActive(true)
        } else if (activeSince == 0L) {
            activeSince = System.currentTimeMillis()
        }
        val elapsed = System.currentTimeMillis() - activeSince
        handler.postDelayed(endRunnable, (MAX_ACTIVE_MS - elapsed).coerceAtLeast(END_DELAY_MS))
    }

    override fun onInterrupt() {
        handler.removeCallbacks(endRunnable)
        if (VoiceAssistBus.active) VoiceAssistBus.setActive(false)
    }

    override fun onDestroy() {
        handler.removeCallbacks(endRunnable)
        if (VoiceAssistBus.active) VoiceAssistBus.setActive(false)
        super.onDestroy()
    }
}