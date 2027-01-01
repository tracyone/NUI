package com.nui.launcher.music

import android.app.Notification
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.nui.launcher.BuildConfig
import com.nui.launcher.car.AudioSourceTracker
import java.util.concurrent.ConcurrentHashMap

/**
 * 通知监听器：两个作用
 * 1. 满足 MediaSessionManager.getActiveSessions(componentName) 的权限要求（必须启用 NUI 通知监听）
 * 2. 解析酷我车机版等不通过 MediaSession 发送歌词/封面的 App，把通知里的 extras
 *    （android.title / android.text / android.bigPicture / android.mediaSession）
 *    通过本地广播回传给 MusicHost，作为 MediaSession 空数据时的兜底。
 */
/** 车机原厂 OSD 通知里的“正在播放”信息（QQ音乐/听伴/收音机/蓝牙音频） */
data class ExternalMediaSnapshot(
    val pkg: String,
    val rawSource: String,
    val title: String,
    val artist: String,
    val updatedAt: Long,
)

/** 保存各原厂音频 App 最近一次 OSD 通知信息，供音乐区在切源后立即展示 */
object ExternalMediaStore {
    const val QQ_MUSIC_PACKAGE = "com.humaxdigital.automotive.qqmusic"
    const val TINGBAN_PACKAGE = "com.humaxdigital.automotive.kaolafm"
    const val RADIO_PACKAGE = "com.humaxdigital.automotive.radio"
    const val BT_AUDIO_PACKAGE = "com.humaxdigital.automotive.btaudio"

    val OSD_PACKAGES = setOf(QQ_MUSIC_PACKAGE, TINGBAN_PACKAGE, RADIO_PACKAGE, BT_AUDIO_PACKAGE)

    private val snapshots = ConcurrentHashMap<String, ExternalMediaSnapshot>()

    fun isOsdPackage(pkg: String?): Boolean = pkg != null && pkg in OSD_PACKAGES

    /** 原厂通知标题里带的 App 名；收音机返回 null（由 AudioSourceTracker 提供 FM/AM 标签） */
    fun packageLabel(pkg: String?): String? = when (pkg) {
        QQ_MUSIC_PACKAGE -> "QQ音乐"
        TINGBAN_PACKAGE -> "听伴"
        BT_AUDIO_PACKAGE -> "蓝牙音乐"
        else -> null
    }

    fun update(pkg: String, rawSource: String, title: String, artist: String) {
        snapshots[pkg] = ExternalMediaSnapshot(
            pkg = pkg,
            rawSource = rawSource,
            title = title,
            artist = artist,
            updatedAt = SystemClock.elapsedRealtime(),
        )
    }

    /** 原厂播放信息通知被移除时清掉对应快照，避免之后切回该音源仍显示过期歌名/电台 */
    fun remove(pkg: String): Boolean = snapshots.remove(pkg) != null

    /** 通知监听重连时清空旧快照，再按系统当前通知重新解析，防止监听断开期间的通知残留 */
    fun clear() {
        snapshots.clear()
    }

    /** 当前 LAS 音频源对应的最近一条 OSD 信息；在线音乐按 LAST_MEDIA_MODE 区分 QQ/听伴 */
    fun snapshotFor(source: Int?, onlineMode: Int): ExternalMediaSnapshot? {
        val pkgs = when (source) {
            AudioSourceTracker.LAS_ONLINEMUSIC -> when (onlineMode) {
                AudioSourceTracker.ONLINE_MODE_QQ_MUSIC -> listOf(QQ_MUSIC_PACKAGE)
                AudioSourceTracker.ONLINE_MODE_TINGBAN -> listOf(TINGBAN_PACKAGE)
                // 在线 App 尚未识别时不能跨 QQ/听伴取快照，否则会显示另一个 App 的歌名和标签
                else -> emptyList()
            }
            AudioSourceTracker.LAS_RADIO_FM, AudioSourceTracker.LAS_RADIO_AM -> listOf(RADIO_PACKAGE)
            AudioSourceTracker.LAS_BT_AUDIO -> listOf(BT_AUDIO_PACKAGE)
            else -> emptyList()
        }
        return pkgs.mapNotNull { snapshots[it] }.maxByOrNull { it.updatedAt }
    }
}

@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
class MusicListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        // 通知监听重连后以系统当前通知为准：先清空旧快照，再补解析已有通知，避免残留过期信息
        ExternalMediaStore.clear()
        runCatching { activeNotifications?.forEach { onNotificationPosted(it) } }
        notifyExternalChanged(null)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        val notify = sbn.notification ?: return
        val extras: Bundle = notify.extras ?: return

        // 原厂 OSD 通知：QQ音乐/听伴/收音机/蓝牙音频。格式为
        // android.title=App名或频段、android.text=歌名/节目名/频率、android.subText=歌手/主播。
        if (ExternalMediaStore.isOsdPackage(pkg)) {
            handleExternalOsd(pkg, sbn.id, notify, extras)
            return
        }

        // 只处理已知音乐包名或带有 MediaSession token 的通知（即系统媒体 Style）
        val notMediaStyle = notify.extras?.run {
            getParcelableCompat<Any>("android.mediaSession") == null &&
            !containsKey("android.template") &&
            notify.actions == null
        } != false
        if (pkg !in KNOWN_MUSIC_PKGS && notMediaStyle) return

        val title = extras.getString(Notification.EXTRA_TITLE)?.toString()?.trim()
            ?: extras.getCharSequence("android.title")?.toString()?.trim()
        val artist = extras.getString(Notification.EXTRA_TEXT)?.toString()?.trim()
            ?: extras.getCharSequence("android.text")?.toString()?.trim()
        val bigText = extras.getCharSequence("android.bigText")?.toString()
        // 封面：API 23+ 通知 largeIcon 存的是 Icon 对象，需 loadDrawable 转 Bitmap；
        // 旧版或 fallback 从 extras 取 Bitmap，最后再试 bigPicture
        val cover = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                // 通知 largeIcon 存的是 Icon 对象（getLargeIcon() 在某些情况下返回 null，直接从 extras 取更可靠）
                val icon = notify.extras?.get(Notification.EXTRA_LARGE_ICON) as? Icon
                icon?.loadDrawable(this)?.toBitmap()
            } else null
        }.getOrNull() ?: runCatching {
            notify.extras?.getParcelableCompat<Bitmap>(Notification.EXTRA_LARGE_ICON)
        }.getOrNull() ?: runCatching {
            notify.extras?.getParcelableCompat<Bitmap>(Notification.EXTRA_PICTURE)
        }.getOrNull()

        // 歌词来源优先级：
        // 1) 通知 extras 里任何一段带时间戳的文本（不少车机版把歌词放自定义 key / bigText）
        // 2) 通知 RemoteViews 的歌词控件文本（酷我车机版桌面歌词就在里面，每次更新只给当前行）
        val candidate = findLrcInExtras(extras)
            ?: bigText?.takeIf { LRC_LIKE.containsMatchIn(it) }
            ?: remoteLyric(notify)
        if (candidate != null) {
            if (BuildConfig.DEBUG) Log.d(TAG, "通知取到歌词 ${candidate.length} 字（$pkg）")
        } else if (dumpedPkgs.add(pkg)) {
            // 每个包只打一次：拿到通知却找不到歌词时，把 extras 的 key 列出来，
            // 便于确认真实设备上 App 到底把歌词放在哪个字段（不刷屏）
            Log.d(TAG, "通知无歌词 pkg=$pkg keys=${extras.keySet().joinToString()}")
        }

        val i = Intent(ACTION_NOTIFY).apply {
            setPackage(packageName)
            putExtra(EXTRA_PKG, pkg)
            title?.let { putExtra(EXTRA_TITLE, it) }
            artist?.let { putExtra(EXTRA_ARTIST, it) }
            cover?.let { putExtra(EXTRA_COVER, it) }
            candidate?.let { putExtra(EXTRA_LYRIC, it) }
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(i)
    }

    /** 只认“正在播放信息”通知，过滤同 App 的警告/登录提示和一般 OSD */
    private fun isOsdMusicInfo(pkg: String, id: Int, notify: Notification?): Boolean = when (pkg) {
        ExternalMediaStore.QQ_MUSIC_PACKAGE,
        ExternalMediaStore.TINGBAN_PACKAGE -> id == 1000
        ExternalMediaStore.RADIO_PACKAGE -> id == 1001
        ExternalMediaStore.BT_AUDIO_PACKAGE ->
            id == 1 && notify?.category == Notification.CATEGORY_SERVICE
        else -> false
    }

    private fun handleExternalOsd(pkg: String, id: Int, notify: Notification, extras: Bundle) {
        if (!isOsdMusicInfo(pkg, id, notify)) return
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        if (rawTitle.isBlank() && text.isBlank()) return
        val contentTitle = text.ifBlank { rawTitle }
        // 收音机通知：title=FM1/FM2/AM，text=频率；把它作为副标题展示频段
        val artist = if (pkg == ExternalMediaStore.RADIO_PACKAGE) rawTitle else subText
        ExternalMediaStore.update(pkg, rawTitle, contentTitle, artist)
        if (BuildConfig.DEBUG) Log.d(TAG, "原厂OSD pkg=$pkg raw=$rawTitle title=$contentTitle artist=$artist")
        notifyExternalChanged(pkg, contentTitle, artist)
    }

    private fun notifyExternalChanged(pkg: String?, title: String? = null, artist: String? = null) {
        val i = Intent(ACTION_EXTERNAL_NOTIFY).apply {
            setPackage(packageName)
            pkg?.let { putExtra(EXTRA_PKG, it) }
            title?.let { putExtra(EXTRA_TITLE, it) }
            artist?.let { putExtra(EXTRA_ARTIST, it) }
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(i)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        if (!ExternalMediaStore.isOsdPackage(pkg)) return
        if (!isOsdMusicInfo(pkg, sbn.id, sbn.notification)) return
        // 同 id 通知被替换时系统也可能回调 removed；只要当前仍存在同包同 id 通知就不清快照
        val stillActive = runCatching {
            activeNotifications?.any { it.packageName == pkg && it.id == sbn.id } == true
        }.getOrDefault(false)
        if (stillActive) return
        if (ExternalMediaStore.remove(pkg)) notifyExternalChanged(pkg)
    }

    /** 在 extras 里扫一遍，找带 LRC 时间戳的文本（App 可能放在自定义 key 里） */
    private fun findLrcInExtras(extras: Bundle): String? {
        for (key in extras.keySet()) {
            val v = extras.get(key) ?: continue
            val text = when (v) {
                is CharSequence -> v.toString()
                is Array<*> -> v.joinToString("\n") { it?.toString() ?: "" }
                else -> null
            } ?: continue
            if (text.length >= 40 && LRC_LIKE.containsMatchIn(text)) return text
        }
        return null
    }

    /** 解析通知的 RemoteViews（contentView / bigContentView），把里面 TextView 的文本收出来。
     *  同包 2 秒内只解析一次：通知可能每秒刷新，反复 inflate 会白烧 CPU。 */
    private fun remoteLyric(notify: Notification): String? {
        val pkg = notify.toString()
        val now = SystemClock.elapsedRealtime()
        if (now - lastRemoteParseAt < REMOTE_PARSE_INTERVAL_MS) return null
        lastRemoteParseAt = now
        val rvs = mutableListOf<RemoteViews>()
        notify.contentView?.let { rvs.add(it) }
        runCatching {
            // bigContentView 是 @hide 字段，公开 API 拿不到
            Notification::class.java.getField("bigContentView").get(notify)?.let {
                (it as? RemoteViews)?.let { rv -> rvs.add(rv) }
            }
        }
        val texts = mutableListOf<String>()
        for (rv in rvs) {
            runCatching {
                val root = rv.apply(this, FrameLayout(this))
                collectTexts(root, texts)
            }
        }
        val joined = texts.joinToString("\n").trim()
        return if (joined.length >= 20 && LRC_LIKE.containsMatchIn(joined)) joined else null
    }

    private fun collectTexts(v: View, out: MutableList<String>) {
        if (v is TextView) {
            v.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) collectTexts(v.getChildAt(i), out)
    }

    companion object {
        private const val TAG = "NUI.MusicListener"
        private const val REMOTE_PARSE_INTERVAL_MS = 2000L

        @Volatile
        private var lastRemoteParseAt = 0L

        /** 已经打过"通知无歌词"诊断日志的包名（每包只打一次） */
        private val dumpedPkgs = mutableSetOf<String>()

        const val ACTION_NOTIFY = "nui.music.NOTIFICATION_UPDATE"
        const val ACTION_EXTERNAL_NOTIFY = "nui.music.EXTERNAL_NOTIFICATION_UPDATE"
        const val EXTRA_PKG = "pkg"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ARTIST = "artist"
        const val EXTRA_COVER = "cover"
        const val EXTRA_LYRIC = "lyric"
        private val LRC_LIKE = Regex("""\[\d{1,2}:\d{2}""")
        // 已知会塞歌词到通知 bigText / 不用 MediaSession 发歌词的 App
        val KNOWN_MUSIC_PKGS = setOf(
            "cn.kuwo.kwmusiccar", "cn.kuwo.player",
            "com.kugou.android", "com.kugou.android.car",
            "com.netease.cloudmusic", "com.netease.cloudmusic.car",
            "com.tencent.qqmusic", "com.tencent.qqmusiccar",
            "com.android.mediacenter",
            "com.luna.music", "com.luna.music.car",
        )
        private inline fun <reified T> Bundle.getParcelableCompat(key: String): T? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                getParcelable(key, T::class.java)
            else
                @Suppress("DEPRECATION") get(key) as? T
    }
}

/** Drawable 转 Bitmap（用于通知 Icon.loadDrawable 后的封面提取） */
private fun Drawable.toBitmap(): Bitmap {
    if (intrinsicWidth <= 0 || intrinsicHeight <= 0) {
        return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }
    val bmp = Bitmap.createBitmap(intrinsicWidth, intrinsicHeight, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    setBounds(0, 0, canvas.width, canvas.height)
    draw(canvas)
    return bmp
}
