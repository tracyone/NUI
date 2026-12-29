package com.nui.launcher.car

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * 当前车机主音频源 LAS 记录器。
 *
 * 由桌面音乐区统一维护（定时轮询原厂 CarAudioServiceEx.getCurrentAudioMode），
 * 音乐区据此显示当前音频源，按键映射暂停/播放也读取这里的最新记录。
 *
 * 只记录原厂 isMediaSource 认可的 6 个主音源：
 *   1 FM / 2 AM / 3 我的音乐 / 4 在线音乐(QQ音乐) / 5 蓝牙音乐 / 8 CarPlay。
 * 导航播报、语音、提示音、通话等瞬时音源不覆盖已记录的主音源，避免音乐区和按键恢复被带偏；
 * LAS_UNKNOWN(0) 同样不覆盖，保证按键暂停把输出切空后仍记得暂停前的音源。
 */
object AudioSourceTracker {
    private const val TAG = "NUI.AudioSourceTracker"
    private const val POLL_MS = 1000L

    const val LAS_UNKNOWN = 0
    const val LAS_RADIO_FM = 1
    const val LAS_RADIO_AM = 2
    const val LAS_USB = 3
    const val LAS_ONLINEMUSIC = 4
    const val LAS_BT_AUDIO = 5
    const val LAS_CARLIFE_MEDIA = 8

    /** 模拟器/无车机环境调试覆盖：adb shell settings put global nui_debug_audio_source 5 */
    private const val DEBUG_KEY = "nui_debug_audio_source"

    private val MEDIA_SOURCES = setOf(
        LAS_RADIO_FM,
        LAS_RADIO_AM,
        LAS_USB,
        LAS_ONLINEMUSIC,
        LAS_BT_AUDIO,
        LAS_CARLIFE_MEDIA,
    )

    /** 最近一次记录的主音频源；null 表示尚未读到（例如模拟器无车机服务） */
    @Volatile
    var current: Int? = null
        private set

    /** 主音频源变化回调（主线程） */
    @Volatile
    var onChange: ((Int?) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var running = false
    private var generation = 0

    fun isMyMusic(source: Int?): Boolean = source == LAS_USB

    /** 是否是“我的音乐”之外的可记录主音频源 */
    fun isExternal(source: Int?): Boolean = source != null && source in MEDIA_SOURCES && source != LAS_USB

    fun label(source: Int): String = when (source) {
        LAS_RADIO_FM -> "FM 收音机"
        LAS_RADIO_AM -> "AM 收音机"
        LAS_USB -> "我的音乐"
        LAS_ONLINEMUSIC -> "QQ音乐"
        LAS_BT_AUDIO -> "蓝牙音乐"
        LAS_CARLIFE_MEDIA -> "CarPlay"
        else -> "未知音频源"
    }

    @Synchronized
    fun start(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (thread == null) {
            thread = HandlerThread("nui-audio-source").apply { start() }
            worker = Handler(thread!!.looper)
        }
        if (running) return
        running = true
        val gen = ++generation
        val h = worker ?: return
        h.removeCallbacksAndMessages(null)
        val poll = object : Runnable {
            override fun run() {
                if (!running || generation != gen) return
                val raw = readSource(appCtx)
                val tracked = raw?.takeIf { it in MEDIA_SOURCES }
                if (tracked != null && tracked != current) {
                    current = tracked
                    Log.i(TAG, "记录音频源 LAS=$tracked (${label(tracked)})")
                    mainHandler.post {
                        if (running && generation == gen) onChange?.invoke(tracked)
                    }
                }
                if (running && generation == gen) h.postDelayed(this, POLL_MS)
            }
        }
        h.post(poll)
    }

    @Synchronized
    fun stop() {
        running = false
        generation++
        worker?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null
        worker = null
    }

    private fun readSource(ctx: Context): Int? {
        val debug = runCatching {
            Settings.Global.getString(ctx.contentResolver, DEBUG_KEY)?.trim()?.toIntOrNull()
        }.getOrNull()
        if (debug != null) return debug
        return runCatching { CarProps.getAudioSource(ctx) }
            .onFailure { Log.w(TAG, "读取当前音频源失败：${it.message}") }
            .getOrNull()
    }
}
