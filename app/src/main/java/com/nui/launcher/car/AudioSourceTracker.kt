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
 *   1 FM / 2 AM / 3 我的音乐 / 4 在线音乐 / 5 蓝牙音乐 / 8 CarPlay。
 * 在线音乐源(4)下再读取原厂 LAST_MEDIA_MODE 区分具体 App：10=QQ音乐、11=听伴；
 * 其他值只显示“在线音乐”，不再错误地一律标成 QQ 音乐。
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

    /** 车机固件自带 QQ 音乐包名（/vendor/app/HumaxQQMusic/HumaxQQMusic.apk） */
    const val BUILTIN_QQ_MUSIC_PACKAGE = "com.humaxdigital.automotive.qqmusic"

    /** 原厂 Settings.Global 中记录最后使用的媒体 App 模式 */
    private const val LAST_MEDIA_MODE_KEY = "android.extension.car.LAST_MEDIA_MODE"
    const val ONLINE_MODE_QQ_MUSIC = 10
    const val ONLINE_MODE_TINGBAN = 11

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

    /** 在线音乐源(4)当前对应的原厂 LAST_MEDIA_MODE；其他音源或未知时为 -1 */
    @Volatile
    var onlineMode: Int = -1
        private set

    /** 主音频源或在线音乐 App 变化回调（主线程） */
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

    /** 当前主音频源是否为车机自带 QQ 音乐（在线音乐源 LAS=4 且 LAST_MEDIA_MODE=10） */
    fun isBuiltInQqMusic(): Boolean =
        current == LAS_ONLINEMUSIC && onlineMode == ONLINE_MODE_QQ_MUSIC

    fun label(source: Int, onlineMode: Int = this.onlineMode): String = when (source) {
        LAS_RADIO_FM -> "FM 收音机"
        LAS_RADIO_AM -> "AM 收音机"
        LAS_USB -> "我的音乐"
        LAS_ONLINEMUSIC -> when (onlineMode) {
            ONLINE_MODE_QQ_MUSIC -> "QQ音乐"
            ONLINE_MODE_TINGBAN -> "听伴"
            else -> "在线音乐"
        }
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
                if (tracked != null) {
                    val mode = if (tracked == LAS_ONLINEMUSIC) readOnlineMode(appCtx) else -1
                    val sourceChanged = tracked != current
                    // 同一在线音乐 LAS 下从 QQ 音乐切到听伴也要触发刷新；-1 视为短暂未知，不覆盖已识别的 App
                    val onlineAppChanged = tracked == LAS_ONLINEMUSIC && mode > 0 && mode != onlineMode
                    if (sourceChanged || onlineAppChanged) {
                        current = tracked
                        onlineMode = if (tracked == LAS_ONLINEMUSIC) mode else -1
                        Log.i(TAG, "记录音频源 LAS=$tracked (${label(tracked, onlineMode)}) onlineMode=$onlineMode")
                        mainHandler.post {
                            if (running && generation == gen) onChange?.invoke(tracked)
                        }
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

    private fun readOnlineMode(ctx: Context): Int = runCatching {
        Settings.Global.getInt(ctx.contentResolver, LAST_MEDIA_MODE_KEY, -1)
    }.onFailure { Log.w(TAG, "读取在线音乐模式失败：${it.message}") }.getOrDefault(-1)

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
