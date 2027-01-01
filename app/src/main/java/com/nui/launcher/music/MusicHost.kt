package com.nui.launcher.music

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaMetadata

import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import android.content.BroadcastReceiver
import android.content.IntentFilter
import com.nui.launcher.AutoReturn
import com.nui.launcher.car.CarAudioSourceController
import com.nui.launcher.car.AudioSourceTracker
import com.nui.launcher.car.CarPlaySession
import com.nui.launcher.UiTheme
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import kotlin.math.min
import com.nui.launcher.NuiToast
import com.nui.launcher.R
import com.nui.launcher.settings.KeyMapMusicToggle

/**
 * 右侧音乐区：通过 MediaSession 读取当前正在播放的歌曲（标题/艺术家/封面/歌词），
 * 并提供播放/暂停、上一首、下一首控制。
 *
 * 实现"协议方式"获取歌曲信息：MediaSession 是 Android 标准 API，
 * 所有注册了媒体会话的音乐 App（QQ音乐/网易云/酷狗/Spotify 等）都能读取。
 * 歌词来源（统一走网易云）：
 *   1. 网易云歌词（LyricFetcher 按"歌名+歌手"从 music.163.com 抓 LRC，所有绑定音乐统一使用）；
 *   2. 网易云结果到达前，暂显 MediaSession 元数据 LYRIC / 通知 bigText 歌词作兜底。
 * LRC 解析后按播放进度滚动高亮。
 * 无歌词时显示"暂无歌词"。
 *
 * 无会话或未播放时：显示"点击打开音乐"启动卡（点击拉起首选音乐 App）。
 * 右上角"切换"按钮 / 长按音乐区：选择首选音乐 App（切换 QQ/酷我等）。
 *
 * 注意：读取其它 App 的 MediaSession 需要"通知监听"权限（系统会弹授权页），
 * 未授权则降级为启动卡。
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
class MusicHost(
    private val context: Context,
    private val container: FrameLayout,
) {
    /** 外部条件（倒档 / 语音助手 / 导航候选列表）是否应暂停自动启动倒计时 */
    var autoLaunchPauseChecker: (() -> Boolean)? = null
    /** 音乐外观：经典（小矩形卡片，歌名+歌手+播放/上下首按钮）/ 黑胶唱片（唱碟+唱臂+旋转） */
    enum class MusicStyle { CLASSIC, VINYL }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val sessionManager =
        context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    private val notificationListener = ComponentName(context, MusicListenerService::class.java)
    private val lbm = LocalBroadcastManager.getInstance(context)
    private var hasPermission = false
    private val handler = Handler(Looper.getMainLooper())
    /** 尚未到点的自动启动音乐任务，CarPlay 连接后可立即取消 */
    private var autoLaunchTask: Runnable? = null
    /** 音乐自动启动倒计时截止时刻（elapsedRealtime）、暂停状态与暂停时剩余毫秒 */
    private var autoLaunchDeadlineMs = 0L
    private var autoLaunchPaused = false
    private var autoLaunchPausedRemainingMs = -1L
    /** 当前 NUI 启动周期内是否曾请求过自动启动音乐（CarPlay 连接时延后，断开后可补执行） */
    private var autoLaunchWanted = false
    /** 自动启动音乐触发的自动返回桌面 token，CarPlay 连接时取消，避免把 CarPlay 拉回桌面 */
    private var autoLaunchReturnToken: Int? = null
    /** 网络歌词数据源：按歌名+歌手从网易云抓 LRC（酷我车机版不暴露歌词接口，原 AIDL 方案已废弃） */
    private val lyricFetcher = LyricFetcher(context)
    /** 当前已发起网络抓词的歌 key（"title||artist"），用于防止同一首重复请求 */
    private var lyricFetchKey: String? = null
    /** 唱碟旋转动画（播放时旋转，暂停时停止） */
    private var discRotationAnim: ObjectAnimator? = null
    /** 由 NUI 播报触发的暂停；只有这种情况才在播报结束后自动恢复 */
    @Volatile private var ttsPausedMusic = false

    /** 由视频播放触发的暂停；只有这种情况才在关闭视频后自动恢复 */
    @Volatile private var videoPausedMusic = false

    /**
     * UI 挂起：视频播放器（复用音乐窗口）激活期间置 true，此时 renderPlaying/renderEmpty
     * 不再覆盖容器内容，避免音乐会话变化把正在播放的视频顶掉。视频关闭后置 false 并 refresh。
     */
    @Volatile var uiSuspended = false

    /** 右侧面板自适应分配给音乐区的可用高度（px）；<=0 表示尚未计算 */
    @Volatile private var adaptiveHeightPx = 0
    /** 经典样式当前视图引用：空间压缩时逐级隐藏歌名/歌手，最低只保留三颗控制按钮 */
    private var compactCol: LinearLayout? = null
    private var compactSource: View? = null
    private var compactTitle: TextView? = null
    private var compactArtist: TextView? = null
    private var compactRow: View? = null
    private var compactRowLp: LinearLayout.LayoutParams? = null
    private var compactLevel = -1
    /** 封面已交给右侧面板全区域背景显示时，音乐容器自身不再铺封面（避免小区域里拉伸） */
    private var externalCoverMode = false
    /** 封面变化回调：MainActivity 用它更新 rightPanelCover（centerCrop，铺满整个右侧面板） */
    var onCoverChanged: ((Bitmap?) -> Unit)? = null
    /** 检测到音频源切到非“我的音乐”时通知外部（MainActivity 用其暂停视频） */
    var onExternalAudioSource: (() -> Unit)? = null
    /** 判断封面是否可安全显示；返回 null 表示有效，否则返回拒绝原因（供日志诊断） */
    private fun coverRejectReason(bitmap: Bitmap?): String? {
        if (bitmap == null) return "null"
        if (bitmap.isRecycled) return "recycled"
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8) return "too-small ${w}x$h"
        return try {
            val readable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                bitmap.config == Bitmap.Config.HARDWARE
            ) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            } else bitmap
            // 缩到 32x32 覆盖整张图，避免逐像素扫大图卡顿，也能保留小面积亮色细节
            val grid = if (readable.width > 48 || readable.height > 48) {
                Bitmap.createScaledBitmap(readable, 32, 32, false)
            } else readable
            val pixels = IntArray(grid.width * grid.height)
            grid.getPixels(pixels, 0, grid.width, 0, 0, grid.width, grid.height)
            if (grid !== readable) grid.recycle()
            var opaque = 0
            var maxChannel = 0
            for (px in pixels) {
                if (Color.alpha(px) > 16) {
                    opaque++
                    maxChannel = maxOf(maxChannel, Color.red(px), Color.green(px), Color.blue(px))
                }
            }
            when {
                opaque == 0 -> "transparent"
                maxChannel < 10 -> "pure-black(maxChannel=$maxChannel)"
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun logRejectedCover(source: String, pkg: String?, title: String?, bitmap: Bitmap?) {
        val reason = coverRejectReason(bitmap) ?: return
        val key = "$source|${pkg.orEmpty()}|${title.orEmpty()}|${bitmap?.width}x${bitmap?.height}|$reason"
        if (key == lastCoverRejectKey) return
        lastCoverRejectKey = key
        Log.w(TAG, "忽略无效封面 source=$source pkg=${pkg.orEmpty()} title=\"${title.orEmpty()}\" size=${bitmap?.width}x${bitmap?.height} reason=$reason")
    }

    private fun startCoverSettle(title: String, now: Long) {
        coverSettleTitle = title
        coverSettleAt = now + COVER_SETTLE_MS
        pendingCover = null
        pendingCoverTitle = ""
        handler.removeCallbacks(coverSettleRunnable)
        handler.postDelayed(coverSettleRunnable, COVER_SETTLE_MS)
    }

    private fun isCoverSettling(title: String?): Boolean {
        val t = title?.takeIf { it.isNotBlank() } ?: coverSettleTitle
        return t.isNotBlank() && t == coverSettleTitle &&
            android.os.SystemClock.elapsedRealtime() < coverSettleAt
    }

    private fun stagePendingCover(title: String?, bitmap: Bitmap?) {
        if (bitmap == null || coverRejectReason(bitmap) != null) return
        pendingCoverTitle = title.orEmpty()
        pendingCover = bitmap
    }

    private fun sameCover(a: Bitmap?, b: Bitmap?): Boolean {
        if (a === b) return true
        if (a == null || b == null || a.isRecycled || b.isRecycled) return false
        return runCatching { a.sameAs(b) }.getOrDefault(false)
    }

    private fun pauseForTts() {
        val c = currentController ?: return
        val st = c.playbackState ?: return
        // 已在暂停态：这次播报不改动它，也不在结束后恢复（保持用户原有状态）
        if (st.state != PlaybackState.STATE_PLAYING) return
        // 与「用户按暂停按钮」完全同路径：置 userPaused 并取消排队的自动播放，
        // 否则 PAUSED 回调会走 maybeAutoResume()，800ms 后把音乐自动救活。
        userPause()
        runCatching { c.transportControls.pause() }
        ttsPausedMusic = true
        Log.i(TAG, "播报开始：暂停音乐 ${c.packageName}")
    }

    private fun resumeAfterTts() {
        if (!ttsPausedMusic) return
        ttsPausedMusic = false
        // 与「用户按播放按钮」同路径：先清暂停标志，再 play()
        if (carPlaySuppressed) {
            Log.i(TAG, "播报结束：CarPlay 屏蔽中，不恢复音乐")
            return
        }
        userPaused = false
        cancelAllAuto()
        runCatching { currentController?.transportControls?.play() }
        Log.i(TAG, "播报结束：恢复音乐")
    }

    /**
     * 播放视频时暂停音乐：仅当音乐正在播放才暂停，并记录，关闭视频后由 [resumeAfterVideo] 恢复。
     * 与 [pauseForTts] 同路径（userPause + transportControls.pause），避免 maybeAutoResume 自动救活。
     */
    fun pauseForVideo() {
        val c = currentController ?: return
        val st = c.playbackState ?: return
        if (st.state != PlaybackState.STATE_PLAYING) return
        userPause()
        runCatching { c.transportControls.pause() }
        videoPausedMusic = true
        Log.i(TAG, "视频开始：暂停音乐 ${c.packageName}")
    }

    /** 关闭视频后恢复音乐：仅恢复被视频暂停的音乐，不打扰用户原本就暂停/未在播的状态。 */
    fun resumeAfterVideo() {
        if (!videoPausedMusic) return
        videoPausedMusic = false
        if (carPlaySuppressed) {
            Log.i(TAG, "视频结束：CarPlay 屏蔽中，不恢复音乐")
            return
        }
        userPaused = false
        cancelAllAuto()
        runCatching { currentController?.transportControls?.play() }
        Log.i(TAG, "视频结束：恢复音乐")
    }

    /** 由语音助手唤醒触发的暂停；只有这种情况才在语音窗口消失后自动恢复 */
    @Volatile private var voicePausedMusic = false

    /**
     * 语音助手唤醒时暂停音乐：仅当音乐正在播放才暂停，并记录，语音结束后由 [resumeAfterVoice] 恢复。
     * 与 [pauseForTts] 同路径（userPause + transportControls.pause），避免 maybeAutoResume 自动救活。
     */
    fun pauseForVoice() {
        val c = currentController ?: return
        val st = c.playbackState ?: return
        if (st.state != PlaybackState.STATE_PLAYING) return
        userPause()
        runCatching { c.transportControls.pause() }
        voicePausedMusic = true
        Log.i(TAG, "语音唤醒：暂停音乐 ${c.packageName}")
    }

    /** CarPlay 进入前台/自动开关电前：仅在绑定/NUI 音乐正在播放时暂停，不自动恢复（等同用户暂停） */
    fun pauseForCarPlay() {
        val c = currentController ?: return
        val st = c.playbackState ?: return
        if (st.state != PlaybackState.STATE_PLAYING) return
        userPause()
        runCatching { c.transportControls.pause() }
        Log.i(TAG, "CarPlay 进入前台：暂停音乐 ${c.packageName}")
    }

    /**
     * CarPlay 连接状态变化时屏蔽/恢复"启动桌面后自动启动音乐"及它带出的自动播放、自动返回桌面。
     * 连接时取消所有尚未执行的自动启动/自动播放/自动返回，避免 CarPlay 界面被音乐或 HOME 打断；
     * 断开后若本次 NUI 启动还没自动启动过音乐，再按原配置延迟补一次（与地图自动启动一致）。
     */
    fun setCarPlaySuppressed(suppressed: Boolean) {
        if (carPlaySuppressed == suppressed) return
        carPlaySuppressed = suppressed
        if (suppressed) {
            autoLaunchTask?.let { handler.removeCallbacks(it) }
            autoLaunchTask = null
            autoLaunchDeadlineMs = 0L
            autoLaunchPaused = false
            autoLaunchPausedRemainingMs = -1L
            autoLaunchReturnToken?.let { AutoReturn.cancel(it) }
            autoLaunchReturnToken = null
            cancelAllAuto()
            Log.i(TAG, "CarPlay 已连接：取消待执行的自动启动音乐/自动播放/自动返回")
        } else {
            Log.i(TAG, "CarPlay 已断开：恢复自动启动音乐判断")
            if (autoLaunchWanted && !autoLaunched &&
                UiTheme.musicAutoLaunchEnabled(context) &&
                !runCatching { CarPlaySession.isLinked(context) }.getOrDefault(false)
            ) {
                prefs.getString(KEY_APP, null)?.let { scheduleAutoLaunch(it) }
            }
        }
    }

    /** 检测到音频源切到非“我的音乐”：暂停绑定音乐并通知暂停视频，不自动恢复 */
    private fun pauseForExternalAudioSource() {
        userPause()
        cancelAllAuto()
        val c = currentController
        val st = c?.playbackState
        if (c != null && st?.state == PlaybackState.STATE_PLAYING) {
            runCatching { c.transportControls.pause() }
            Log.i(TAG, "检测到外部音频源：暂停音乐 ${c.packageName}")
        }
        onExternalAudioSource?.invoke()
    }

    /** 外部暂停条件变化：暂停/恢复音乐自动启动倒计时（保留剩余时间），暂停时取消排队的自动播放 */
    fun syncAutoLaunchPause(paused: Boolean) {
        if (paused) pauseAutoLaunch() else resumeAutoLaunch()
    }

    private fun pauseAutoLaunch() {
        val task = autoLaunchTask
        if (task != null && !autoLaunchPaused) {
            handler.removeCallbacks(task)
            autoLaunchPaused = true
            autoLaunchPausedRemainingMs = (autoLaunchDeadlineMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            Log.i(TAG, "暂停音乐自动启动倒计时，剩余 ${autoLaunchPausedRemainingMs}ms")
        }
        cancelAllAuto()
    }

    private fun resumeAutoLaunch() {
        if (!autoLaunchPaused) return
        autoLaunchPaused = false
        val remaining = autoLaunchPausedRemainingMs
        autoLaunchPausedRemainingMs = -1L
        val task = autoLaunchTask
        if (task == null || carPlaySuppressed) return
        autoLaunchDeadlineMs = android.os.SystemClock.elapsedRealtime() + remaining
        Log.i(TAG, "恢复音乐自动启动倒计时，剩余 ${remaining}ms")
        if (remaining > 0) handler.postDelayed(task, remaining) else task.run()
    }

    private fun shouldPauseAutoLaunch(): Boolean =
        runCatching { autoLaunchPauseChecker?.invoke() == true }.getOrDefault(false)

    /** 挂 P 档：仅当音乐正在播放时暂停一次（等同用户暂停，不自动恢复）；不设持续屏蔽 */
    fun pauseForGearP() {
        val c = currentController ?: return
        val st = c.playbackState ?: return
        if (st.state != PlaybackState.STATE_PLAYING) return
        userPause()
        runCatching { c.transportControls.pause() }
        Log.i(TAG, "挂 P 档：暂停音乐 ${c.packageName}")
    }

    /** 语音助手窗口消失后恢复音乐：只恢复被语音暂停的音乐，用户自己暂停的不受影响。 */
    fun resumeAfterVoice() {
        if (!voicePausedMusic) return
        voicePausedMusic = false
        // 语音期间如果又开始了视频播放或 NUI 正在播报，不能把音乐放出来抢声音；
        // 这两种情况各自有恢复入口（resumeAfterVideo / resumeAfterTts），这里只丢弃记录。
        if (uiSuspended || ttsPausedMusic || carPlaySuppressed) {
            Log.i(TAG, "语音结束：视频/播报占用或 CarPlay 屏蔽中，不恢复音乐")
            return
        }
        userPaused = false
        cancelAllAuto()
        runCatching { currentController?.transportControls?.play() }
        Log.i(TAG, "语音结束：恢复音乐")
    }

    init {
        // NUI 发声（速度/红绿灯/问候语）期间主动暂停音乐，发声结束再恢复。
        // 外部声音打断时播放器引擎并不会停，只靠位置推断必然错位，直接走暂停最可靠。
        ttsPauseHook = { pause -> if (pause) pauseForTts() else resumeAfterTts() }
        lyricFetcher.onLyricReady = { lrc, _ ->
            // 对收到的 LRC 做基本一致性校验：不重复采用相同内容
            if (lastLyricRaw != lrc) {
                lastLyricRaw = lrc
                val parsed = parseLrc(lrc)
                if (parsed.isNotEmpty()) {
                    lyrics = parsed
                    lyricHighlight = -1
                    // 不重置 lyricFetchKey：同一首歌保持"已处理"，避免缓存命中→重绘→再请求的循环；
                    // 切歌后 key 变化自然触发新抓取
                    val ctrl = currentController
                    if (ctrl != null) renderPlaying(ctrl)
                } else {
                    // 空解析：没有可滚动歌词，但歌词框仍按开关显示"原因"（不显示错误歌词）
                    lyrics = emptyList(); lyricHighlight = -1
                    lyricReason = "歌词缺少时间轴，无法滚动"
                    updateLyricFloat()
                }
            }
        }
        lyricFetcher.onLyricFailed = { reason ->
            // 只有当前确实没有可用歌词时才把失败原因留到歌词框里，避免覆盖 App 自带歌词
            if (lyrics.isEmpty()) lyricReason = reason
        }
    }
    /** 通知兜底：从 MusicListenerService 本地广播接收通知里的 title/artist/cover/lyric（酷我车机版常用） */
    private val notifyReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: android.content.Intent) {
            val pkg = i.getStringExtra(MusicListenerService.EXTRA_PKG) ?: return
            // 硬绑定：设置了绑定 App 时，其它音乐 App 的通知一律不接收，避免抢占面板/歌词
            val boundApp = prefs.getString(KEY_APP, null)
            if (boundApp != null && pkg != boundApp) {
                Log.d(TAG, "notify[硬绑定] 忽略非绑定 App 通知: pkg=$pkg, 绑定=$boundApp")
                return
            }
            // 未绑定时只兜底当前播放的音乐（按包名匹配，避免覆盖正在播放的其他 App）
            if (currentController?.packageName != null && currentController!!.packageName != pkg) return
            val title = i.getStringExtra(MusicListenerService.EXTRA_TITLE)
            val artist = i.getStringExtra(MusicListenerService.EXTRA_ARTIST)
            val rawCover = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                i.getParcelableExtra(MusicListenerService.EXTRA_COVER, Bitmap::class.java)
            else
                @Suppress("DEPRECATION") i.getParcelableExtra(MusicListenerService.EXTRA_COVER) as? Bitmap
            val lyric = i.getStringExtra(MusicListenerService.EXTRA_LYRIC)
            // 仅在缺值时才填（不覆盖 MediaSession 已有）
            if (!title.isNullOrBlank() && lastTitle.isBlank()) lastTitle = title
            if (!artist.isNullOrBlank() && lastArtist.isBlank()) lastArtist = artist
            // 封面只在通知标题与当前歌曲匹配时才设置（避免切歌后收到上一首的通知导致封面张冠李戴）
            val titleMatch = title.isNullOrBlank() || lastTitle.isBlank() || title == lastTitle
            val coverTitle = title ?: lastTitle
            val settling = isCoverSettling(coverTitle)
            // 只有真的会采用这张通知封面时才校验；已有封面/标题不匹配时直接跳过，省掉大量重复检查
            val cover = if (rawCover != null && titleMatch && (lastCover == null || settling)) {
                if (coverRejectReason(rawCover) == null) {
                    if (settling) {
                        // 稳定期内：先缓存，等切歌延迟结束再采用，避免用过渡图锁死（旧封面暂留避免黑屏）
                        stagePendingCover(coverTitle, rawCover)
                        null
                    } else rawCover
                } else {
                    logRejectedCover("notification", pkg, title, rawCover)
                    null
                }
            } else null
            if (cover != null) {
                lastCover = cover
                lastCoverTitle = coverTitle
                lastCoverFromNotify = true
                lastNotifyCoverTitle = coverTitle
            }
            // App 自己给的歌词最准：只要与当前歌匹配就采用（覆盖网易云/QQ 抓词的结果，
            // 解决"网络搜到的歌词经常是别首歌/翻唱版"的问题）
            if (!lyric.isNullOrBlank()) {
                val nKey = "${title.orEmpty()}|${lrcHash(lyric)}|$titleMatch"
                if (nKey != lastNotifyLogKey) {
                    lastNotifyLogKey = nKey
                    Log.i(LSYNC, "NOTIFY pkg=$pkg title=\"${title.orEmpty()}\" current=\"$lastTitle\""
                        + " titleMatch=$titleMatch hash=${lrcHash(lyric)} len=${lyric.length}"
                        + (if (titleMatch) " 采用" else " 丢弃"))
                }
            }
            if (!lyric.isNullOrBlank() && titleMatch && lyric != lastLyricRaw) {
                lastLyricRaw = lyric
                val parsed = parseLrc(lyric)
                if (parsed.isNotEmpty()) {
                    lyrics = parsed
                    lyricHighlight = -1
                    Log.d(TAG, "采用通知歌词 ${lyric.length} 字")
                }
            }
            // 封面或歌词更新后，立即重绘一次（不等待 refresh() 轮询）
            if (currentController != null && (cover != null || !lyric.isNullOrBlank())) {
                renderPlaying(currentController!!)
            } else if (currentController == null && (!title.isNullOrBlank() || !artist.isNullOrBlank())) {
                // 还没有媒体会话但收到了音乐通知：主动 refresh 拉取会话（解决播放时悬浮歌词不出现的问题）
                refresh()
            }
        }
    }

    /** 原厂 OSD 通知（QQ音乐/听伴/收音机/蓝牙音频）更新：刷新外部音源卡片上的歌名/节目名 */
    private val externalNotifyReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: android.content.Intent) {
            val source = AudioSourceTracker.current
            if (AudioSourceTracker.isExternal(source)) renderAudioSource(source!!, force = true)
        }
    }

    /** 当前正在渲染的控制器，用于注册/注销元数据回调 */
    private var currentController: MediaController? = null
    /** 音乐区当前显示的外部音频源 LAS（非“我的音乐”）；null 表示正常显示音乐 */
    private var displayedExternalSource: Int? = null
    /** 当前外部音源卡片显示的标题（在线音乐下 QQ音乐/听伴会共用 LAS=4，需要按标题判断重绘） */
    private var displayedExternalLabel: String? = null
    /** 外部音源卡片当前展示的歌曲/节目信息 key（变化时强制重绘） */
    private var displayedExternalMetaKey: String? = null
    /** 当前显示的是绑定自带 QQ 音乐但在非 QQ 源时的启动卡 */
    private var displayedBoundQqStart = false
    /** 外部音频源被按键/卡片按钮暂停后，同步刷新播放/暂停按钮图标 */
    private val audioPauseListener: (Boolean) -> Unit = {
        val source = AudioSourceTracker.current
        if (AudioSourceTracker.isExternal(source)) renderAudioSource(source!!, force = true)
    }
    /** 上次渲染时的元数据快照（很多音乐App播放时短暂清空METADATA_KEY_ALBUM_ART，需要缓存避免封面闪没） */
    private var lastTitle: String = ""
    private var lastArtist: String = ""
    private var lastCover: android.graphics.Bitmap? = null
    /** lastCover 所属歌曲标题：用于判断是否仍是上一首封面（稳定期可以暂时保留旧封面避免黑屏） */
    private var lastCoverTitle: String = ""
    /** 通知兜底封面所属歌曲标题（切歌时若 MediaSession 尚未给封面，可保留同标题的通知封面） */
    private var lastNotifyCoverTitle: String = ""
    /** 无效封面（纯黑/透明/过小）日志去重键 */
    private var lastCoverRejectKey: String = ""
    /** 同一条 MediaSession 封面（同一 Bitmap 对象 + 同歌名）只校验一次，避免一次切歌重复校验十几次 */
    private var lastCheckedArt: Bitmap? = null
    private var lastCheckedArtTitle: String = ""
    private var lastCheckedArtReject: String? = null
    /** 当前 lastCover 是否来自通知兜底（用于决定 metadata 后续给出封面时是否再校验升级） */
    private var lastCoverFromNotify: Boolean = false
    private var lastLyricRaw: String? = null
    /** 诊断日志去重：title|lyricHash，避免同一份 metadata 在每次 refresh 时刷屏 */
    private var lastLyricSyncKey: String = ""
    /** 诊断用实例号：进程内若有两个 MusicHost，会在日志的 iid= 上体现出来 */
    private val diagId: String = Integer.toHexString(System.identityHashCode(this))
    /** 诊断去重：被拒的 LYRIC 字段长度 */
    private var lastRejectedLyricLen: Int = -1
    /** 诊断去重：通知歌词日志 */
    private var lastNotifyLogKey: String = ""
    /**
     * 封面稳定期：酷我切歌瞬间 MediaSession 会先带出旧的/过渡封面，约 0.1~0.6 秒后才更新为
     * 真实封面。切歌后先不采用新候选封面（暂留上一首封面避免闪黑），等 [COVER_SETTLE_MS] 再取。
     */
    private var coverSettleTitle: String = ""
    private var coverSettleAt: Long = 0L
    /** 稳定期内拿到的最新候选封面，到期后 metadata 仍未给封面时用它兜底 */
    private var pendingCover: Bitmap? = null
    private var pendingCoverTitle: String = ""
    /** 稳定期结束：强制刷新一次，采用 metadata 里的最终封面 */
    private val coverSettleRunnable = Runnable { refresh() }
    /** 当前歌词列表：(timeMs, lyricText) 按时间升序 */
    private var lyrics: List<Pair<Long, String>> = emptyList()
    /** 无歌词时展示在歌词框里的一句话原因（面向用户，不是日志原文） */
    private var lyricReason: String = ""
    /** lyricFromMetadata 本次读取的原因，供上层汇总成 lyricReason */
    private var metaLyricReason: String = ""
    /** 当前高亮行的 index */
    private var lyricHighlight: Int = -1
    /** 最近一次观察到的播放状态（用于识别"离开播放态"的瞬间） */
    private var lastSeenState: Int = PlaybackState.STATE_NONE
    /** 离开播放态时冻结的位置（<0 表示无冻结，正在播放） */
    private var frozenPosition: Long = -1L
    /** seek 后的本地进度锚点（<0 表示未启用）：拖动结果为准，等播放器上报追上 */
    private var seekAnchorPos: Long = -1L
    /** 锚点计时起点（elapsedRealtime） */
    private var seekAnchorAt: Long = 0L
    /** 锚点建立时的播放状态，用于播放/暂停切换时结算累计进度 */
    private var seekAnchorPlaying: Boolean = false
    /** 歌词定时刷新 runnable：持久循环，避免被高频 renderPlaying 反复重置 */
    private var lyricTickRunning = false
    private val lyricTick = object : Runnable {
        override fun run() {
            refreshLyric()
            if (lyricTickRunning) handler.postDelayed(this, 100L)
        }
    }

    /** 元数据/播放状态变化回调：切歌时刷新封面等信息 */
    private var lastRenderState: Int = PlaybackState.STATE_NONE
    /** 最近一次自动恢复播放时间：防抖，10s 内只自动恢复一次（避免状态抖动循环） */
    private var lastAutoResumeAt = 0L
    private val metadataCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) { refresh() }
        override fun onPlaybackStateChanged(s: PlaybackState?) {
            // 位置/进度每几百毫秒就变化一次：**不重建面板**，避免反复清高亮、推延 lyricTick。
            // 仅当播放/暂停状态真正切换时才重建（保证播放/暂停按钮图标同步）。
            val st = s?.state ?: PlaybackState.STATE_NONE
            // 注意：不在 PLAYING 回调里重置 userPaused——酷我延迟回调可能把刚点的暂停标志清掉。
            // userPaused 只由用户按钮操作改变（点暂停=true，点播放=false）。
            if (st != lastRenderState) {
                lastRenderState = st
                refresh()
            }
            if (st == PlaybackState.STATE_PLAYING) {
                // 任何入口让绑定音乐真正开始播放时，兜底清掉按键映射的“我的音乐”暂停态/恢复音频源
                KeyMapMusicToggle.onMyMusicPlaybackStarted(context.applicationContext)
            }
            // 酷我车机版等退后台会自动暂停播放：非用户主动暂停且绑定 App 不在前台 → 延迟自动恢复
            if (st == PlaybackState.STATE_PAUSED) maybeAutoResume()
        }
    }

    /** 弹出选择对话框前隐藏悬浮地图，关闭后恢复（由外部注入） */
    var onHideFloat: (() -> Unit)? = null
    var onShowFloat: (() -> Unit)? = null

    // ===== 音乐浮窗：请求绑定的音乐 App 在音乐窗口区域内悬浮显示 =====
    // 与悬浮地图共用同一套 touka 悬浮插件广播协议：酷我车机版内置该插件
    // （tech/touka/floatplugin/FloatApp 监听 com.autonavi.plus.showmap / closemap，
    //  extras x/y/w/h 为窗口边界 x1,y1,x2,y2）。必须 setPackage 指定绑定音乐包名——
    //  同装高德时两者监听同一对 action，不指定包名会互相抢浮窗。
    // 是否启用由设置「音乐悬浮显示」决定；App 内置插件时才会真正悬浮，否则广播被忽略。
    /** 音乐窗口几何（边界格式 x1,y1,x2,y2），由宿主提供；返回 null 表示窗口不可用 */
    var musicPanelBoundsProvider: (() -> IntArray?)? = null
    /** 当前是否已请求音乐 App 悬浮显示 */
    private var musicFloatRequested = false
    /** 几何变化时防抖重发（拖动地图会逐帧改变音乐栏宽度，避免每帧广播） */
    private val musicFloatResend = Runnable { sendMusicFloatBroadcast(true) }
    /** 上次悬浮几何广播发送时刻（elapsedRealtime），用于拖动跟随的节流 */
    private var lastFloatSendAt = 0L

    /** 拖动地图分割条期间音乐浮窗几何跟随：节流重发（至少间隔 150ms 实发一次，
     *  与防抖不同——连续拖动中不会被无限推迟）。仅在浮窗已请求显示时有效。 */
    fun requestFloatRefresh() {
        if (!musicFloatRequested) return
        val since = android.os.SystemClock.elapsedRealtime() - lastFloatSendAt
        if (since >= 150L) {
            sendMusicFloatBroadcast(true)
        } else {
            handler.removeCallbacks(musicFloatResend)
            handler.postDelayed(musicFloatResend, 150L - since)
        }
    }

    /** 绑定的音乐 App 当前是否正在音乐面板区域内悬浮显示 */
    fun isMusicFloatShowing(): Boolean = musicFloatRequested

    /** 请求/取消绑定的音乐 App 在音乐窗口内悬浮显示。
     *  visible=true 且已开启设置、有绑定 App → 发悬浮广播（已显示时按最新几何防抖重发）；
     *  否则发关闭广播（幂等，未显示时也安全）。 */
    fun setMusicFloatVisible(visible: Boolean) {
        val want = visible && prefs.getString(KEY_APP, null) != null && floatEnabled(context)
        if (want && musicFloatRequested) {
            handler.removeCallbacks(musicFloatResend)
            handler.postDelayed(musicFloatResend, 150L)
            return
        }
        if (want == musicFloatRequested) return
        musicFloatRequested = want
        handler.removeCallbacks(musicFloatResend)
        if (want) hideLyricFloat()  // 音乐 App 悬浮显示期间不显示 NUI 悬浮歌词
        sendMusicFloatBroadcast(want)
    }

    private fun sendMusicFloatBroadcast(show: Boolean) {
        val pkg = prefs.getString(KEY_APP, null) ?: return
        val intent = Intent(if (show) ACTION_SHOW_MAP else ACTION_CLOSE_MAP)
        if (show) {
            val b = musicPanelBoundsProvider?.invoke() ?: return
            // 边界比音乐栏外扩 4px：音乐 App 浮窗可能有内边距，边缘会露出 NUI 卡片背景
            val inset = 4
            intent.putExtra("x", b[0] - inset)
            intent.putExtra("y", b[1] - inset)
            intent.putExtra("w", b[2] + inset)
            intent.putExtra("h", b[3] + inset)
        }
        intent.setPackage(pkg)
        runCatching { context.sendBroadcast(intent) }
        if (show) lastFloatSendAt = android.os.SystemClock.elapsedRealtime()
    }

    fun start() {
        AudioSourceTracker.onChange = { source ->
            KeyMapMusicToggle.onAudioSourceChanged(context, source)
            if (AudioSourceTracker.isExternal(source)) pauseForExternalAudioSource()
            refresh()
        }
        KeyMapMusicToggle.onPausedChanged = audioPauseListener
        AudioSourceTracker.start(context)
        renderEmpty()
        val f = IntentFilter(MusicListenerService.ACTION_NOTIFY)
        lbm.registerReceiver(notifyReceiver, f)
        lbm.registerReceiver(externalNotifyReceiver, IntentFilter(MusicListenerService.ACTION_EXTERNAL_NOTIFY))
        // 监听媒体会话变化（从无到有/切换 App），及时触发 refresh 渲染播放面板
        try {
            val sessionListener = android.media.session.MediaSessionManager.OnActiveSessionsChangedListener { refresh() }
            sessionManager.addOnActiveSessionsChangedListener(sessionListener, notificationListener)
        } catch (e: Exception) {
            android.util.Log.w("NUI.MusicHost", "注册会话变化监听器失败: ${e.message}")
        }
        refresh()
    }

    /**
     * 刷新选择要展示的媒体会话。
     *
     * 硬绑定策略：一旦用户在"选择音乐 App"里绑定了某个 App（[KEY_APP]），桌面音乐卡就**只认它**——
     * 无论它正在播放还是暂停都展示它的会话；它没有活跃会话（未运行）时显示启动卡，
     * **不会**因为其它音乐 App（如酷我）正在播放就抢占面板。要控制别的 App 需长按重新绑定。
     *
     * 仅当用户**从未绑定**时，才回退为"跟随当前播放源"：优先正在播放的会话，其次最后一个会话。
     */
    fun refresh() {
        if (uiSuspended) return
        // 车机当前主音频源不是“我的音乐”：音乐区域只显示音频源信息，不显示音乐/歌词/封面
        val external = AudioSourceTracker.current?.takeIf { AudioSourceTracker.isExternal(it) }
        if (external != null) {
            renderAudioSource(external)
            return
        }
        displayedExternalSource = null
        displayedExternalLabel = null
        displayedExternalMetaKey = null
        displayedBoundQqStart = false
        try {
            val controllers = sessionManager.getActiveSessions(notificationListener)
            hasPermission = true
            val preferred = prefs.getString(KEY_APP, null)
            if (preferred != null) {
                // 已绑定：只展示绑定 App 的会话（播放/暂停都算）；它没运行就显示启动卡，不跟随其它 App
                val bound = controllers.firstOrNull { it.packageName == preferred }
                Log.d(TAG, "refresh[硬绑定] preferred=$preferred, 会话=${controllers.map { it.packageName }}, 选中=${bound?.packageName ?: "无会话→启动卡"}")
                if (bound != null) renderPlaying(bound) else renderEmpty()
                return
            }
            // 未绑定：跟当前展示的音乐 App 走。只有它彻底没有会话了，才回退到"正在播放的/最后一个"。
            // 不能优先挑 playing：用户点一下暂停，本 App 立刻不算 playing，界面就会跳到另一个在播的
            // App，看着像"点暂停顺便切歌"（实测 QQ 音乐、酷我同时注册会话时必现）。
            if (controllers.isEmpty()) { renderEmpty(); return }
            val keep = currentController?.packageName
                ?.let { pkg -> controllers.firstOrNull { it.packageName == pkg } }
            val playing = controllers.filter { isPlaying(it.playbackState) }
            val chosen = keep ?: playing.firstOrNull() ?: controllers.last()
            Log.d(TAG, "refresh[未绑定] 会话=${controllers.map { it.packageName }}, 选中=${chosen.packageName}")
            renderPlaying(chosen)
        } catch (e: SecurityException) {
            hasPermission = false
            renderEmpty()
        }
    }

    /** 用户点击"去授权"时调用：跳到通知监听权限设置页 */
    /** 方向盘按键/负一屏用：下一首/上一首。
     *  当前在非“我的音乐”音频源时，先切到我的音乐并解除外部音源暂停/静音，再拉起或控制
     *  绑定音乐播放；已在我的音乐时保持原有会话切歌逻辑。 */
    fun next() = skipBoundTrack("按键下一首") { it.transportControls.skipToNext() }

    private fun skipBoundTrack(reason: String, skip: (MediaController) -> Unit) {
        val appCtx = context.applicationContext
        val needPlayAfterSwitch = AudioSourceTracker.isExternal(AudioSourceTracker.current) ||
            KeyMapMusicToggle.isPaused()
        KeyMapMusicToggle.prepareMyMusicForKeyMap(appCtx, reason)
        val c = currentController ?: findBoundController()
        if (c == null) {
            if (hasPermission) {
                prepareAudioSourceForFirstPlay()
                launchPreferredApp()
                // 冷启动 App 会话就绪有延迟，回桌面后再补一次播放兜底
                scheduleAuto(2500L) { refresh(); autoPlay() }
                scheduleAuto(5000L) { refresh(); autoPlay() }
            } else {
                requestPermission()
            }
            return
        }
        userPaused = false
        cancelAllAuto()
        safe { skip(c) }
        if (needPlayAfterSwitch && !isPlaying(c.playbackState)) {
            prepareAudioSourceForFirstPlay()
            runCatching { c.transportControls.play() }
        }
    }

    /** 查找绑定 App 的活跃会话（外部音源显示期间 currentController 会被置空，但绑定音乐会话可能仍在） */
    private fun findBoundController(): MediaController? {
        val preferred = prefs.getString(KEY_APP, null) ?: return null
        return runCatching {
            sessionManager.getActiveSessions(notificationListener)
                .firstOrNull { it.packageName == preferred }
        }.getOrNull()
    }
    /** 打开绑定的音乐 App 并停留在 App 内（桌面/负一屏音乐卡点击封面/卡片非按钮区：
     *  用户要进 App 选歌/操作，不应被强制拉回桌面）。 */
    fun openApp() = launchPreferredApp(autoReturn = false)

    /**
     * 桌面启动后自动启动绑定音乐（可配置延迟），按配置的返回时刻回桌面并开始播放。
     * 仅在用户开启"自动启动音乐"且已绑定音乐 App 时生效，全程只触发一次（静态去重）。
     * 未绑定音乐 App 时静默跳过，不弹选择框。
     */
    fun autoLaunchIfEnabled() {
        if (autoLaunched) return
        if (!UiTheme.musicAutoLaunchEnabled(context)) return
        val pkg = prefs.getString(KEY_APP, null) ?: return
        autoLaunchWanted = true
        // 直接在首次调度前读一次 USB 连接状态：NUI 启动前手机已连接时，
        // 桌面占位/主线程状态可能还没同步，不能等 CarPlay 检测回调再拦，否则定时任务已经排上。
        val linked = carPlaySuppressed ||
            runCatching { CarPlaySession.isLinked(context) }.getOrDefault(false)
        if (linked) {
            Log.i(TAG, "CarPlay 已连接，屏蔽自动启动音乐（$pkg）")
            return
        }
        scheduleAutoLaunch(pkg)
    }

    /** 按配置延迟自动启动绑定音乐；调用前需确认未处于 CarPlay 屏蔽状态 */
    private fun scheduleAutoLaunch(pkg: String) {
        if (autoLaunched || carPlaySuppressed) return
        autoLaunched = true
        val delaySec = UiTheme.musicAutoLaunchDelaySec(context)
        val returnSec = UiTheme.musicAutoReturnDelaySec(context)
        val delayMs = delaySec * 1000L
        val returnDelayMs = ((returnSec - delaySec).coerceAtLeast(1)) * 1000L
        Log.i(TAG, "自动启动音乐 $pkg，延迟 $delaySec 秒，返回时刻 $returnSec 秒")
        val task = Runnable {
            if (carPlaySuppressed) {
                autoLaunchTask = null
                autoLaunchPaused = false
                Log.i(TAG, "CarPlay 已连接，跳过到点的自动启动音乐 $pkg")
                autoLaunched = false
                return@Runnable
            }
            if (shouldPauseAutoLaunch()) {
                Log.i(TAG, "到点但暂停条件生效：暂停音乐自动启动倒计时，等待条件解除（$pkg）")
                autoLaunchPaused = true
                autoLaunchPausedRemainingMs = 0L
                return@Runnable
            }
            autoLaunchTask = null
            autoLaunchPaused = false
            autoLaunchPausedRemainingMs = -1L
            prepareAudioSourceForFirstPlay()
            autoLaunchReturnToken = launchPreferredApp(autoReturn = true, returnDelayMs = returnDelayMs)
            // 启动后等 App 冷启动 + MediaSession 就绪，再补一次 play 开始播放；
            // 车机音乐 App 冷启动慢，双保险：8 秒、12 秒各试一次（已播放则跳过）。
            scheduleAuto(AUTO_PLAY_DELAY_MS) { autoPlay() }
            scheduleAuto(AUTO_PLAY_DELAY_MS + 4000L) { autoPlay() }
        }
        autoLaunchTask = task
        autoLaunchDeadlineMs = android.os.SystemClock.elapsedRealtime() + delayMs
        if (shouldPauseAutoLaunch()) {
            autoLaunchPaused = true
            autoLaunchPausedRemainingMs = delayMs
            Log.i(TAG, "暂停条件下音乐自动启动倒计时先暂停，剩余 ${delayMs}ms")
        } else {
            autoLaunchPaused = false
            handler.postDelayed(task, delayMs)
        }
    }

    /** 自动启动后开始播放：绑定 App 会话就绪且未在播放时补一次 play（幂等，重复调用无害）。 */
    private fun autoPlay() {
        if (carPlaySuppressed || shouldPauseAutoLaunch()) return
        val c = currentController ?: return
        val bound = prefs.getString(KEY_APP, null) ?: return
        if (c.packageName != bound) return
        if (isPlaying(c.playbackState)) return
        prepareAudioSourceForFirstPlay()
        userPaused = false
        runCatching { c.transportControls.play() }
        Log.i(TAG, "自动启动后开始播放 ${c.packageName}")
    }

    fun prev() = skipBoundTrack("按键上一首") { it.transportControls.skipToPrevious() }

    fun requestPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val i = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(i) }
        }
    }

    private fun isPlaying(state: PlaybackState?): Boolean =
        state != null && state.state == PlaybackState.STATE_PLAYING

    /** 所有注册过回调的 controller：onDestroy 时逐一注销，杜绝 Activity 重建后旧实例回调泄漏 */
    private val registeredControllers = mutableSetOf<MediaController>()

    /** 音乐区极端最小高度：就是上一首/播放/下一首三颗按钮本身的高度（48dp） */
    fun minHeightPx(): Int = dp(48)

    /** 当前音乐区是否正在显示非“我的音乐”的外部音频源卡片 */
    fun isExternalAudioSource(): Boolean = displayedExternalSource != null

    /** MainActivity 的自适应布局算好可用高度后调用：按高度调整歌曲信息显示级别 */
    fun applyAvailableHeight(heightPx: Int) {
        adaptiveHeightPx = heightPx.coerceAtLeast(0)
        applyCompactAdaptive()
    }

    /** 切换封面是否由右侧面板全区域背景承载（导航/巡航挤压音乐区时启用） */
    fun setExternalCoverMode(enabled: Boolean) {
        if (externalCoverMode == enabled) return
        externalCoverMode = enabled
        applyContainerCover()
    }

    /** 容器背景封面：普通模式铺满音乐卡；全区域封面模式让位给 rightPanelCover，避免重复拉伸 */
    private fun applyContainerCover() {
        val art = lastCover
        if (!externalCoverMode && art != null) {
            container.background = android.graphics.drawable.BitmapDrawable(context.resources, art).apply {
                gravity = android.view.Gravity.FILL
            }
        } else {
            container.background = null
        }
    }

    /** 根据当前音乐区高度决定经典布局显示级别：
     *  0=歌名+歌手+按钮；1=歌名+按钮；2=只有按钮（高度不够时逐级让位给时间/导航） */
    private fun applyCompactAdaptive() {
        val col = compactCol ?: return
        val row = compactRow ?: return
        val h = if (adaptiveHeightPx > 0) adaptiveHeightPx else container.height
        if (h <= 0) return
        val titleH = compactTitle?.takeIf { it.height > 0 }?.height ?: dp(26)
        val artistH = compactArtist?.takeIf { it.height > 0 }?.height ?: dp(21)
        val rowH = row.takeIf { it.height > 0 }?.height ?: dp(48)
        val fullNeed = dp(36) + titleH + artistH + dp(2) + dp(6) + rowH
        val titleNeed = dp(16) + titleH + dp(6) + rowH
        val level = when {
            h >= fullNeed -> 0
            h >= titleNeed -> 1
            else -> 2
        }
        if (level == compactLevel) return
        compactLevel = level
        compactSource?.visibility = if (level <= 1) View.VISIBLE else View.GONE
        compactTitle?.visibility = if (level <= 1) View.VISIBLE else View.GONE
        compactArtist?.visibility = if (level == 0) View.VISIBLE else View.GONE
        val padV = when (level) { 0 -> dp(18); 1 -> dp(8); else -> 0 }
        col.setPadding(dp(12), padV, dp(12), padV)
        compactRowLp?.topMargin = if (level <= 1) dp(6) else 0
        row.requestLayout()
        // level=2 时让 col 填满面板，把仅剩的按钮行垂直居中
        col.layoutParams = if (level == 2) {
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        } else {
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        }
        col.gravity = Gravity.CENTER
    }

    /**
     * 当前车机主音频源不是“我的音乐”时，音乐区展示与“我的音乐”同款的文字+三按钮布局：
     * 顶部显示音频源名称，中间显示通知里的歌名/节目名和歌手/主播（没有封面），底部上一首/播放暂停/下一首。
     */
    private fun renderAudioSource(
        source: Int,
        force: Boolean = false,
        labelOverride: String? = null,
        boundQqStart: Boolean = false,
    ) {
        if (uiSuspended) return
        val meta = if (boundQqStart) null else ExternalMediaStore.snapshotFor(source, AudioSourceTracker.onlineMode)
        val label = labelOverride
            ?: ExternalMediaStore.packageLabel(meta?.pkg)
            ?: AudioSourceTracker.label(source)
        val metaTitle = meta?.title.orEmpty()
        val metaArtist = meta?.artist.orEmpty()
        val titleText = when {
            boundQqStart -> "点击播放"
            metaTitle.isNotBlank() -> metaTitle
            else -> "正在播放"
        }
        val artistText = if (boundQqStart) "" else metaArtist
        val metaKey = "${meta?.pkg.orEmpty()}|$titleText|$artistText"
        if (!force && displayedExternalSource == source && displayedExternalLabel == label &&
            displayedExternalMetaKey == metaKey && displayedBoundQqStart == boundQqStart &&
            container.childCount > 0
        ) return
        displayedExternalSource = source
        displayedExternalLabel = label
        displayedExternalMetaKey = metaKey
        displayedBoundQqStart = boundQqStart
        currentController?.unregisterCallback(metadataCallback)
        registeredControllers.remove(currentController)
        currentController = null
        lastTitle = ""; lastArtist = ""; lastCover = null; lastCoverTitle = ""; lastNotifyCoverTitle = ""; lastLyricRaw = null
        lastCheckedArt = null; lastCheckedArtTitle = ""; lastCheckedArtReject = null
        lastCoverFromNotify = false
        handler.removeCallbacks(coverSettleRunnable)
        coverSettleTitle = ""; coverSettleAt = 0L; pendingCover = null; pendingCoverTitle = ""
        lyrics = emptyList()
        lyricHighlight = -1
        lastSeenState = PlaybackState.STATE_NONE
        frozenPosition = -1L
        seekAnchorPos = -1L
        lyricTickRunning = false
        handler.removeCallbacks(lyricTick)
        hideLyricFloat()
        onCoverChanged?.invoke(null)
        applyContainerCover()
        compactCol = null; compactSource = null; compactTitle = null; compactArtist = null
        compactRow = null; compactRowLp = null; compactLevel = -1
        container.removeAllViews()

        val dark = UiTheme.isDark(context)
        val fg = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(18), dp(12), dp(18))
        }
        compactCol = col
        // 音频源用图标表示，放在控制按钮旁边（不再单独占一行文字）
        // 绑定自带 QQ 的启动卡始终显示音符图标，不受在线音乐旧 mode（例如上次是听伴）影响
        val iconRes = if (boundQqStart) R.drawable.ic_audio_source_music else sourceIconRes(source, meta?.pkg)
        val sourceIcon = ImageView(context).apply {
            setImageResource(iconRes)
            contentDescription = label
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            if (iconRes != R.drawable.ic_carplay_original) setColorFilter(fg)
        }
        compactSource = sourceIcon
        // 歌名/节目名
        val titleView = TextView(context).apply {
            text = titleText
            setTextColor(fg)
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        compactTitle = titleView
        col.addView(titleView)
        // 歌手/主播/频段
        val artistView = TextView(context).apply {
            text = artistText
            setTextColor(fg)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        compactArtist = artistView
        col.addView(artistView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(2) })

        // 控制行：上一首 / 播放暂停 / 下一首（与我的音乐经典布局一致）
        val paused = if (boundQqStart) true else {
            CarAudioSourceController.isPowerKeyAudioMuted(context)
                ?: KeyMapMusicToggle.isPaused()
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        row.addView(sourceIcon, LinearLayout.LayoutParams(dp(26), dp(26)).apply {
            marginEnd = dp(6)
        })
        row.addView(ctrlBtn(android.R.drawable.ic_media_previous) {
            if (boundQqStart) sendBoundBuiltInQqCommand("PRE") else externalSkip(false)
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(4); marginEnd = dp(4) })
        val pauseBtn = playBtn(
            if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
        ) {
            if (boundQqStart) {
                if (hasPermission) {
                    prepareAudioSourceForFirstPlay()
                    launchPreferredApp()
                } else {
                    requestPermission()
                }
            } else {
                KeyMapMusicToggle.toggle(context, this@MusicHost, null)
            }
        }.apply { contentDescription = if (paused) "播放" else "暂停" }
        row.addView(pauseBtn, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
            marginStart = dp(4); marginEnd = dp(4)
        })
        row.addView(ctrlBtn(android.R.drawable.ic_media_next) {
            if (boundQqStart) sendBoundBuiltInQqCommand("NEXT") else externalSkip(true)
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(4); marginEnd = dp(4) })
        compactRow = row
        val rowLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(6) }
        compactRowLp = rowLp
        col.addView(row, rowLp)

        container.addView(col)
        container.setTag(R.id.tag_lyric_view, null)
        container.setTag(R.id.tag_lyric_lines, null)
        // 负一屏音乐区也同步当前节目信息与播放状态（没有封面）
        val minusTitle = if (titleText.isBlank() || titleText == "正在播放") label else titleText
        val minusArtist = when {
            artistText.isNotBlank() -> "$artistText · $label"
            else -> label
        }
        onMinusMusic?.invoke(minusTitle, minusArtist, null, !paused)
        emitMinusLyric("", "")
        container.post { applyCompactAdaptive() }
        applyCompactAdaptive()
    }

    /** 外部音源图标：QQ/在线音乐=音符，听伴=主播麦克风，FM/AM=收音机，蓝牙=蓝牙，CarPlay=原图标 */
    private fun sourceIconRes(source: Int, pkg: String?): Int = when {
        pkg == ExternalMediaStore.BT_AUDIO_PACKAGE || source == AudioSourceTracker.LAS_BT_AUDIO ->
            R.drawable.ic_audio_source_bluetooth
        pkg == ExternalMediaStore.RADIO_PACKAGE ||
            source == AudioSourceTracker.LAS_RADIO_FM || source == AudioSourceTracker.LAS_RADIO_AM ->
            R.drawable.ic_audio_source_radio
        pkg == ExternalMediaStore.TINGBAN_PACKAGE -> R.drawable.ic_audio_source_podcast
        pkg == ExternalMediaStore.QQ_MUSIC_PACKAGE -> R.drawable.ic_audio_source_music
        // 没有通知快照时按当前在线音乐 App（LAST_MEDIA_MODE）兜底，听伴仍显示主播麦克风图标
        source == AudioSourceTracker.LAS_ONLINEMUSIC &&
            AudioSourceTracker.onlineMode == AudioSourceTracker.ONLINE_MODE_TINGBAN ->
            R.drawable.ic_audio_source_podcast
        source == AudioSourceTracker.LAS_CARLIFE_MEDIA -> R.drawable.ic_carplay_original
        else -> R.drawable.ic_audio_source_music
    }

    /** 外部音源卡片上一首/下一首：控制当前音源，不切到“我的音乐” */
    private fun externalSkip(forward: Boolean) {
        val source = AudioSourceTracker.current ?: return
        if (!AudioSourceTracker.isExternal(source)) return
        val appCtx = context.applicationContext
        KeyMapMusicToggle.prepareExternalSkip(appCtx)
        val meta = ExternalMediaStore.snapshotFor(source, AudioSourceTracker.onlineMode)
        CarAudioSourceController.sendExternalSkip(
            appCtx, source, AudioSourceTracker.onlineMode, meta?.pkg, forward
        )
        // 原厂 App 的通知/界面更新有延迟，稍后强制刷新一次按钮与文字
        handler.postDelayed({
            if (AudioSourceTracker.current == source) renderAudioSource(source, force = true)
        }, 700L)
    }

    /** 绑定自带 QQ 音乐时发送上下首等播放控制指令 */
    private fun sendBoundBuiltInQqCommand(command: String) {
        val appCtx = context.applicationContext
        KeyMapMusicToggle.onAudioSourceChanged(appCtx, AudioSourceTracker.current)
        if (CarAudioSourceController.isPowerKeyAudioMuted(appCtx) == true) {
            CarAudioSourceController.setPowerKeyAudioMuted(appCtx, false)
        }
        CarAudioSourceController.sendBuiltInQqCommand(appCtx, command)
    }

    /** 渲染播放中：封面 + 标题 + 艺术家 + 控制按钮 + 歌词（竖排） */
    private fun renderPlaying(controller: MediaController) {
        if (uiSuspended) return
        AudioSourceTracker.current?.takeIf { AudioSourceTracker.isExternal(it) }?.let {
            renderAudioSource(it)
            return
        }
        displayedExternalSource = null
        displayedExternalLabel = null
        displayedExternalMetaKey = null
        displayedBoundQqStart = false
        // 注销旧控制器回调，注册新控制器回调（切歌时自动刷新封面）
        currentController?.unregisterCallback(metadataCallback)
        registeredControllers.remove(currentController)
        controller.registerCallback(metadataCallback)
        registeredControllers.add(controller)
        val switchingSession = currentController !== controller
        currentController = controller
        lastRenderState = controller.playbackState?.state ?: PlaybackState.STATE_NONE
        // 只在换会话时作废上一首的冻结位置；同一会话的重绘不能重置，
        // 否则暂停期间每次都把"冻结位置"刷成播放器新上报的递增位置，歌词又走了
        if (switchingSession) {
            lastSeenState = PlaybackState.STATE_NONE
            frozenPosition = -1L
            seekAnchorPos = -1L
        }

        // 布局重建淡入淡出：大布局/紧凑布局切换（封面有无变化）不生硬跳动
        android.transition.TransitionManager.beginDelayedTransition(
            container, android.transition.AutoTransition().setDuration(220)
        )
        container.removeAllViews()
        compactCol = null
        compactSource = null
        compactTitle = null
        compactArtist = null
        compactRow = null
        compactRowLp = null
        compactLevel = -1
        val md = controller.metadata
        val newTitle = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val newArtist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
        // 切歌：title 变了就更新缓存，且主动丢掉旧歌词（避免酷我AIDL滞后时张冠李戴）
        val prevTitleSnapshot = lastTitle
        val prevLyricHash = lrcHash(lastLyricRaw)
        val songSwitched = newTitle != null && newTitle.isNotBlank() && newTitle != lastTitle
        val now = android.os.SystemClock.elapsedRealtime()
        if (songSwitched) {
            // 酷我切歌瞬间 metadata 里的封面可能还是过渡图/上一首图；先记住同标题的通知封面兜底，
            // 然后进入稳定期，期间只收集候选封面，不立即显示。
            val notifyCoverForNew = lastCover?.takeIf {
                lastCoverFromNotify && lastNotifyCoverTitle.isNotBlank() && lastNotifyCoverTitle == newTitle
            }
            startCoverSettle(newTitle.orEmpty(), now)
            if (notifyCoverForNew != null) stagePendingCover(newTitle, notifyCoverForNew)
        }
        val settlingNow = isCoverSettling(newTitle ?: lastTitle)
        // 部分车机 App（尤其酷我）会把 ALBUM_ART 给成纯黑/透明占位图，或只放在 ART 字段；
        // 统一过滤无效封面，避免整块面板变成黑块。
        val rawArt = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        val artTitleKey = newTitle.orEmpty()
        var newArt: Bitmap? = null
        if (rawArt != null) {
            val valid = if (rawArt === lastCheckedArt && artTitleKey == lastCheckedArtTitle) {
                lastCheckedArtReject == null
            } else {
                val r = coverRejectReason(rawArt)
                lastCheckedArt = rawArt
                lastCheckedArtTitle = artTitleKey
                lastCheckedArtReject = r
                r == null
            }
            if (valid) {
                if (settlingNow) {
                    // 稳定期内只缓存最新候选，不提前决定最终封面
                    stagePendingCover(artTitleKey, rawArt)
                } else if (lastCover == null || lastCoverTitle != artTitleKey || !sameCover(lastCover, rawArt)) {
                    // 稳定期后：新歌封面或与当前不同的封面（例如慢网络下终于下载出真实封面）允许替换
                    newArt = rawArt
                }
            } else {
                logRejectedCover("metadata", controller.packageName, newTitle, rawArt)
            }
        }
        if (!settlingNow && lastCover != null && lastCoverTitle != artTitleKey) {
            if (newArt == null) {
                val pc = pendingCover
                if (pc != null && pendingCoverTitle == artTitleKey && coverRejectReason(pc) == null) {
                    newArt = pc
                }
            }
            if (newArt == null) {
                // 新歌确实没有可用封面：清掉上一首暂留的封面，避免张冠李戴
                lastCover = null
                lastCoverTitle = ""
                lastCoverFromNotify = false
                lastNotifyCoverTitle = ""
            }
        }
        val newLyricRaw = lyricFromMetadata(md, controller.packageName ?: "")
        val newLyricHash = lrcHash(newLyricRaw)
        if (songSwitched) {
            lastTitle = newTitle
            newArtist?.let { lastArtist = it }
            // 稳定期内先保留上一首封面避免面板闪黑；截止时若仍没有新封面会清掉旧封面
            lastCoverFromNotify = false
            lastNotifyCoverTitle = ""
            // 防张冠李戴：酷我改包在自然过渡时会先把上一首的整份 LRC 塞进新歌 metadata
            // （xx.log 21:56:54：Good Time -> Free Loop，recvHash 仍是 Good Time 的 0ab5252d）。
            // 与上一首完全相同的歌词必然不是新歌的，直接丢掉，宁可先显示"加载中"也不显示错词。
            val staleLyric = newLyricHash.isNotEmpty() && newLyricHash == prevLyricHash
            if (staleLyric) {
                lastLyricRaw = null
                lyricReason = "歌词加载中（播放器仍在发上一首）"
                Log.i(LSYNC, "STALE 丢弃与上一首相同的歌词 hash=$newLyricHash title=\"$newTitle\"")
            } else {
                lastLyricRaw = newLyricRaw   // null 也接受 —— 新歌词没拿到时先清空，杜绝跨歌复用
                lyricReason = ""             // 新歌重新判断原因，别沿用上一首的
            }
            // 同一 App 内切歌 controller 不变，上一首的位置基准必须作废，否则会拿旧进度推算新歌
            lastSeenState = PlaybackState.STATE_NONE
            frozenPosition = -1L
            seekAnchorPos = -1L
        } else {
            // 同首歌：只更新有值的字段（无效封面已在上面被过滤，不会覆盖已有好封面）
            if (newArtist != null) lastArtist = newArtist
            if (newArt != null) {
                lastCover = newArt
                lastCoverTitle = artTitleKey
                lastCoverFromNotify = false
                lastNotifyCoverTitle = ""
            }
            if (newLyricRaw != null) lastLyricRaw = newLyricRaw
        }
        val title = if (lastTitle.isNotBlank()) lastTitle else "未知歌曲"
        val artist = if (lastArtist.isNotBlank()) lastArtist else "未知艺术家"
        val art = lastCover
        // ===== 歌词同步诊断（tag=NUI.LyricSync）：只记录"播放器发了什么 / NUI 收到什么"，
        // 不改任何显示逻辑。判断依据：
        //   SWITCH 行 newHash == prevHash → 播放器在新歌 metadata 里仍塞着上一首的 LRC（酷我的问题）；
        //   SWITCH 行 newHash 不同、但后续 HL 仍从第一行开始 → 再看 META/HL 行是否 pos 与歌词时间轴错位（NUI/播放器上报进度的问题）。
        val useLyricHash = lrcHash(lastLyricRaw)
        val metaKey = "$title|$useLyricHash|$newLyricHash"
        if (songSwitched) {
            Log.i(LSYNC, "iid=$diagId SWITCH \"$prevTitleSnapshot\" -> \"$title\" | prevHash=${prevLyricHash.ifBlank{"无"}}"
                + " recvHash=${newLyricHash.ifBlank{"无"}} sameAsPrev=${newLyricHash.isNotEmpty() && newLyricHash == prevLyricHash}"
                + " | state=${controller.playbackState?.state} pos=${controller.playbackState?.position}"
                + " dur=${md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0}"
                + " lyricLen=${newLyricRaw?.length ?: 0}")
            lastLyricSyncKey = ""
        }
        if (metaKey != lastLyricSyncKey) {
            lastLyricSyncKey = metaKey
            Log.i(LSYNC, "iid=$diagId META pkg=${controller.packageName} title=\"$title\" artist=\"$artist\""
                + " state=${controller.playbackState?.state} pos=${controller.playbackState?.position}"
                + " 本次收到hash=${newLyricHash.ifBlank{"无"}} len=${newLyricRaw?.length ?: 0}"
                + " 实际使用hash=${useLyricHash.ifBlank{"无"}}"
                + " firstLine=\"${lrcFirstLine(lastLyricRaw)}\"")
        }
        // 同步负一屏音乐区（歌名/歌手/封面/播放状态）
        onMinusMusic?.invoke(title, artist, art, isPlaying(controller.playbackState))
        // 歌词内容变化（切歌/重新抓词）才重置高亮；同歌词的重复渲染保留当前高亮，避免闪烁回 ♪
        val prevLyrics = lyrics
        val recomputed = parseLrc(lastLyricRaw)
        if (recomputed.size != lyrics.size && recomputed.isNotEmpty()) {
            Log.d(TAG, "歌词解析 ${recomputed.size} 行，首行 ${recomputed.first().first}ms")
        }
        if (recomputed != prevLyrics) {
            Log.i(LSYNC, "PARSE hash=$useLyricHash lines=${recomputed.size}"
                + " first=${recomputed.firstOrNull()?.first ?: -1}ms"
                + " last=${recomputed.lastOrNull()?.first ?: -1}ms")
        }
        if (recomputed != lyrics) lyricHighlight = -1
        lyrics = recomputed
        // 歌词为空时先把 metadata 侧的原因记下来，再由 maybeFetchLyric 细化（网络抓词/酷我短路）
        if (recomputed.isNotEmpty()) lyricReason = ""
        else if (lyricReason.isBlank()) lyricReason = metaLyricReason.ifBlank { "暂无可用歌词" }
        // 歌词为空（MediaSession 元数据不带歌词）：按歌名+歌手走网络抓词（通用兜底，QQ/酷我等均适用）
        maybeFetchLyric()

        val p = UiTheme.palette(context)
        // 有封面时同步给右侧面板全区域背景（压缩模式用 centerCrop 铺满整个面板）并铺到音乐卡
        onCoverChanged?.invoke(art)
        applyContainerCover()
        // 外观设置（不再按封面有无自动切换，避免不稳定）：
        //   - 经典：固定小矩形卡片（歌名 + 歌手 + 播放/上一首/下一首按钮）
        //   - 黑胶唱片：固定唱碟大布局（黑胶 + 封面 + 唱臂），无封面时显示纯黑胶盘面
        if (musicStyle(context) == MusicStyle.CLASSIC) {
            renderCompactNoCover(title, artist, controller, playing = isPlaying(controller.playbackState), p)
            return
        }
        val dark = UiTheme.isDark(context)
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(14), dp(12), dp(14))
            // 全透明：去掉遮罩，封面/壁纸完全透出（文字靠阴影保证可读）
            setBackgroundColor(0x00000000.toInt())
        }
        // 浅外观黑色、深外观白色；统一加粗 + 加大
        val titleColor = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val subColor = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        // 标题
        col.addView(TextView(context).apply {
            text = title; setTextColor(titleColor); textSize = 20f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        })
        // 艺术家
        col.addView(TextView(context).apply {
            text = artist; setTextColor(subColor); textSize = 16f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(2) })
        // 唱碟（黑胶唱片+封面）+ 唱臂；播放时唱片旋转、唱臂落在唱片上；停止时唱片停、唱臂离开
        // 去掉播放按钮和内嵌歌词，整个唱碟区域可点击播放/暂停；view 里只显示歌曲名和歌手
        val playing = isPlaying(controller.playbackState)

        // 计算唱碟大小：尽量大，前提是唱臂能塞进去；container 已测量则直接算，否则给默认值避免布局抖动
        val discSize = if (container.width > 0 && container.height > 0) {
            val dw = container.width - dp(24)
            val dh = container.height - dp(56)  // 标题+歌手+上下 padding
            min(dw, dh).coerceAtLeast(dp(96))
        } else {
            dp(170)
        }
        val coverSize = (discSize * 0.62f).toInt()
        val armLen = (discSize * 0.52f).toInt()

        // 唱碟容器（唱碟+唱臂，可点击）
        val discWrap = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(discSize, discSize).apply {
                topMargin = dp(4); bottomMargin = dp(4)
            }
        }
        // 黑胶唱片
        val disc = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF141414.toInt())
                setStroke(dp(2), 0xFF3A3A3A.toInt())
            }
        }
        // 封面（圆形裁剪，比唱碟小一圈）
        val cover = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            if (art != null) setImageBitmap(toCircleBitmap(art))
        }
        disc.addView(cover, FrameLayout.LayoutParams(coverSize, coverSize, Gravity.CENTER))
        discWrap.addView(disc, FrameLayout.LayoutParams(discSize, discSize, Gravity.CENTER))

        // 唱臂：转轴底座 + 唱杆 + 唱头，绕转轴中心旋转
        val tonearm = FrameLayout(context).apply {
            // 转轴底座（大圆，银色渐变）
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    colors = intArrayOf(0xFFE8E8E8.toInt(), 0xFFB0B0B0.toInt(), 0xFF888888.toInt())
                    setStroke(dp(1), 0xFF666666.toInt())
                }
            }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.START))
            // 转轴中心小点
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF555555.toInt())
                }
            }, FrameLayout.LayoutParams(dp(6), dp(6), Gravity.TOP or Gravity.START).apply {
                leftMargin = dp(8); topMargin = dp(8)
            })
            // 唱杆（细矩形，从转轴中心向右延伸）
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    colors = intArrayOf(0xFFD8D8D8.toInt(), 0xFFA0A0A0.toInt())
                    setStroke(dp(1), 0xFF777777.toInt())
                }
            }, FrameLayout.LayoutParams(armLen, dp(5), Gravity.TOP or Gravity.START).apply {
                leftMargin = dp(11); topMargin = dp(9)
            })
            // 唱头（小圆，在唱杆末端）
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF333333.toInt())
                    setStroke(dp(1), 0xFF666666.toInt())
                }
            }, FrameLayout.LayoutParams(dp(11), dp(11), Gravity.TOP or Gravity.START).apply {
                leftMargin = dp(11) + armLen - dp(3); topMargin = dp(6)
            })
            // 旋转中心点：转轴中心
            pivotX = dp(11).toFloat(); pivotY = dp(11).toFloat()
            rotation = if (playing) 22f else -18f
        }
        discWrap.addView(tonearm, FrameLayout.LayoutParams(dp(22) + armLen + dp(8), dp(22), Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(2); topMargin = dp(2)
        })

        // 整个唱碟区域可点击播放/暂停
        discWrap.setOnClickListener {
            safe {
                if (isPlaying(controller.playbackState)) {
                    userPause()
                    controller.transportControls.pause()
                } else {
                    playOrPrime(controller)
                }
            }
        }
        // container 大小变化时同步调整唱碟大小（避免第一次测量不准）
        container.post {
            val dw = container.width - dp(24)
            val dh = container.height - dp(56)
            val newSize = min(dw, dh).coerceAtLeast(dp(96))
            if (newSize != discSize) {
                val newCover = (newSize * 0.62f).toInt()
                val newArm = (newSize * 0.52f).toInt()
                discWrap.layoutParams = (discWrap.layoutParams as LinearLayout.LayoutParams).apply {
                    width = newSize; height = newSize
                }
                disc.layoutParams = (disc.layoutParams as FrameLayout.LayoutParams).apply {
                    width = newSize; height = newSize
                }
                cover.layoutParams = (cover.layoutParams as FrameLayout.LayoutParams).apply {
                    width = newCover; height = newCover
                }
            }
        }
        // 播放时唱片旋转（20秒一圈），暂停时停止
        discRotationAnim?.cancel()
        if (playing) {
            discRotationAnim = ObjectAnimator.ofFloat(disc, "rotation", 0f, 360f).apply {
                duration = 20000
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                start()
            }
        }
        col.addView(discWrap)

        // 歌词行引用（悬浮歌词刷新时用，view 里不显示内嵌歌词）
        val lyricLines = arrayOfNulls<TextView>(2)
        val lyricView = TextView(context)  // 占位，保持 tag 兼容

        container.addView(col)
        // 单击封面/卡片非按钮区：进入绑定的音乐 App 并停留在 App 内（用户要操作，不自动回桌面）
        col.setOnClickListener { launchPreferredApp(autoReturn = false) }
        // 长按：弹"选择音乐 App"对话框，把 QQ 音乐换成酷我等；选完直接启动新 App
        col.setOnLongClickListener {
            pickPreferredApp(onPickedLaunch = true)
            true
        }

        container.setTag(R.id.tag_lyric_view, lyricView)
        container.setTag(R.id.tag_lyric_lines, lyricLines)
        // 持久歌词循环：只在页面/窗口可见时运行，退后台/应用列表页不空转
        if (desktopVisible && !lyricTickRunning) {
            lyricTickRunning = true
            handler.removeCallbacks(lyricTick)
            handler.post(lyricTick)
        }
        // 重建后立即同步一次当前歌词行（不等下一次 tick，避免先闪 ♪/暂无歌词）
        refreshLyric()
    }

    /** 无封面时的紧凑播放界面：只显示歌名 + 歌手 + 播放/上一首/下一首按钮（不显示唱碟/歌词） */
    private fun renderCompactNoCover(
        title: String, artist: String, controller: MediaController, playing: Boolean,
        p: UiTheme.Palette,
    ) {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(18), dp(12), dp(18))
        }
        compactCol = col
        compactLevel = -1
        val compactDark = UiTheme.isDark(context)
        val compactColor = if (compactDark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        // 歌名
        val titleView = TextView(context).apply {
            text = title; setTextColor(compactColor); textSize = 20f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
        }
        compactTitle = titleView
        col.addView(titleView)
        // 歌手
        val artistView = TextView(context).apply {
            text = artist; setTextColor(compactColor); textSize = 16f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
        }
        compactArtist = artistView
        col.addView(artistView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(2) })

        // 控制行：上一首 / 播放暂停 / 下一首
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        row.addView(ctrlBtn(android.R.drawable.ic_media_previous) {
            safe { controller.transportControls.skipToPrevious() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(4); marginEnd = dp(4) })
        row.addView(playBtn(
            if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
        ) {
            safe {
                if (isPlaying(controller.playbackState)) {
                    userPause()
                    controller.transportControls.pause()
                } else {
                    playOrPrime(controller)
                }
            }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4); marginEnd = dp(4) })
        row.addView(ctrlBtn(android.R.drawable.ic_media_next) {
            safe { controller.transportControls.skipToNext() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(4); marginEnd = dp(4) })
        compactRow = row
        val rowLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(6) }
        compactRowLp = rowLp
        col.addView(row, rowLp)

        container.addView(col)
        // 应用当前可用高度（可能在渲染前已被 MainActivity 压缩）
        container.post { applyCompactAdaptive() }
        applyCompactAdaptive()
        // 单击封面/卡片非按钮区：进入绑定的音乐 App 并停留（不自动回桌面）；长按：弹"选择音乐 App"对话框（与大布局一致）
        col.setOnClickListener { launchPreferredApp(autoReturn = false) }
        col.setOnLongClickListener {
            pickPreferredApp(onPickedLaunch = true)
            true
        }

        // 公共尾部：歌词悬浮 tag + 持久歌词循环（悬浮歌词独立于本 view 工作）
        val lyricLines = arrayOfNulls<TextView>(2)
        val lyricView = TextView(context)
        container.setTag(R.id.tag_lyric_view, lyricView)
        container.setTag(R.id.tag_lyric_lines, lyricLines)
        if (desktopVisible && !lyricTickRunning) {
            lyricTickRunning = true
            handler.removeCallbacks(lyricTick)
            handler.post(lyricTick)
        }
        refreshLyric()
    }

    private fun ctrlBtn(icon: Int, onClick: () -> Unit): View =
        ImageButton(context).apply {
            setImageResource(icon)
            // 参考主流车机/音乐 App 控件：半透明深色圆形底 + 细白描边 + 白色图标，
            // 在封面/壁纸/深浅主题任意背景下都清晰
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x66000000.toInt())
                setStroke(dp(1), 0x4DFFFFFF.toInt())
            }
            setColorFilter(0xFFFFFFFF.toInt())
            setOnClickListener { onClick() }
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

    /**
     * 播放/暂停只做播放暂停。
     * 只有 play() 没生效（绑定的音乐 App 进程不活跃、会话不响应）才拉起它一次，
     * 拉回桌面后再补一次 play。进程内对同一个 App 只自动拉起一次，避免点一次弹一次。
     */
    private fun playOrPrime(c: MediaController) {
        KeyMapMusicToggle.onMyMusicManualPlay(context.applicationContext)
        prepareAudioSourceForFirstPlay()
        userPaused = false
        c.transportControls.play()
        handler.postDelayed({
            if (userPaused || carPlaySuppressed || isPlaying(c.playbackState)) return@postDelayed
            val bound = prefs.getString(KEY_APP, null) ?: return@postDelayed
            if (bound != c.packageName || primeAttemptedPkg == bound) return@postDelayed
            primeAttemptedPkg = bound
            launchPreferredApp(autoReturn = true)
            scheduleAuto(8800L) {
                if (!userPaused && !carPlaySuppressed) c.transportControls.play()
            }
        }, 1200L)
    }

    /** 播放/暂停键：绿色实心圆（Apple Music 风格），比上下首更醒目 */
    private fun playBtn(icon: Int, onClick: () -> Unit): View =
        ctrlBtn(icon, onClick).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF34C759.toInt())
            }
        }

    /** 把 bitmap 裁剪成圆形 */
    private fun toCircleBitmap(bitmap: Bitmap): Bitmap {
        val size = min(bitmap.width, bitmap.height)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint().apply { isAntiAlias = true }
        val rect = Rect(0, 0, size, size)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(bitmap, rect, rect, paint)
        return output
    }

    private fun safe(block: () -> Unit) {
        runCatching { block() }
            .onFailure { NuiToast.show(context, "该 App 不支持此操作", Toast.LENGTH_SHORT) }
    }

    /** 酷我车机 6.0 等车机版音乐 App 退后台会自动暂停播放：
     *  检测到"非用户主动暂停 + 绑定 App 不在前台"时，延迟约 800ms 自动恢复播放。
     *  10s 内只自动恢复一次（防状态抖动循环）；用户主动暂停（NUI 按钮）不干预。
     *  32 位模拟器上酷我可能多次暂停，自动恢复后再重试 2 次。 */
    private var autoResumeRetry = 0

    // ---------- 自动播放回调统一管理 ----------
    // 所有"自动恢复/自动起播"的延迟回调都经 scheduleAuto 登记；
    // 用户手动暂停时 cancelAllAuto 全部取消，保证暂停后绝不自动播。
    private val autoPlayRunnables = mutableListOf<Runnable>()
    private fun scheduleAuto(delayMs: Long, r: Runnable) {
        autoPlayRunnables.add(r)
        handler.postDelayed(r, delayMs)
    }
    private fun cancelAllAuto() {
        for (r in autoPlayRunnables) handler.removeCallbacks(r)
        autoPlayRunnables.clear()
    }
    /** 用户手动暂停：记录时间戳并取消所有排队的自动播放 */
    private fun userPause() {
        userPaused = true
        lastUserPauseAt = System.currentTimeMillis()
        cancelAllAuto()
    }

    private fun maybeAutoResume() {
        if (userPaused || carPlaySuppressed) return
        val now = System.currentTimeMillis()
        // 用户刚点过暂停（2s 内），不自动恢复（避免和用户操作竞争）
        if (now - lastUserPauseAt < 2000L) return
        if (now - lastAutoResumeAt < 10_000L) return
        // 上一次恢复被 App 拒绝（仍是暂停）后冷却 60s：车机版音乐后台拒绝起播时，
        // 反复 play 只会让 App 连续跳过歌曲，不如安静等待用户手动操作。
        if (android.os.SystemClock.elapsedRealtime() - autoResumeFailedAt < 60_000L) return
        val preferred = prefs.getString(KEY_APP, null) ?: return
        val controller = currentController ?: return
        if (controller.packageName != preferred) return
        if (isAppForeground(preferred)) return
        lastAutoResumeAt = now
        autoResumeRetry = 0
        Log.i(TAG, "检测到$preferred 退后台被暂停，自动恢复播放")
        scheduleAuto(800L) { doAutoResumePlay(controller) }
    }

    /** 最近一次"恢复播放后仍是暂停"的失败时刻（elapsedRealtime） */
    private var autoResumeFailedAt = 0L

    private fun doAutoResumePlay(controller: MediaController) {
        if (userPaused || carPlaySuppressed) return
        // 双保险：用户 2s 内手动暂停过也直接放弃（cancelAllAuto 后这里基本不会走到）
        if (System.currentTimeMillis() - lastUserPauseAt < 2000L) return
        prepareAudioSourceForFirstPlay()
        runCatching { controller.transportControls.play() }
            .onFailure { Log.w(TAG, "自动恢复 play() 失败: ${it.message}") }
        // 只 play 一次，2s 后仅做判定，不再重试。
        // 酷我不允许后台起播时，play() 会走到它自己的 "play fail,next music" 分支，
        // 每发一次 play 就跳过一首歌 —— 原来 3 次重试等于连跳 3 首，这就是"自己跳到下一首"。
        scheduleAuto(2000L) {
            val st = controller.playbackState?.state
            if (!userPaused && !carPlaySuppressed && st == PlaybackState.STATE_PAUSED) {
                autoResumeFailedAt = android.os.SystemClock.elapsedRealtime()
                Log.i(TAG, "自动恢复未生效，冷却 60s 不再尝试（避免触发 App 连跳下一首）")
            }
        }
    }

    /** 判断 App 是否在前台（Android 9 车机 getRunningTasks 可用；高版本受限时保守返回 false 即"不在前台"） */
    private fun isAppForeground(pkg: String): Boolean = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        am.getRunningTasks(1).firstOrNull()?.topActivity?.packageName == pkg
    } catch (e: Exception) {
        false
    }

    /** 无会话/无权限：启动卡，点击拉起首选音乐 App */
    private fun renderEmpty() {
        if (uiSuspended) return
        AudioSourceTracker.current?.takeIf { AudioSourceTracker.isExternal(it) }?.let {
            renderAudioSource(it)
            return
        }
        if (MusicHost.isBuiltInQqBound(context)) {
            renderAudioSource(
                AudioSourceTracker.LAS_ONLINEMUSIC,
                labelOverride = "QQ音乐",
                boundQqStart = true,
            )
            return
        }
        displayedExternalSource = null
        displayedExternalLabel = null
        displayedExternalMetaKey = null
        displayedBoundQqStart = false
        // 注销元数据回调 + 停歌词刷新 + 清缓存（真正没会话时复位）
        currentController?.unregisterCallback(metadataCallback)
        registeredControllers.remove(currentController)
        currentController = null
        lastTitle = ""; lastArtist = ""; lastCover = null; lastCoverTitle = ""; lastNotifyCoverTitle = ""; lastLyricRaw = null
        lastCheckedArt = null; lastCheckedArtTitle = ""; lastCheckedArtReject = null
        lastCoverFromNotify = false
        handler.removeCallbacks(coverSettleRunnable)
        coverSettleTitle = ""; coverSettleAt = 0L; pendingCover = null; pendingCoverTitle = ""
        lyrics = emptyList()
        lyricHighlight = -1
        lastSeenState = PlaybackState.STATE_NONE
        frozenPosition = -1L
        seekAnchorPos = -1L
        lyricTickRunning = false
        handler.removeCallbacks(lyricTick)
        hideLyricFloat()

        // 清掉上一首铺在容器上的封面背景，避免启动卡还残留旧专辑图
        onCoverChanged?.invoke(null)
        applyContainerCover()
        compactCol = null; compactSource = null; compactTitle = null; compactArtist = null; compactRow = null; compactRowLp = null; compactLevel = -1
        container.removeAllViews()
        val p = UiTheme.palette(context)
        val v = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(20), dp(12), dp(20))
        }
        v.addView(ImageView(context).apply {
            setImageResource(android.R.drawable.ic_media_play)
            setColorFilter(p.textSecondary)
        }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { bottomMargin = dp(6) })
        // 提示文案去掉（"点击打开音乐"这类占位文字太丑），只保留整卡点击行为：
        // 已授权 → 检查音频源并启动绑定的音乐 App；未授权 → 弹权限申请
        v.setOnClickListener {
            if (hasPermission) {
                prepareAudioSourceForFirstPlay()
                launchPreferredApp()
            } else {
                requestPermission()
            }
        }
        v.setOnLongClickListener { pickPreferredApp(); true }
        container.addView(v)
        // 清空负一屏音乐区
        onMinusMusic?.invoke("", "", null, false)
        emitMinusLyric("", "")
    }

    /** 所有绑定音乐统一走网易云歌词：切歌后总是触发（播放器自带歌词仅作网易云结果到达前的临时显示），
     *  LyricFetcher 内部按 key 去重+缓存，不会重复请求。网易云无词时回调 null，保留自带歌词兜底。 */
    private fun maybeFetchLyric() {
        val t = lastTitle
        if (t.isBlank()) return
        val key = "$t||$lastArtist"
        if (key == lyricFetchKey) return
        lyricFetchKey = key
        // 酷我：歌词只认它自己经 MediaSession 透出的那份（改包注入 android.media.metadata.LYRIC），
        // 不再走网络抓词——网络匹配同名不同版本正是歌词经常错的主因。
        val pkg = currentController?.packageName ?: ""
        if (pkg.startsWith("cn.kuwo")) {
            Log.d(TAG, "maybeFetchLyric: 酷我走 media_session 歌词，跳过网络: $t - $lastArtist")
            Log.i(LSYNC, "FETCH kuwo 跳过网络 key=\"$key\" 已解析行数=${lyrics.size} reason=$metaLyricReason")
            // 酷我只认改包注入的歌词：拿不到就把原因留在歌词框里，不再联网抓（避免抓到别的版本）
            // 已经写明"歌词加载中/播放器仍在发上一首"时不要覆盖，那比通用原因更准确
            if (lyrics.isEmpty() && lyricReason.isBlank()) {
                lyricReason = metaLyricReason.ifBlank { "酷我没有提供歌词（可能装的不是改包）" }
                updateLyricFloat()
            }
            return
        }
        Log.d(TAG, "maybeFetchLyric: $t - $lastArtist")
        if (lyrics.isEmpty()) lyricReason = "正在从网络查找歌词…"
        // 传真实时长：网易云候选按时长排除同名不同版本，匹配不到时再用 QQ 兜底
        val dur = currentController?.metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        lyricFetcher.requestLyric(t, lastArtist, dur, allowQqFallback = true)
    }

    /** 启动首选音乐 App，延迟返回 NUI（与地图逻辑一致）。
     *  返回后 refresh() 由 MainActivity.onResume() 触发，自动更新播放状态。
     *
     *  浮窗顺序管理（防止酷我的 mini player 跟地图悬浮区视觉叠在一起）：
     *    启动音乐前先 onHideFloat（关掉外部高德浮窗）
     *    返回 NUI 后，延迟约 2500ms 让酷我 FloatApp 先创建（后创建的浮窗在 z-order 上层），
     *    然后 onShowFloat 恢复地图浮窗——高德浮窗最后创建，盖住酷我 FloatApp。 */
    /**
     * 启动已绑定的音乐 App。
     * @param autoReturn true＝启动后延迟返回桌面（用于启动卡"点击打开音乐"、自动启动桌面音乐）；
     *                   false＝只把 App 打开并**停留在 App 内**（用于播放中点击封面/卡片非按钮区：
     *                   用户是要进 App 选歌/操作，不应被强制拉回桌面）。
     *                   不自动返回时，地图/歌词浮窗的恢复交给 MainActivity.onResume() 的 resumeFloat()。
     * @param returnDelayMs 自动返回桌面的延迟（默认 3 秒；自动启动音乐按配置的启动/返回时刻计算）
     */
    private fun launchPreferredApp(autoReturn: Boolean = true, returnDelayMs: Long = 3000L): Int? {
        val pkg = prefs.getString(KEY_APP, null)
        if (pkg != null) {
            // 绑定车机自带 QQ 音乐：主动把音频源切到在线音乐 QQ，并通知 QQ 播放
            if (pkg == AudioSourceTracker.BUILTIN_QQ_MUSIC_PACKAGE) {
                CarAudioSourceController.ensureBuiltInQqMusicSource(
                    context.applicationContext, "启动车机自带 QQ 音乐"
                )
            }
            // 车机版音乐 App（如酷我车机版）可能没有 LAUNCHER activity，getLaunchIntentForPackage 返回 null，
            // 用 ACTION_MAIN + CATEGORY_LAUNCHER + setPackage 兜底显式启动
            val i = context.packageManager.getLaunchIntentForPackage(pkg)
                ?: Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setPackage(pkg)
                }
            if (i.resolveActivity(context.packageManager) != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                onHideFloat?.invoke()
                runCatching { context.startActivity(i) }
                // 用户主动进入 App：停留，不自动回桌面（浮窗随 onResume 恢复）
                if (!autoReturn) return null
                // 延迟返回 NUI；车机音乐 App 冷启动慢，统一交给 AutoReturn 按 NUI 生命周期重试，
                // 避免 App 初始化完成晚于固定两次 HOME 后又抢回前台。
                // 带 EXTRA_AUTO_BACK：只保持当前页，不触发 onNewIntent 的 page 切换/外部恢复逻辑
                val backDelayMs = returnDelayMs.coerceAtLeast(500L)
                return AutoReturn.schedule(
                    context = context,
                    delayMs = backDelayMs,
                    forceDesktop = false,
                    onDone = {
                        // 回 NUI 后再延迟恢复地图浮窗：让酷我 FloatApp 先创建，高德后创建在 z-order 上层
                        handler.postDelayed({ onShowFloat?.invoke() }, 2500L)
                    },
                )
            }
            NuiToast.show(context, "无法启动已绑定的音乐 App（$pkg）", Toast.LENGTH_SHORT)
        }
        pickPreferredApp()
        return null
    }

    /** 清理回调，Activity 销毁时调用 */
    fun onDestroy() {
        AudioSourceTracker.onChange = null
        if (KeyMapMusicToggle.onPausedChanged === audioPauseListener) {
            KeyMapMusicToggle.onPausedChanged = null
        }
        AudioSourceTracker.stop()
        lyricTickRunning = false
        cancelAllAuto()
        handler.removeCallbacks(lyricTick)
        handler.removeCallbacks(coverSettleRunnable)
        lyricFetcher.stop()
        // 注销所有注册过的 controller 回调：防止 Activity 重建后旧实例继续收回调触发自动播放
        for (c in registeredControllers) {
            runCatching { c.unregisterCallback(metadataCallback) }
        }
        registeredControllers.clear()
        currentController?.unregisterCallback(metadataCallback)
        currentController = null
        runCatching { lbm.unregisterReceiver(notifyReceiver) }
        runCatching { lbm.unregisterReceiver(externalNotifyReceiver) }
        // 关闭音乐浮窗：Activity 销毁时不能留下孤儿浮窗
        handler.removeCallbacks(musicFloatResend)
        setMusicFloatVisible(false)
        hideLyricFloat()
    }

    // ===== 卡拉OK悬浮歌词：跨 page 常驻、可拖动/拉伸、扫光高亮 =====
    private val wm =
        context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
    private var lyricFloatView: FrameLayout? = null
    private var karaokeView: KaraokeTextView? = null
    /**
     * 悬浮歌词是否真的 addView 成功过。
     * 不能用 lyricFloatView != null 判断：createLyricFloat 会先赋值，addView 可能在
     * 没有悬浮窗权限时抛异常，此时引用非空但窗口从未挂上。若拿它当"曾经显示过"，
     * hideLyricFloat 会触发 renderPlaying → refreshLyric → updateLyricFloat 的无限递归，
     * 主线程直接卡死触发 ANR（实测 v78 无线悬浮窗权限时必现）。
     */
    private var lyricFloatAttached = false
    /**
     * addView 因无悬浮窗权限失败后置真：本次桌面停留期间不再尝试。
     * lyricTick 每 100ms 会走一次 refreshLyric → updateLyricFloat，不拦住就会每 100ms
     * 抛一次异常、记一条日志。用户去设置里授权后回到桌面（setFloatAreaVisible(true)）时重置。
     */
    private var lyricFloatDenied = false
    /** 自动拉起过绑定 App 的包名：进程内每个 App 最多拉起一次，避免"点一次弹一次" */
    private var primeAttemptedPkg: String? = null
    /** 创建悬浮歌词时记录的背景不透明度（0-100），设置变化时用于触发重建 */
    private var lastLyricBgAlpha = -1
    private var lyricFloatNext: KaraokeTextView? = null
    /** 最近一次排布用的"当前行|下一行"文本，用于避免每次 tick 重排字号 */
    private var lyricLineKey: String? = null
    /** 已应用到悬浮窗的几何（位置/宽高），几何没变时避免每 100ms 调一次 WindowManager.updateViewLayout */
    private var floatAppliedGeo: String? = null
    /** 上一次同步给负一屏的歌词行，文本不变时不重复回调 */
    private var lastMinusLyricCur: String? = null
    private var lastMinusLyricNext: String? = null
    /** 两行歌词的纵向容器（按奇偶句交换上下顺序） */
    private var lyricColumn: LinearLayout? = null
    /** 当前演唱行是否在上行；偶数句在上（左上），奇数句在下（右下），形成从左到右、从上到下的推进 */
    private var lyricCurOnTop = true
    /** 悬浮歌词右下角拉伸手柄 */
    private var lyricFloatHandle: View? = null
    /** 已应用到悬浮歌词的外观（true=夜间）；null 表示尚未应用 */
    private var floatNightApplied: Boolean? = null
    private var desktopVisible = false
    private var playingNow = false
    private var floatX = -1
    private var floatY = -1
    private var floatW = -1
    private var floatH = -1
    /** 提供悬浮地图几何（边界格式 x1,y1,x2,y2），用于默认位置 */
    var floatBoundsProvider: (() -> IntArray?)? = null
    /** 返回悬浮歌词底边允许到达的最大屏幕 y 坐标（px，屏幕绝对坐标，不含系统栏/底部 Dock 区域）。
     *  负一屏时返回 minusBar 顶部，系统 Dock 显示时返回系统 Dock 顶部，其余返回屏幕底部。 */
    var lyricBottomLimitProvider: (() -> Int)? = null

    /** 负一屏音乐区回调：render 时把歌名/歌手/封面/播放状态同步给负一屏横条 */
    var onMinusMusic: ((title: String, artist: String, cover: Bitmap?, playing: Boolean) -> Unit)? = null
    /** 负一屏歌词回调：每 100ms 把当前行/下一行歌词同步给负一屏横条中间 */
    var onMinusLyric: ((current: String, next: String) -> Unit)? = null

    /** 播放按钮统一入口（负一屏横条）：
     *  有会话 → 直接切播放/暂停；
     *  无会话（首次安装/音乐 App 没启动）→ 与桌面音乐启动卡一致：
     *    未授予通知使用权 → 先弹权限申请；已授权 → 拉起绑定的音乐 App。 */
    fun onPlayPressed() {
        // 外部音源下桌面显示外部音源卡片，负一屏按钮也走同一套暂停/恢复逻辑
        val source = AudioSourceTracker.current
        if (AudioSourceTracker.isExternal(source)) {
            KeyMapMusicToggle.toggle(context, this, null)
            return
        }
        val c = currentController
        if (c != null) { togglePlay(); return }
        // 没有会话时按播放会拉起绑定音乐 App，也算一次播放尝试
        prepareAudioSourceForFirstPlay()
        if (hasPermission) launchPreferredApp() else requestPermission()
    }

    /** 负一屏横条播放/暂停按钮：切换当前控制器播放状态 */
    fun togglePlay() {
        val c = currentController ?: return
        safe {
            if (isPlaying(c.playbackState)) {
                userPause()
                c.transportControls.pause()
            } else {
                KeyMapMusicToggle.onMyMusicManualPlay(context.applicationContext)
                prepareAudioSourceForFirstPlay()
                userPaused = false
                c.transportControls.play()
            }
        }
    }

    /** 仅按键映射 ACTION_MUSIC_TOGGLE 专用：当前是否存在音乐会话（播放或暂停） */
    fun hasSessionForKeyMap(): Boolean = currentController != null

    /** 仅按键映射 ACTION_MUSIC_TOGGLE 专用：当前音乐是否正在播放 */
    fun isPlayingForKeyMap(): Boolean =
        currentController?.let { isPlaying(it.playbackState) } == true

    /**
     * 仅按键映射 ACTION_MUSIC_TOGGLE 专用：暂停当前音乐并阻止自动恢复。
     * 与普通暂停/播放按钮分开，不在这里切换音频源，也不处理无会话时拉起 App。
     */
    fun pauseForKeyMap(): Boolean {
        val c = currentController ?: return false
        if (!isPlaying(c.playbackState)) return false
        userPause()
        runCatching { c.transportControls.pause() }
        Log.i(TAG, "按键映射暂停播放：暂停音乐 ${c.packageName}")
        return true
    }

    /**
     * 仅按键映射 ACTION_MUSIC_TOGGLE 专用：播放绑定音乐。
     * 已有会话则恢复播放（即使当前已是播放态也不会反向暂停），无会话则拉起绑定音乐 App。
     */
    fun playBoundForKeyMap() {
        val c = currentController
        prepareAudioSourceForFirstPlay()
        if (c == null) {
            if (hasPermission) launchPreferredApp() else requestPermission()
            Log.i(TAG, "按键映射暂停播放：无会话，拉起绑定音乐")
            return
        }
        userPaused = false
        cancelAllAuto()
        runCatching { c.transportControls.play() }
        Log.i(TAG, "按键映射暂停播放：播放绑定音乐 ${c.packageName}")
    }

    /** 首次尝试在 NUI 播放音乐前检查/切换到“我的音乐”音频源（进程内只执行一次） */
    private fun prepareAudioSourceForFirstPlay() {
        runCatching { CarAudioSourceController.ensureMyMusicSourceOnFirstPlay(context.applicationContext) }
            .onFailure { Log.w(TAG, "首次播放音乐检查音频源失败: ${it.message}") }
    }

    /** 跳转到指定播放位置（毫秒） */
    fun seekTo(ms: Long) {
        val c = currentController ?: return
        val target = ms.coerceAtLeast(0L)
        // 作废暂停期间的冻结位置，按目标位置重新显示
        frozenPosition = -1L
        lastSeenState = PlaybackState.STATE_NONE
        // 酷我车机版 seek 后不会立刻更新 MediaSession 的 position（声音已经跳过去了，
        // 上报值还按旧进度递增），只等播放器确认会一直等不到。这里以拖动结果为准建一个
        // 本地锚点，按播放/暂停状态自行推算，直到播放器上报的位置追上锚点。
        val st = c.playbackState
        seekAnchorPos = target
        seekAnchorAt = android.os.SystemClock.elapsedRealtime()
        seekAnchorPlaying = st?.state == PlaybackState.STATE_PLAYING
        Log.i(TAG, "seek 请求: ${target}ms 播放器当前=${st?.position}ms state=${st?.state}")
        safe { c.transportControls.seekTo(target) }
    }

    /**
     * 当前播放位置（毫秒）。
     *
     * 优先级：本地 seek 锚点 > 播放器上报。
     *   - seek 锚点：拖动/跳转后由 NUI 自己维护基准（播放时随系统时钟推进，暂停时定住），
     *     因为酷我 seek 后不会更新 MediaSession 的 position，等它确认会一直回弹。
     *     当播放器上报值追上锚点（进入容差）时再交还，恢复正常跟随。
     *   - 播放态：直接用上报的 position。
     *   - 非播放态（暂停/缓冲/被语音打断）：冻结在离开播放态那一刻的位置。部分车机播放器
     *     暂停后仍持续上报递增的 position，继续跟随会让进度和歌词在暂停时继续前进；也不能
     *     用 position - elapsed*speed 去"还原"，那会把进度拉到更早，打断越久歌词落后越多。
     * 返回 -1 表示当前没有会话。
     */
    fun stablePosition(): Long {
        val c = currentController ?: return -1L
        val st = c.playbackState ?: return -1L
        if (seekAnchorPos >= 0L) {
            val now = android.os.SystemClock.elapsedRealtime()
            val playing = st.state == PlaybackState.STATE_PLAYING
            // 播放/暂停切换：把之前累计的进度落成新基准，暂停期间不计时
            if (playing != seekAnchorPlaying) {
                if (seekAnchorPlaying) seekAnchorPos += (now - seekAnchorAt)
                seekAnchorAt = now
                seekAnchorPlaying = playing
            }
            // 播放器上报值追上锚点（seek 已被它感知）→ 结束锚点，回到正常跟随
            val local = seekAnchorPos + if (playing) (now - seekAnchorAt) else 0L
            if (kotlin.math.abs(st.position - local) <= SEEK_ALIGN_TOLERANCE_MS) {
                Log.i(TAG, "seek 对齐: 播放器=${st.position}ms 本地=${local}ms")
                seekAnchorPos = -1L
                return st.position.coerceAtLeast(0L)
            }
            return local.coerceAtLeast(0L)
        }
        val raw = st.position.coerceAtLeast(0L)
        if (st.state == PlaybackState.STATE_PLAYING) {
            lastSeenState = st.state
            frozenPosition = -1L
            return raw
        }
        // 刚从播放态掉下来（暂停/被语音抢占/缓冲）：把当前位置定住，之后的上报一律忽略
        if (lastSeenState == PlaybackState.STATE_PLAYING || frozenPosition < 0L) {
            frozenPosition = raw
        }
        lastSeenState = st.state
        return frozenPosition
    }

    /** 当前会话播放进度：(已播毫秒, 总时长毫秒)。无会话或时长未知返回 null（供负一屏进度条使用）。 */
    fun playbackProgress(): Pair<Long, Long>? {
        val c = currentController ?: return null
        val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        if (dur <= 0L) return null
        val pos = stablePosition()
        if (pos < 0L) return null
        return pos.coerceIn(0L, dur) to dur
    }

    /** 重新 addView 把歌词窗提到最上层（盖住高德浮窗） */
    fun bringLyricFloatToFront() {
        val view = lyricFloatView ?: return
        val lp = view.layoutParams as? android.view.WindowManager.LayoutParams ?: return
        runCatching {
            wm.removeViewImmediate(view)
            wm.addView(view, lp)
        }
    }

    /**
     * 左右转向盲区期间隐藏桌面歌词浮窗：不停止音乐，仅摘掉歌词 overlay；
     * 结束后取消屏蔽，若音乐仍在播放且「显示桌面歌词」开启则自动恢复。
     */
    fun setCameraLyricHidden(hidden: Boolean) {
        if (globalCameraLyricBlocked == hidden) return
        globalCameraLyricBlocked = hidden
        if (hidden) {
            Log.i(LSYNC, "FLOAT 转向盲区：隐藏桌面歌词（音乐不暂停）")
            globalFloatOwner?.hideLyricFloat()
            hideLyricFloat()
        } else {
            Log.i(LSYNC, "FLOAT 转向盲区结束：按播放状态和桌面歌词开关恢复")
            updateLyricFloat()
        }
    }

    fun setFloatAreaVisible(v: Boolean) {
        val was = desktopVisible
        desktopVisible = v
        if (v) {
            // 重新回到桌面时给一次重试机会：用户可能刚在设置里补授了悬浮窗权限
            lyricFloatDenied = false
            // 页面隐藏/Activity 退后台期间停掉歌词定时器；回来时恢复，避免后台实例每 100ms 空转
            if (!lyricTickRunning) {
                lyricTickRunning = true
                handler.removeCallbacks(lyricTick)
                handler.post(lyricTick)
            }
        } else if (was || lyricTickRunning) {
            lyricTickRunning = false
            handler.removeCallbacks(lyricTick)
        }
        updateLyricFloat()
        // 退到其他页面/Activity 时必须同步摘掉 TYPE_APPLICATION_OVERLAY 歌词窗：
        // updateLyricFloat 在 lyricFloatDenied 等早退分支下不会清理已有窗口，
        // 否则歌词窗会残留在天气/油耗分析/设置等面板上方遮挡内容。
        if (!v) hideLyricFloat()
    }

    private fun defaultFloatGeo() {
        val bounds = floatBoundsProvider?.invoke()
        if (bounds != null) {
            floatW = (bounds[2] - bounds[0]) * 4 / 5
            floatH = dp(110)
            floatX = bounds[0] + (bounds[2] - bounds[0]) / 10
            floatY = bounds[3] - dp(150)
        } else {
            floatX = dp(200); floatY = dp(700)
            floatW = dp(700); floatH = dp(110)
        }
    }

    private fun loadFloatGeo() {
        floatX = prefs.getInt("lyric_x", -1)
        floatY = prefs.getInt("lyric_y", -1)
        floatW = prefs.getInt("lyric_w", -1)
        floatH = prefs.getInt("lyric_h", -1)
        if (floatX < 0 || floatW <= 0 || floatH <= 0) defaultFloatGeo()
    }

    private fun saveFloatGeo() {
        prefs.edit {
            putInt("lyric_x", floatX); putInt("lyric_y", floatY)
            putInt("lyric_w", floatW); putInt("lyric_h", floatH)
        }
    }

    private fun createLyricFloat() {
        // 进程内可能有多个 MusicHost（多个 MainActivity task 并存）：先摘掉上一个实例挂的歌词窗，
        // 否则两个窗口几何相同会重叠，拖动其中一个才露出下面那个
        globalFloatView?.let { old ->
            if (old !== lyricFloatView) runCatching { wm.removeView(old) }
        }
        globalFloatOwner = this
        val percent = MusicHost.lyricBgAlpha(context)
        lastLyricBgAlpha = percent
        val bgAlpha = percent * 255 / 100   // 0-100% → 0-255，默认 80% ≈ 204
        val root = FrameLayout(context).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor((bgAlpha shl 24).toInt())   // 黑色 + 背景不透明度
                cornerRadius = dp(14).toFloat()
            }
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(8), dp(30), dp(8))
            clipChildren = true
            clipToPadding = true
        }
        karaokeView = KaraokeTextView(context).apply {
            textSize = 26f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        lyricFloatNext = KaraokeTextView(context).apply {
            textSize = 14f
            // 与主行同一套绘制逻辑：空间够时两行同字号、同配色（下一行 progress 恒为 0，
            // 表现为"未唱"颜色），空间不够时再退回小字副行
            progress = 0f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        // 两行按"阅读顺序"轮转：偶数句在上行（左上），奇数句在下行（右下），
        // 当前行唱完就跳到另一行继续唱，同时刚唱完的那一行换成再下一句
        lyricColumn = col
        lyricCurOnTop = true
        col.addView(karaokeView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(lyricFloatNext, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.clipChildren = true
        root.clipToPadding = true
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 右下角拉伸手柄
        val handle = View(context).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
            }
        }
        root.addView(handle, FrameLayout.LayoutParams(dp(18), dp(4)).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            marginEnd = dp(8); bottomMargin = dp(6)
        })
        lyricFloatHandle = handle
        root.setOnTouchListener(floatTouch)
        lyricFloatView = root
        globalFloatView = root
        // 按当前外观着色（夜间黑底亮字 / 白天蓝底白字）
        floatNightApplied = null
        applyFloatColors(force = true)
    }

    /**
     * 悬浮歌词配色随昼夜：背景、副行、手柄保持原样不动，只换文字——
     *   - 夜间：灰白未唱 + 金色扫光；
     *   - 白天：纯白未唱 + 宝蓝扫光（KTV 风格）。
     */
    private fun applyFloatColors(force: Boolean = false) {
        val view = lyricFloatView ?: return
        val night = MusicHost.lyricNight(context)
        if (!force && floatNightApplied == night) return
        floatNightApplied = night
        val bgAlpha = lastLyricBgAlpha * 255 / 100
        (view.background as? android.graphics.drawable.GradientDrawable)?.setColor(bgAlpha shl 24)
        karaokeView?.night = night
        lyricFloatNext?.night = night
        (lyricFloatHandle?.background as? android.graphics.drawable.GradientDrawable)?.setColor(0xFF00E5FF.toInt())
    }

    private var touchMode = 0 // 0 无 1 移动 2 拉伸
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var geoStartX = 0
    private var geoStartY = 0
    private var geoStartW = 0
    private var geoStartH = 0
    private val floatTouch = View.OnTouchListener { _, e ->
        when (e.action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                val v = lyricFloatView ?: return@OnTouchListener false
                val inHandle = e.x > v.width - dp(48) && e.y > v.height - dp(32)
                touchMode = if (inHandle) 2 else 1
                touchStartX = e.rawX; touchStartY = e.rawY
                geoStartX = floatX; geoStartY = floatY
                geoStartW = floatW; geoStartH = floatH
                true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dx = (e.rawX - touchStartX).toInt()
                val dy = (e.rawY - touchStartY).toInt()
                if (touchMode == 1) {
                    floatX = geoStartX + dx
                    floatY = (geoStartY + dy).coerceAtMost(lyricMaxY())
                } else if (touchMode == 2) {
                    floatW = (geoStartW + dx).coerceAtLeast(dp(240))
                    floatH = (geoStartH + dy).coerceIn(dp(70), dp(300))
                    floatY = floatY.coerceAtMost(lyricMaxY())
                }
                applyFloatLayout()
                true
            }
            else -> {
                touchMode = 0
                saveFloatGeo()
                applyFloatLayout()
                true
            }
        }
    }

    /** 悬浮歌词当前窗口坐标系原点相对屏幕的 y 偏移（状态栏/导航栏导致），由布局落地后校准 */
    private var floatOriginY = 0

    /** 悬浮歌词在当前屏幕上的最大 y（窗口坐标）：底边不能超过当前页底部 Dock/系统 Dock。 */
    private fun lyricMaxY(): Int {
        val screenH = context.resources.displayMetrics.heightPixels
        val absLimit = lyricBottomLimitProvider?.invoke()?.takeIf { it > 0 } ?: screenH
        return (absLimit - floatOriginY - floatH).coerceAtLeast(0)
    }

    /** 窗口布局稳定后校准 lp.y 与屏幕坐标的原点偏移 */
    private fun calibrateFloatOrigin() {
        val view = lyricFloatView ?: return
        view.post {
            val v = lyricFloatView ?: return@post
            val lp = v.layoutParams as? android.view.WindowManager.LayoutParams ?: return@post
            if (!v.isAttachedToWindow || v.height <= 0) return@post
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val origin = loc[1] - lp.y
            if (origin != floatOriginY) {
                floatOriginY = origin
                applyFloatLayout(force = true)
            }
        }
    }

    /** 页切换 / 系统 Dock 显隐 / 负一屏底栏布局变化后立即重算歌词位置 */
    fun refreshLyricFloatPosition() {
        if (lyricFloatView == null) return
        applyFloatLayout(force = true)
        calibrateFloatOrigin()
    }

    private fun applyFloatLayout(force: Boolean = true) {
        val view = lyricFloatView ?: return
        val lp = view.layoutParams as? android.view.WindowManager.LayoutParams ?: return
        val y = floatY.coerceAtMost(lyricMaxY())
        val geo = "$floatX,$y,${floatW}x${floatH}"
        if (!force && geo == floatAppliedGeo && lp.width == floatW && lp.height == floatH) return
        lp.x = floatX; lp.y = y; lp.width = floatW; lp.height = floatH
        layoutLyricLines(floatW, floatH)
        runCatching { wm.updateViewLayout(view, lp) }
        floatAppliedGeo = geo
    }

    /**
     * 按句序把"当前行"放到上行或下行：偶数句在上（左上），奇数句在下（右下）。
     * @return 是否真的换了行（换了要重排 startAt）
     */
    private fun applyLyricRowOrder(curOnTop: Boolean): Boolean {
        val col = lyricColumn ?: return false
        val cur = karaokeView ?: return false
        val nxt = lyricFloatNext ?: return false
        if (curOnTop == lyricCurOnTop && col.childCount == 2) return false
        lyricCurOnTop = curOnTop
        col.removeAllViews()
        val lp = { LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        if (curOnTop) {
            col.addView(cur, lp())
            col.addView(nxt, lp())
        } else {
            col.addView(nxt, lp())
            col.addView(cur, lp())
        }
        return true
    }

    /** 字幕排布用测量画笔（只量宽度，不参与绘制） */
    private val lyricMeasurePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    /**
     * 按窗口尺寸排布歌词行（优先保证字号，水平方向尽量不缩字）：
     *  1. 两行同样式（高度算出的字号）放得下 → 两行错开，当前行按句序上下轮转；
     *  2. 放不下 → 单行主歌词（仍是完整字号）+ 下方小字副行（下一句）；
     *  3. 主行/副行仍放不下 → 只留一行主歌词（不显示副行）；
     *  4. 最后才按宽度缩小主行字号，保证整句完整不出现省略号。
     * 垂直方向拖动窗口会改高度，字号随之变大/变小；水平方向拖动不改字号。
     */
    private fun layoutLyricLines(w: Int, h: Int) {
        val cur = karaokeView ?: return
        val nxt = lyricFloatNext ?: return
        // 内容区宽度 = 窗口宽减去容器左右内边距（描边余量由左右 margin 兜住）
        val contentW = (w - dp(18) - dp(30)).coerceAtLeast(1).toFloat()
        val availH = (h - dp(8) - dp(8)).coerceAtLeast(1).toFloat()
        val curText = cur.text?.toString().orEmpty()
        val nextText = nxt.text?.toString().orEmpty()
        // 单行基准字号（沿用旧观感）：窗口高度的 30%
        val oneLineSize = h * 0.30f
        // 两行按高度分到的字号
        val twoLineSize = minOf(availH / 2f / 1.2f, oneLineSize)
        // 左右错开：上一行靠左、下一行靠右，两侧各留 0.5 个字宽的边（同时给白天描边留余量）
        val marginFactor = 0.5f
        // 量宽用的画笔必须和 KaraokeTextView 实际绘制保持一致（字体/字距），否则会估小导致 "…"
        val mp = lyricMeasurePaint
        mp.typeface = cur.typeface
        mp.textScaleX = cur.textScaleX
        mp.letterSpacing = cur.letterSpacing
        fun measure(text: String, size: Float): Float {
            mp.textSize = size
            return mp.measureText(text)
        }
        // 两行模式不缩字号：两行都要完整放进各自可用宽度（contentW - 2*margin）
        val twoLineMaxW = contentW - 2f * marginFactor * twoLineSize
        val twoLine = nextText.isNotEmpty() &&
            measure(curText, twoLineSize) <= twoLineMaxW &&
            measure(nextText, twoLineSize) <= twoLineMaxW
        // 两行模式按句序上下轮转；单行模式主句固定在首行，副行小字永远在它下面
        applyLyricRowOrder(if (twoLine) lyricHighlight.coerceAtLeast(0) % 2 == 0 else true)
        if (twoLine) {
            cur.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, twoLineSize)
            nxt.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, twoLineSize)
            val margin = marginFactor * twoLineSize
            val tw1 = measure(curText, twoLineSize)
            val tw2 = measure(nextText, twoLineSize)
            // 上行永远靠左、下行永远靠右；当前行落在哪一行就由哪一行对齐
            if (lyricCurOnTop) {
                cur.startAt = margin
                nxt.startAt = (contentW - margin - tw2).coerceAtLeast(margin)
            } else {
                nxt.startAt = margin
                cur.startAt = (contentW - margin - tw1).coerceAtLeast(margin)
            }
            nxt.visibility = View.VISIBLE
        } else {
            // 单行：主句居中，按宽度决定是否需要缩小字号（最后手段）
            val curW = measure(curText, oneLineSize)
            val fitsAtFull = curW <= contentW
            val mainSize = if (fitsAtFull) oneLineSize else oneLineSize * contentW / curW
            val subSize = minOf(h * 0.15f, oneLineSize * 0.55f)
            // 副行只在"主行不用缩字"且"副行小字也放得下"时显示；否则按优先级只留一行
            val showSub = fitsAtFull && nextText.isNotEmpty() &&
                measure(nextText, subSize) <= contentW
            cur.startAt = Float.NaN
            nxt.startAt = Float.NaN
            cur.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, mainSize)
            nxt.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, subSize)
            nxt.visibility = if (showSub) View.VISIBLE else View.GONE
        }
    }

    /**
     * 移除悬浮歌词。
     * @param reRender 移除后是否重绘音乐栏以恢复内嵌歌词。内部重建场景（改不透明度等）
     *  必须传 false，否则重绘又会回到 refreshLyric → updateLyricFloat 形成递归。
     */
    private fun hideLyricFloat(reRender: Boolean = true) {
        // 只有真的挂上过窗口才需要重绘，否则"建了但 addView 失败"的引用会误触重绘
        val wasAttached = lyricFloatAttached
        lyricFloatView?.let {
            runCatching { wm.removeView(it) }
            if (globalFloatView === it) globalFloatView = null
        }
        // 释放"全局歌词窗主人"：另一个实例（如果还活着且可见）下一轮 tick 才能接手
        if (globalFloatOwner === this) globalFloatOwner = null
        lyricFloatView = null
        karaokeView = null
        lyricFloatNext = null
        lyricFloatHandle = null
        lyricColumn = null
        lyricLineKey = null
        floatNightApplied = null
        floatAppliedGeo = null
        lyricFloatAttached = false
        // 悬浮歌词消失时重绘音乐栏，恢复内嵌歌词
        if (wasAttached && reRender) currentController?.let { renderPlaying(it) }
    }

    private fun updateLyricFloat() {
        // 无悬浮窗权限且已失败过一次：本次桌面停留期间直接跳过，别让 100ms 定时刷新反复抛异常
        if (lyricFloatDenied) return
        // 转向盲区画面期间强制隐藏桌面歌词；音乐仍继续播放，结束时再按开关/播放态恢复
        if (globalCameraLyricBlocked) { hideLyricFloat(); return }
        // 窗口已被另一个 MusicHost 实例接管（进程内只允许一个歌词窗）：本地引用作废，按需重建。
        // 必须先做这一步再判断 owner：否则自己的旧窗体被新主人摘掉后引用还非空，
        // 下次轮到自己当主人时不会重建，歌词窗就再也不出现了。
        if (lyricFloatView != null && globalFloatView !== lyricFloatView) {
            lyricFloatView = null
            karaokeView = null
            lyricFloatNext = null
            lyricFloatHandle = null
            lyricFloatAttached = false
            floatNightApplied = null
        }
        // 进程内可能有多个 MusicHost（两个 MainActivity 实例并存时各一个）。
        // 全局歌词窗只能有一个"主人"：否则两边每个 tick 都会发现窗口不属于自己 → 摘掉重建，
        // 窗口每秒被销毁重建 10 次，桌面歌词就一直在闪（日志里表现为 HL/META 成对重复）。
        // 这里只让已经在负责显示的实例继续持有；它退到后台（desktopVisible=false）才允许接管。
        val owner = globalFloatOwner
        if (owner != null && owner !== this) {
            // 主人必须"真的还在维护窗口"：可见 + tick 还在跑 + 没有被拒绝悬浮窗权限。
            // 否则（activity 已退后台/已停 tick/无权限）立即让位，避免歌词窗再也不出现。
            val ownerActive = owner.desktopVisible && owner.lyricTickRunning && !owner.lyricFloatDenied
            if (ownerActive) return
            globalFloatOwner = null
            Log.i(LSYNC, "FLOAT 接管：旧实例 inactive visible=${owner.desktopVisible}"
                + " tick=${owner.lyricTickRunning} denied=${owner.lyricFloatDenied}")
        }
        // 音乐 App 悬浮显示中：其界面已占据音乐窗口区域（含歌词），NUI 悬浮歌词再叠加会重复/遮挡
        if (!desktopVisible || !playingNow || musicFloatRequested) { hideLyricFloat(); return }
        // 关闭「显示桌面歌词」：整个歌词框都不显示（有词无词都不显示）
        if (!desktopLyricEnabled(context)) { hideLyricFloat(); return }
        val hasLyric = lyrics.isNotEmpty()
        // 设置页改了背景不透明度：移除旧悬浮窗，下一次显示时按新值重建
        // 这里不能重绘：下面紧接着就会重建，重绘会绕回本函数造成递归
        if (lastLyricBgAlpha != MusicHost.lyricBgAlpha(context)) {
            hideLyricFloat(reRender = false)
        }
        if (lyricFloatView == null) {
            loadFloatGeo()
            createLyricFloat()
            val lp = android.view.WindowManager.LayoutParams().apply {
                type = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION") android.view.WindowManager.LayoutParams.TYPE_PHONE
                format = android.graphics.PixelFormat.TRANSLUCENT
                flags = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                gravity = Gravity.TOP or Gravity.START
            }
            // addView 可能因无悬浮窗权限抛异常（SecurityException / BadTokenException）。
            // 失败时绝不能走 hideLyricFloat()：那时引用已非空，会被当成"曾经显示过"而触发
            // renderPlaying → renderCompactNoCover → refreshLyric → updateLyricFloat 递归，
            // 主线程无限重建视图直到 ANR。这里直接清引用退出，本次不显示歌词即可。
            val newView = lyricFloatView!!
            val added = runCatching {
                wm.addView(newView, lp)
            }.isSuccess
            if (!added) {
                if (globalFloatView === newView) globalFloatView = null
                if (globalFloatOwner === this) globalFloatOwner = null
                lyricFloatView = null
                karaokeView = null
                lyricFloatNext = null
                lyricFloatAttached = false
                lyricFloatDenied = true
                Log.w(TAG, "悬浮歌词 addView 失败（多半是无 SYSTEM_ALERT_WINDOW 权限），本次桌面停留期间不再重试")
                return
            }
            lyricFloatAttached = true
            calibrateFloatOrigin()
            // 悬浮歌词出现时重绘音乐栏，隐藏内嵌歌词
            currentController?.let { renderPlaying(it) }
        }
        // 几何只在首次显示/尺寸变化时同步到 WindowManager；每 100ms 的进度刷新不再触发窗口 relayout
        applyFloatLayout(force = false)
        val curText: String
        val nextText: String
        if (hasLyric) {
            val idx = lyricHighlight.coerceAtLeast(0)
            // 歌词可能在上面 createLyricFloat 触发的 renderPlaying 递归里被切歌清空，
            // 这里必须再取一次，取不到就跳过本轮（下一轮 tick 会重建）
            val cur = lyrics.getOrNull(idx) ?: return
            curText = cur.second
            nextText = lyrics.getOrNull(idx + 1)?.second ?: ""
            if (karaokeView?.text?.toString() != curText) karaokeView?.text = curText
            if (lyricFloatNext?.text?.toString() != nextText) lyricFloatNext?.text = nextText
            updateKaraokeProgress()
        } else {
            // 无歌词：主行固定提示，副行放一句原因总结（网络失败 / 没有 metadata / App 没给歌词等）
            curText = "暂无歌词"
            nextText = lyricReason
            if (karaokeView?.text?.toString() != curText) karaokeView?.text = curText
            if (karaokeView?.progress != 0f) karaokeView?.progress = 0f
            if (lyricFloatNext?.text?.toString() != nextText) lyricFloatNext?.text = nextText
        }
        // 换行/切歌/原因变化才重新排版；进度更新只走 KaraokeTextView.progress 局部重绘
        val lineKey = lyricHighlight.coerceAtLeast(0).toString() + "\u0000" + curText + "\u0000" + nextText
        if (lineKey != lyricLineKey) {
            lyricLineKey = lineKey
            layoutLyricLines(floatW, floatH)
        }
    }

    /** 负一屏歌词回调去重：歌词行没变时不重复通知（避免上层无意义刷新） */
    private fun emitMinusLyric(cur: String, next: String) {
        if (cur == lastMinusLyricCur && next == lastMinusLyricNext) return
        lastMinusLyricCur = cur
        lastMinusLyricNext = next
        onMinusLyric?.invoke(cur, next)
    }

    /** 卡拉OK扫光：按播放进度更新当前行已唱比例 */
    private fun updateKaraokeProgress() {
        val view = karaokeView ?: return
        val pos = stablePosition()
        if (pos < 0L) return
        val idx = lyricHighlight.coerceAtLeast(0)
        val cur = lyrics.getOrNull(idx) ?: return
        val start = cur.first
        val end = lyrics.getOrNull(idx + 1)?.first ?: (start + 5000L)
        view.progress = if (end > start) (pos - start).toFloat() / (end - start) else 1f
    }

    /**
     * 弹出"选择音乐 App"对话框。
     * @param onPickedLaunch 选中后是否立即启动新选的 App（例如：长按音乐面板从 QQ 切到酷我时用）。
     */
    private fun pickPreferredApp(onPickedLaunch: Boolean = false) {
        val apps = collectMusicApps(context)
        if (apps.isEmpty()) {
            NuiToast.show(context, "未检测到常用音乐 App，可从应用列表打开", Toast.LENGTH_LONG)
            return
        }
        onHideFloat?.invoke()
        val adapter = com.nui.launcher.IconTextAdapter(context, apps.map { it.third to it.second })
        val d = AlertDialog.Builder(context)
            .setTitle("选择音乐 App")
            .setAdapter(adapter) { _, which ->
                val chosen = apps[which]
                prefs.edit { putString(KEY_APP, chosen.first) }
                NuiToast.show(context, "已选择 ${chosen.second}", Toast.LENGTH_SHORT)
                if (onPickedLaunch) {
                    // 选完立即启动新 App，复用 launchPreferredApp 的浮窗 hide/show 逻辑
                    handler.postDelayed({ launchPreferredApp() }, 180L)
                }
            }.create()
        d.setOnDismissListener { onShowFloat?.invoke() }
        d.show()
    }

    /** LRC 元数据行关键字（作词/作曲/编曲等），解析时过滤掉，避免当前句高亮到这些行。 */
    private val LRC_META = Regex(
        """^(作词|作曲|编曲|制作人|制作|监制|混音|母带|录音|和声|合声|吉他|贝斯|键盘|弦乐|钢琴|鼓|发行|出品|版权|原唱|翻唱|纯音乐|OP|SP|演唱|统筹|企划|营销|宣传|推广|出版|授权|策划|填词|谱曲|原曲|原词|念白|口白|说唱|配唱|人声|封面|视觉|设计|插画|摄影|导演|编剧|剪辑|特效|调色|字幕|翻译|校对|审核|鸣谢|感谢|联合出品|联合发行|独家发行|独家出品|音乐统筹|音乐发行|音乐出品|音乐制作|音乐监制|音乐企划|音乐营销|音乐宣传|音乐推广|出品人|发行人|监制人|厂牌|唱片公司|经纪公司|经纪|代理|总代理|独家代理|发行代理|版权代理|词曲版权|录音版权|词曲|词曲作者|词曲创作|创作|创作者|创作人|原创|专辑|单曲|EP|流派|风格|语言|地区|国家|发行时间|发行日期|ISRC|UPC|EAN|条形码|唱片编号|版权所有|翻录必究|版权声明|法律声明)\s*[:：]?.*$"""
    )

    /** LRC 时间戳特征：[mm:ss 或 [mm:ss.xx，用于识别"这段文本是歌词" */
    private val LRC_LIKE = Regex("""\[\d{1,2}:\d{2}""")

    /** 从 MediaSession metadata 取歌词：先标准 key，再扫厂商自定义 key
     *  （酷我等车机版常把整首 LRC 塞在 "cn.kuwo.lyric" 这类自定义字段里）。
     *
     *  MediaMetadata 内部就是一个 Bundle，直接反射取出后按实际类型读：
     *  用 getString() 遍历遇到 Long/Bitmap 字段会抛 ClassCastException，
     *  系统会打一串 "Attempt to cast generated internal exception" 警告。 */
    private fun lyricFromMetadata(md: android.media.MediaMetadata?, pkg: String): String? {
        if (md == null) {
            metaLyricReason = "拿不到曲目信息（App 未发布播放数据）"
            // 每包只打一次：区分「App 没发布 metadata」和「发布了但没歌词」
            if (dumpedMetaPkgs.add("$pkg#null")) Log.d(TAG, "metadata 为空 pkg=$pkg（App 未发布 metadata）")
            return null
        }
        // 1) 标准化 key 直读：这是 Android 9+ 唯一可靠的方式。
        //    从 Android P 起非 SDK 接口受限，反射 MediaMetadata.mBundle 会失败（车机 Android 9 上
        //    正是这条断的），而 android.media.metadata.LYRIC 是公开 key，getText 可以直接拿。
        val direct = runCatching {
            md.getText(LYRIC_KEY)?.toString() ?: md.getString(LYRIC_KEY)
        }.getOrNull()
        if (direct != null && direct.length >= 40 && LRC_LIKE.containsMatchIn(direct)) {
            metaLyricReason = ""
            if (direct.length != lastMetaLyricLen) {
                lastMetaLyricLen = direct.length
                Log.d(TAG, "metadata 歌词 ${direct.length} 字 pkg=$pkg")
            }
            return direct
        }
        // 诊断：播放器确实发了 LYRIC 字段，但 NUI 因为"太短/没时间轴"没有采用。
        // 记录长度和哈希，避免误判成"NUI 没收到歌词"。
        if (direct != null && direct.length != lastRejectedLyricLen) {
            lastRejectedLyricLen = direct.length
            Log.i(LSYNC, "LYRIC 被拒 len=${direct.length} lrcLike=${LRC_LIKE.containsMatchIn(direct)}"
                + " hash=${lrcHash(direct)} first=\"${lrcFirstLine(direct)}\" pkg=$pkg")
        }
        // 2) Android 9+ 拿不到别的自定义 key：只能按"有没有 LYRIC 字段"给原因
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            metaLyricReason = if (direct != null) "歌词缺少时间轴，无法滚动"
            else "该音乐 App 没有提供歌词"
            if (dumpedMetaPkgs.add(pkg)) {
                Log.d(TAG, "metadata 无歌词 pkg=$pkg（API ${Build.VERSION.SDK_INT} 不再反射 mBundle）")
            }
            return null
        }
        // 3) Android 8 及以下：反射 mBundle 枚举自定义 key（老系统没有非 SDK 接口限制）
        val bundle = runCatching {
            android.media.MediaMetadata::class.java
                .getDeclaredField("mBundle")
                .apply { isAccessible = true }
                .get(md) as? android.os.Bundle
        }.getOrNull()
        if (bundle == null) {
            metaLyricReason = "曲目信息读取失败"
            return null
        }
        var hit: String? = null
        for (key in bundle.keySet()) {
            val raw = bundle.get(key) ?: continue
            val text = when (raw) {
                is CharSequence -> raw.toString()
                is Array<*> -> raw.joinToString("\n") { it?.toString() ?: "" }
                else -> null
            } ?: continue
            if (text.length >= 40 && LRC_LIKE.containsMatchIn(text)) { hit = text; break }
        }
        if (hit != null) {
            metaLyricReason = ""
            if (hit.length != lastMetaLyricLen) {
                lastMetaLyricLen = hit.length
                Log.d(TAG, "metadata 歌词 ${hit.length} 字 pkg=$pkg")
            }
        } else {
            // 原因分两类：压根没有歌词字段 / 有字段但格式不适合滚动
            val hasLyricKey = bundle.keySet().any { it.contains("lyric", ignoreCase = true) }
            metaLyricReason = if (hasLyricKey) "歌词缺少时间轴，无法滚动" else "该音乐 App 没有提供歌词"
            if (dumpedMetaPkgs.add(pkg)) {
                // 每个包只打一次：真机上确认酷我把歌词放在哪个字段（没有就是压根没给）
                Log.d(TAG, "metadata 无歌词 pkg=$pkg keys=${bundle.keySet().joinToString()}")
            }
        }
        return hit
    }

    /** 解析 LRC 格式歌词：[mm:ss.xx]歌词文本 → (timeMs, text) 列表。
     *  毫秒部分可缺省（酷我经 MediaSession 注入的是 [mm:ss] 形式）。 */
    private fun parseLrc(raw: String?): List<Pair<Long, String>> {
        if (raw.isNullOrBlank()) return emptyList()
        val result = mutableListOf<Pair<Long, String>>()
        val tagRe = Regex("""\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?\]""")
        for (line in raw.lines()) {
            val matches = tagRe.findAll(line).toList()
            if (matches.isEmpty()) continue
            val lastTag = matches.last()
            val text = line.substring(lastTag.range.last + 1).trim()
            // 过滤 LRC 元数据行（作词/作曲/编曲/制作人等），避免前奏阶段高亮到这些行
            if (text.isEmpty() || LRC_META.matches(text)) continue
            for (m in matches) {
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val msDigits = m.groupValues[3]
                val ms = if (msDigits.isEmpty()) 0L else msDigits.toLong().let {
                    when (msDigits.length) { 1 -> it * 100; 2 -> it * 10; else -> it }
                }
                val timeMs = (min * 60 + sec) * 1000 + ms
                result.add(timeMs to text)
            }
        }
        return result.sortedBy { it.first }
    }

    /** 根据当前播放进度更新歌词高亮行（仅悬浮歌词，内嵌歌词已移除）。 */
    private fun refreshLyric() {
        val controller = currentController
        playingNow = controller?.playbackState?.state == PlaybackState.STATE_PLAYING
        // 外观（昼夜）可能在运行中切换：每轮刷新时同步一次悬浮歌词配色，变化时才重绘
        applyFloatColors()
        if (lyrics.isEmpty()) {
            emitMinusLyric("", "")
            // 没有歌词也走一次浮窗刷新：开关打开时显示"暂无歌词 + 原因"，关闭时内部会隐藏
            updateLyricFloat()
            return
        }
        // 位置在播放时跟随播放器上报、暂停/被打断时冻结在暂停那一刻（见 stablePosition），
        // 所以打断期间歌词会自然停住，不需要再按"是否在播报"额外冻结；那样反而会在音乐
        // 其实仍在前进（被系统静音而非暂停）时把歌词冻住，恢复声音后就比歌声慢。
        val pos = stablePosition()
        if (pos < 0L) { updateLyricFloat(); return }

        var idx = -1
        for (i in lyrics.indices) {
            if (lyrics[i].first <= pos) idx = i else break
        }
        // 播放位置早于首句歌词（前奏/无词段）：默认显示第一句
        if (idx < 0 && lyrics.isNotEmpty()) idx = 0
        if (idx >= 0 && idx != lyricHighlight) {
            lyricHighlight = idx
            Log.i(LSYNC, "iid=$diagId HL idx=$idx pos=${pos}ms hash=${lrcHash(lastLyricRaw)}"
                + " line=\"${lyrics[idx].second.take(24)}\"")
        }
        updateLyricFloat()
        // 同步负一屏横条歌词（当前行 + 下一行）
        val i = lyricHighlight.coerceAtLeast(0)
        emitMinusLyric(
            lyrics.getOrNull(i)?.second ?: "",
            lyrics.getOrNull(i + 1)?.second ?: "",
        )
    }

    /** 诊断用：歌词原文的短哈希（取 MD5 前 8 位）。
     *  同一首歌每次拿到应一致；切歌后仍等于上一首的哈希 = 播放器把旧歌词又发了一遍。 */
    private fun lrcHash(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return runCatching {
            val d = java.security.MessageDigest.getInstance("MD5").digest(raw.toByteArray())
            d.take(4).joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    /** 诊断用：歌词第一行（截断），便于人眼快速认出这是哪首歌 */
    private fun lrcFirstLine(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.lineSequence().firstOrNull { it.isNotBlank() }?.take(32) ?: ""
    }

    private fun dp(v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    companion object {
        /** NuiTts 播报钩子：true=开始播报，false=播报结束（由 MusicHost 实例注册实现） */
        @Volatile var ttsPauseHook: ((Boolean) -> Unit)? = null
        /** 已打过"metadata 无歌词"诊断日志的包名（每包一次，不刷屏） */
        private val dumpedMetaPkgs = mutableSetOf<String>()

        /** 上次命中的 metadata 歌词长度（变化才打日志） */
        private var lastMetaLyricLen = -1
        /** 用户主动暂停标记：全局静态——Activity 重建后新旧 MusicHost 并存时，任一实例暂停都能拦住所有实例的自动恢复 */
        var userPaused = false
        /** 用户主动暂停时间戳：全局静态 */
        var lastUserPauseAt = 0L
        /** 自动启动音乐是否已执行过——静态变量，防止 Activity 重建导致重复启动 */
        @Volatile private var autoLaunched = false
        /** CarPlay 已连接（桌面由 CarPlay 占位接管）：静态保存，屏蔽所有 MusicHost 实例的自动启动/自动播放/自动返回 */
        @Volatile private var carPlaySuppressed = false
        /**
         * 进程内唯一的悬浮歌词窗口。
         * 多个 MainActivity 实例（不同 task 同时存活）会各建一个 MusicHost，若各挂一个窗就会出现
         * 两个重叠的歌词框（拖动后错开才被发现）。新窗口 addView 前先把这里记录的旧窗摘掉，保证全局只有一个。
         */
        private var globalFloatView: FrameLayout? = null
        /** 进程内唯一歌词窗的当前主人：只允许它 add/update/remove，避免多实例互相抢窗导致闪烁 */
        private var globalFloatOwner: MusicHost? = null
        /** 左右转向盲区画面显示期间临时屏蔽桌面歌词浮窗（音乐继续播放，盲区结束后按开关/播放态恢复） */
        @Volatile private var globalCameraLyricBlocked = false
        private const val TAG = "MusicHost"
        /** 歌词同步诊断专用 tag：adb logcat -s NUI.LyricSync（真机日志请按此过滤） */
        private const val LSYNC = "NUI.LyricSync"
        private const val PREFS = "nui_music"
        private const val KEY_APP = "music_app"

        /** 采集已安装的音乐 App（白名单 + 关键字扫描），供选择器与首次引导复用 */
        fun collectMusicApps(context: Context): List<Triple<String, String, android.graphics.drawable.Drawable>> {
            val pm = context.packageManager
            val apps = mutableListOf<Triple<String, String, android.graphics.drawable.Drawable>>()
            val seen = mutableSetOf<String>()
            for (pkg in MUSIC_PACKAGES) {
                val installed = pm.getLaunchIntentForPackage(pkg) != null ||
                    runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
                if (!installed) continue
                seen.add(pkg)
                apps.add(Triple(pkg, appLabel(pm, pkg), appIcon(pm, pkg)))
            }
            runCatching {
                for (ai in pm.getInstalledApplications(0)) {
                    val pkg = ai.packageName
                    if (pkg in seen || pkg == context.packageName) continue
                    if (!isMusicLike(pm, ai)) continue
                    seen.add(pkg)
                    apps.add(Triple(pkg, appLabel(pm, pkg), appIcon(pm, pkg)))
                }
            }
            return apps
        }

        fun setBoundPackage(context: Context, pkg: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_APP, pkg).apply()
        }

        /** 当前绑定音乐 App 的显示名；未绑定返回 null */
        fun boundAppLabel(context: Context): String? {
            val pkg = boundPackage(context) ?: return null
            val pm = context.packageManager
            return appLabel(pm, pkg)
        }

        /** 首次引导用：弹出音乐 App 选择器，只保存绑定，不启动 App */
        fun pickMusicApp(context: Context, onPicked: () -> Unit = {}) {
            val apps = collectMusicApps(context)
            if (apps.isEmpty()) {
                Toast.makeText(context, "未检测到常用音乐 App，可从应用列表打开", Toast.LENGTH_LONG).show()
                return
            }
            val adapter = com.nui.launcher.IconTextAdapter(context, apps.map { it.third to it.second })
            AlertDialog.Builder(context)
                .setTitle("选择音乐 App")
                .setAdapter(adapter) { _, which ->
                    val chosen = apps[which]
                    setBoundPackage(context, chosen.first)
                    Toast.makeText(context, "已选择 ${chosen.second}", Toast.LENGTH_SHORT).show()
                    onPicked()
                }
                .create()
                .show()
        }

        private fun appLabel(pm: android.content.pm.PackageManager, pkg: String): String =
            runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }
                .getOrDefault(pkg)

        private fun appIcon(pm: android.content.pm.PackageManager, pkg: String): android.graphics.drawable.Drawable =
            runCatching { pm.getApplicationIcon(pkg) }.getOrDefault(pm.defaultActivityIcon)

        /** 音乐应用关键字识别（放宽匹配）：包名或应用名命中任一关键词即认为音乐应用。
         *  覆盖 QQ 音乐全系列（手机版/车机版/TV版/平板版/爱趣听及车厂定制改名版）、酷我、酷狗、网易云等。 */
        private fun isMusicLike(pm: android.content.pm.PackageManager, ai: android.content.pm.ApplicationInfo): Boolean {
            val pkg = ai.packageName.lowercase()
            val pkgKeywords = listOf(
                "qqmusic", "qqmusictv", "qqmusicpad", "aiqiting",
                "kuwo", "kwmusic", "kugou",
                "netease", "cloudmusic", "spotify",
                "music",
            )
            if (pkgKeywords.any { pkg.contains(it) }) return true
            val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault("")
            val labelKeywords = listOf(
                "音乐", "QQ音乐", "Q音", "酷我", "酷狗", "网易云", "爱趣听", "Spotify", "虾米", "咪咕", "汽水音乐",
            )
            if (labelKeywords.any { label.contains(it) }) return true
            return false
        }
        /** 自动启动音乐后，等 App 冷启动 + MediaSession 就绪再开始播放的延迟 */
        private const val AUTO_PLAY_DELAY_MS = 8000L
        private const val KEY_LYRIC_BG_ALPHA = "lyric_bg_alpha"
        private const val KEY_STYLE = "music_style"
        private const val KEY_FLOAT = "music_float"
        /** 显示桌面歌词开关（默认开） */
        private const val KEY_DESKTOP_LYRIC = "desktop_lyric"
        /** 桌面歌词样式：0=跟随桌面外观（默认），1=白天，2=晚上 */
        private const val KEY_LYRIC_STYLE = "lyric_style"
        const val LYRIC_STYLE_FOLLOW = 0
        const val LYRIC_STYLE_DAY = 1
        const val LYRIC_STYLE_NIGHT = 2
        /** 标准歌词 key：酷我改包把整首 LRC 写在这里 */
        private const val LYRIC_KEY = "android.media.metadata.LYRIC"
        /** 悬浮地图/音乐 App 浮窗广播（touka 插件协议，酷我车机版内置） */
        private const val ACTION_SHOW_MAP = "com.autonavi.plus.showmap"
        private const val ACTION_CLOSE_MAP = "com.autonavi.plus.closemap"
        /** 切歌后封面稳定期：等待酷我把过渡封面换成真实封面后再采用 */
        private const val COVER_SETTLE_MS = 1500L
        /** 拖动进度条后的本地锚点与播放器上报值的对齐容差：落入该范围视为播放器已跟上 */
        private const val SEEK_ALIGN_TOLERANCE_MS = 5_000L
        const val DEFAULT_LYRIC_BG_ALPHA = 20

        /** 读取当前绑定的音乐 App 包名（未绑定返回 null） */
        fun boundPackage(context: Context): String? =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_APP, null)

        /** “我的音乐”是否绑定了车机固件自带 QQ 音乐 */
        fun isBuiltInQqBound(context: Context): Boolean =
            boundPackage(context) == AudioSourceTracker.BUILTIN_QQ_MUSIC_PACKAGE

        /** 读取音乐外观，默认经典 */
        fun musicStyle(context: Context): MusicStyle =
            if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_STYLE, "classic") == "vinyl"
            ) MusicStyle.VINYL else MusicStyle.CLASSIC

        /** 保存音乐外观 */
        fun setMusicStyle(context: Context, style: MusicStyle) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_STYLE, if (style == MusicStyle.VINYL) "vinyl" else "classic").apply()
        }

        /** 读取悬浮歌词背景不透明度（0-100，默认 80） */
        fun lyricBgAlpha(context: Context): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_LYRIC_BG_ALPHA, DEFAULT_LYRIC_BG_ALPHA).coerceIn(0, 100)

        /** 保存悬浮歌词背景不透明度（0-100） */
        fun setLyricBgAlpha(context: Context, percent: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_LYRIC_BG_ALPHA, percent.coerceIn(0, 100)).apply()
        }

        /** 读取「音乐悬浮显示」开关（默认关） */
        fun floatEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_FLOAT, false)

        /** 保存「音乐悬浮显示」开关 */
        fun setFloatEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_FLOAT, enabled).apply()
        }

        /** 读取「显示桌面歌词」（默认开）：开启后播放中即使没有歌词也显示歌词框并给出原因 */
        fun desktopLyricEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_DESKTOP_LYRIC, true)

        /** 保存「显示桌面歌词」 */
        fun setDesktopLyricEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_DESKTOP_LYRIC, enabled).apply()
        }

        /** 读取桌面歌词样式（默认跟随桌面外观） */
        fun lyricStyle(context: Context): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_LYRIC_STYLE, LYRIC_STYLE_FOLLOW)
                .let { if (it == LYRIC_STYLE_DAY || it == LYRIC_STYLE_NIGHT) it else LYRIC_STYLE_FOLLOW }

        /** 保存桌面歌词样式 */
        fun setLyricStyle(context: Context, style: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_LYRIC_STYLE, style).apply()
        }

        /** 桌面歌词当前是否用夜间配色：白天/晚上按样式固定，跟随则看桌面外观 */
        fun lyricNight(context: Context): Boolean = when (lyricStyle(context)) {
            LYRIC_STYLE_DAY -> false
            LYRIC_STYLE_NIGHT -> true
            else -> UiTheme.isDark(context)
        }

        // 常见音乐 App 包名（用于启动卡选择列表，含车机版。QQ 音乐系列覆盖手机版/车机版/TV版/平板版/爱趣听）
        val MUSIC_PACKAGES = setOf(
            AudioSourceTracker.BUILTIN_QQ_MUSIC_PACKAGE,
            "com.netease.cloudmusic",
            "com.tencent.qqmusic",
            "com.tencent.qqmusiccar",
            "com.tencent.qqmusictv",
            "com.tencent.qqmusicpad",
            "com.tencent.aiqiting",
            "com.kugou.android",
            "com.kugou.android.lite",
            "cn.kuwo.player",
            "cn.kuwo.kwmusiccar",
            "com.android.mediacenter",
            "com.spotify.music",
            "com.luna.music",
            "com.luna.music.car",
        )
    }
}

/** 卡拉OK歌词行：未唱保持原灰白，已唱扫光夜间金色 / 白天宝蓝 */
class KaraokeTextView(context: Context) : androidx.appcompat.widget.AppCompatTextView(context) {
    var progress = 0f
        set(v) {
            val c = v.coerceIn(0f, 1f)
            if (field != c) { field = c; invalidate() }
        }
    /** 仅控制已唱扫光色：true 金色，false 宝蓝；未唱文字昼夜一致 */
    var night = true
        set(v) { if (field != v) { field = v; sungShaderKey = null; invalidate() } }
    /** 文本左端起点（px）；NaN = 水平居中。用于两行歌词的"阶梯错开" */
    var startAt = Float.NaN
        set(v) { if (field != v && !(field.isNaN() && v.isNaN())) { field = v; sungShaderKey = null; invalidate() } }
    private val basePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val sungPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    /** 复用扫光渐变/省略号测量对象，避免每帧（10Hz）分配对象触发 GC */
    private var sungShader: android.graphics.LinearGradient? = null
    private var sungShaderKey: String? = null
    private val ellipsizePaint = android.text.TextPaint(basePaint)
    /** 白天用的文字描边（白字 + 蓝色描边，参考车机字幕风格） */
    private val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeJoin = android.graphics.Paint.Join.ROUND
    }
    override fun onDraw(canvas: android.graphics.Canvas) {
        var text = text?.toString().orEmpty()
        if (text.isEmpty()) return
        basePaint.textSize = textSize; basePaint.typeface = typeface
        sungPaint.textSize = textSize; sungPaint.typeface = typeface
        // 超宽处理：阶梯错开那一行用省略号收尾（保持与上一行同字号），居中的主行仍自动缩字号
        val from = if (startAt.isNaN()) paddingLeft.toFloat() else startAt
        val maxW = (width - paddingRight - from).coerceAtLeast(1f)
        var tw = basePaint.measureText(text)
        if (tw > maxW && tw > 0) {
            if (startAt.isNaN()) {
                val shrunk = textSize * maxW / tw
                basePaint.textSize = shrunk; sungPaint.textSize = shrunk
                tw = basePaint.measureText(text)
            } else {
                ellipsizePaint.set(basePaint)
                text = android.text.TextUtils.ellipsize(
                    text, ellipsizePaint, maxW, android.text.TextUtils.TruncateAt.END).toString()
                tw = basePaint.measureText(text)
            }
        }
        val x = if (startAt.isNaN()) (width - tw) / 2f else from
        val fm = basePaint.fontMetrics
        val y = (height - (fm.descent - fm.ascent)) / 2f - fm.ascent
        if (!night) {
            // 白天分两段绘制：
            //   已唱段 = 蓝底 + 白边；未唱段 = 白底 + 黑边
            val sungW = x + tw * progress
            strokePaint.textSize = basePaint.textSize
            strokePaint.typeface = typeface
            strokePaint.strokeWidth = basePaint.textSize * 0.09f
            // 未唱段（裁剪到已唱进度之后）
            if (progress < 1f) {
                canvas.save()
                canvas.clipRect(sungW, 0f, x + tw, height.toFloat())
                strokePaint.color = 0xFF000000.toInt()
                canvas.drawText(text, x, y, strokePaint)
                basePaint.color = 0xFFFFFFFF.toInt()
                canvas.drawText(text, x, y, basePaint)
                canvas.restore()
            }
            // 已唱段
            if (progress > 0f) {
                canvas.save()
                canvas.clipRect(0f, 0f, sungW, height.toFloat())
                strokePaint.color = 0xFFFFFFFF.toInt()
                canvas.drawText(text, x, y, strokePaint)
                val sk = "d:$x,$tw,${basePaint.textSize}"
                if (sk != sungShaderKey) {
                    val colors = intArrayOf(0xFF2B5CFF.toInt(), 0xFF007FFF.toInt(), 0xFF00A8FF.toInt())
                    sungShader = android.graphics.LinearGradient(
                        x, 0f, x + tw, 0f, colors, null, android.graphics.Shader.TileMode.CLAMP)
                    sungShaderKey = sk
                }
                sungPaint.shader = sungShader
                canvas.drawText(text, x, y, sungPaint)
                canvas.restore()
            }
        } else {
            // 夜间：灰白未唱 + 金色扫光
            basePaint.color = 0xFF8FA3AD.toInt()
            canvas.drawText(text, x, y, basePaint)
            if (progress > 0f) {
                canvas.save()
                canvas.clipRect(0f, 0f, x + tw * progress, height.toFloat())
                val sk = "n:$x,$tw,${basePaint.textSize}"
                if (sk != sungShaderKey) {
                    val colors = intArrayOf(0xFFFFC400.toInt(), 0xFFFFF59D.toInt(), 0xFFFFAB00.toInt())
                    sungShader = android.graphics.LinearGradient(
                        x, 0f, x + tw, 0f, colors, null, android.graphics.Shader.TileMode.CLAMP)
                    sungShaderKey = sk
                }
                sungPaint.shader = sungShader
                canvas.drawText(text, x, y, sungPaint)
                canvas.restore()
            }
        }
    }
}
