package com.nui.launcher.car

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.nui.launcher.music.MusicHost
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CarPlay 界面进出时切换车机音频源：
 *  - CarPlay 前台：音频路由切到 LAS_CARLIFE_MEDIA (8)
 *  - CarPlay 退出：给「我的音乐」发原厂 MODE_CHANGE 广播（同时把路由切到 LAS_USB=3 兜底）
 *
 * 原厂 MyMusic 的 ACTION_MODE_CHANGE_MY_MUSIC 未列入 protected-broadcast，显式广播即可送达；
 * 它会请求 LAS_USB 音频焦点、把 LAST_MEDIA_MODE 设为 6，并恢复/开始我的音乐播放。
 */
object CarAudioSourceController {
    private const val TAG = "NUI.AudioSource"

    private const val MY_MUSIC_PACKAGE = "com.humaxdigital.media.mymusic"
    private const val MY_MUSIC_RECEIVER = "com.humaxdigital.usbmedia.VRReceiver"
    private const val ACTION_MODE_CHANGE_MY_MUSIC =
        "com.humaxdigital.automotive.ACTION_MODE_CHANGE_MY_MUSIC"

    /** 原厂在线音乐 App（QQ音乐/听伴）的 DuerOS 控制广播接收器 */
    private const val QQ_MUSIC_PACKAGE = AudioSourceTracker.BUILTIN_QQ_MUSIC_PACKAGE
    private const val QQ_MUSIC_DUER_RECEIVER =
        "com.humaxdigital.automotive.qqmusic.receiver.DuerOSReceiver"
    private const val TINGBAN_PACKAGE = "com.humaxdigital.automotive.kaolafm"
    private const val TINGBAN_DUER_RECEIVER =
        "com.humaxdigital.automotive.kaolafm.receiver.DuerOSReceiver"

    const val LAS_UNKNOWN = 0
    const val LAS_USB = 3
    private const val LAS_CARLIFE_MEDIA = 8

    /** 串行执行，避免快速进出 CarPlay 时音频路由和广播乱序 */
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nui-audio-source").apply { isDaemon = true }
    }

    /** NUI 进程内首次播放音乐前只检查一次音频源 */
    private val firstPlaySourceChecked = AtomicBoolean(false)

    fun onCarPlayForegroundChanged(ctx: Context, foreground: Boolean) {
        val appCtx = ctx.applicationContext
        executor.execute {
            if (CarPlaySession.isForeground != foreground) return@execute
            if (foreground) switchToCarPlay(appCtx) else switchToMyMusic(appCtx, "CarPlay 退出")
        }
    }

    /**
     * NUI 尝试播放绑定音乐前检查/切换音频源：
     * - 绑定车机自带 QQ 音乐时，目标源是在线音乐 QQ（LAS=4 + LAST_MEDIA_MODE=10），每次检查确保切过去；
     * - 其他绑定 App：当前不是我的音乐（LAS_USB=3）则切换过去，整个进程只执行一次。
     */
    @Synchronized
    fun ensureMyMusicSourceOnFirstPlay(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (MusicHost.isBuiltInQqBound(appCtx)) {
            // 只先切路由；真正拉起/播放时由 launchPreferredApp 发 PLAY，避免重复指令
            ensureBuiltInQqMusicSourceNow(appCtx, "首次播放音乐", sendPlay = false)
            return
        }
        if (!firstPlaySourceChecked.compareAndSet(false, true)) return
        val current = CarProps.getAudioSource(appCtx)
        if (current == LAS_USB) {
            Log.i(TAG, "首次播放音乐：当前已是我的音乐 LAS=$current")
            return
        }
        Log.i(TAG, "首次播放音乐：当前音频源 LAS=${current ?: "unknown"} 不是我的音乐，切换")
        switchToMyMusic(appCtx, "首次播放音乐")
    }

    /** 绑定自带 QQ 音乐时，主动确保车机音频源切到 QQ 音乐（异步执行） */
    fun ensureBuiltInQqMusicSource(ctx: Context, reason: String) {
        val appCtx = ctx.applicationContext
        if (!MusicHost.isBuiltInQqBound(appCtx)) return
        executor.execute { ensureBuiltInQqMusicSourceNow(appCtx, reason, sendPlay = true) }
    }

    /**
     * 绑定自带 QQ 音乐时发送播放控制指令（PRE/NEXT/PLAY/PAUSE）。
     * 若当前不在 QQ 音频源，先切到 QQ 音频源再发指令。
     */
    fun sendBuiltInQqCommand(ctx: Context, command: String) {
        val appCtx = ctx.applicationContext
        if (!MusicHost.isBuiltInQqBound(appCtx)) return
        executor.execute {
            val current = CarProps.getAudioSource(appCtx)
            val mode = runCatching {
                Settings.Global.getInt(appCtx.contentResolver, LAST_MEDIA_MODE_KEY, -1)
            }.getOrDefault(-1)
            val alreadyOnQq = current == AudioSourceTracker.LAS_ONLINEMUSIC &&
                mode == AudioSourceTracker.ONLINE_MODE_QQ_MUSIC
            if (!alreadyOnQq) {
                switchToBuiltInQqMusic(appCtx, "绑定 QQ 音乐指令 $command", sendPlay = false)
            }
            val sent = sendOnlineMusicCommand(
                appCtx, AudioSourceTracker.ONLINE_MODE_QQ_MUSIC, command
            )
            Log.i(TAG, "绑定 QQ 音乐指令 $command：已切到QQ=$alreadyOnQq 发送=$sent")
        }
    }

    /**
     * 语音点歌等场景：主动切一次到「我的音乐」音频源（即使当前已是我的音乐也会发一次，
     * 用于对抗车机自带语音助手同时拉起自带 QQ 音乐抢占音频源）。
     */
    /**
     * 语音点歌会自行在延迟后主动切音频源，先接管“首次播放前检查”，
     * 避免酷我搜索刚起播时这里抢先切一次，随后又被自带 QQ 音乐抢回去。
     */
    fun suppressFirstPlayCheck() {
        firstPlaySourceChecked.set(true)
    }

    fun forceSwitchToMyMusic(ctx: Context, reason: String, onDone: (() -> Unit)? = null) {
        // 已主动切过，后续“首次播放前检查”不再重复切换
        firstPlaySourceChecked.set(true)
        val appCtx = ctx.applicationContext
        executor.execute {
            switchToMyMusic(appCtx, reason)
            if (onDone != null) Handler(Looper.getMainLooper()).post(onDone)
        }
    }

    /**
     * 绑定车机自带 QQ 音乐时的音频源切换：
     * 1. 发 QQ DuerOSReceiver 的 PLAY 指令启动/恢复 QQ 音乐；
     * 2. 尝试写入 LAST_MEDIA_MODE=10（无权限则忽略，QQ 播放时系统会自行更新）；
     * 3. 将输出路由切到在线音乐 LAS=4。
     */
    private fun switchToBuiltInQqMusic(ctx: Context, reason: String, sendPlay: Boolean = true) {
        val playSent = if (sendPlay) {
            sendOnlineMusicCommand(ctx, AudioSourceTracker.ONLINE_MODE_QQ_MUSIC, "PLAY")
        } else {
            false
        }
        val modeOk = runCatching {
            Settings.Global.putInt(
                ctx.contentResolver,
                LAST_MEDIA_MODE_KEY,
                AudioSourceTracker.ONLINE_MODE_QQ_MUSIC
            )
            true
        }.getOrDefault(false)
        val routeOk = CarProps.setAudioSource(ctx, AudioSourceTracker.LAS_ONLINEMUSIC)
        Log.i(
            TAG,
            "$reason：切换音频源到车机自带 QQ 音乐 " +
                "playCmd=$playSent modeOk=$modeOk routeOk=$routeOk"
        )
    }

    private fun ensureBuiltInQqMusicSourceNow(ctx: Context, reason: String, sendPlay: Boolean) {
        val current = CarProps.getAudioSource(ctx)
        val mode = runCatching {
            Settings.Global.getInt(ctx.contentResolver, LAST_MEDIA_MODE_KEY, -1)
        }.getOrDefault(-1)
        if (current == AudioSourceTracker.LAS_ONLINEMUSIC &&
            mode == AudioSourceTracker.ONLINE_MODE_QQ_MUSIC
        ) {
            if (!sendPlay) {
                Log.i(TAG, "$reason：当前已是车机自带 QQ 音乐音频源")
                return
            }
            val playSent = sendOnlineMusicCommand(
                ctx, AudioSourceTracker.ONLINE_MODE_QQ_MUSIC, "PLAY"
            )
            Log.i(TAG, "$reason：当前已是车机自带 QQ 音乐音频源，发送 PLAY playCmd=$playSent")
            return
        }
        switchToBuiltInQqMusic(ctx, reason, sendPlay)
    }

    /**
     * 按键映射暂停/播放专用：关闭所有音频源。
     * 原厂 CarAudioServiceEx.setCurrentAudioMode(0) -> selectOutputSource=LAS_UNKNOWN；
     * 原厂无有效主音源启动时同样调用 setCurrentAudioMode(0)。
     * HAL audio.primary.tcc803x.so 对 selectOutputSource=LAS_UNKNOWN 会走 releaseOutputSource。
     */
    fun silenceOutput(ctx: Context): Boolean {
        val ok = CarProps.setAudioSource(ctx, LAS_UNKNOWN)
        Log.i(TAG, "关闭音频源：LAS_UNKNOWN($LAS_UNKNOWN) ok=$ok")
        return ok
    }

    /** 当前在线音乐模式是否支持通过原厂 DuerOSReceiver 广播直接播放/暂停 */
    fun canControlOnlineMusic(onlineMode: Int): Boolean =
        onlineMode == AudioSourceTracker.ONLINE_MODE_QQ_MUSIC ||
            onlineMode == AudioSourceTracker.ONLINE_MODE_TINGBAN

    /**
     * 直接控制原厂在线音乐 App（QQ音乐/听伴）播放或暂停。
     *
     * 原厂这两个 App 没有实现 MediaSession/MediaBrowser，也不处理系统的播放暂停媒体键，
     * 但都导出 DuerOSReceiver 并读取 extra `action`（PLAY/PAUSE）；`change_option=false`
     * 避免把 App 拉到前台，`no_osd=true` 关闭车机 OSD 提示。
     * ordered=true 时等接收器处理完再回调 onDelivered，便于暂停后再切空 LAS，
     * 防止 App 请求音频焦点把输出路由又切回在线音乐。
     */
    fun sendOnlineMusicCommand(
        ctx: Context,
        onlineMode: Int,
        command: String,
        ordered: Boolean = false,
        onDelivered: (() -> Unit)? = null,
    ): Boolean {
        val target = when (onlineMode) {
            AudioSourceTracker.ONLINE_MODE_QQ_MUSIC -> QQ_MUSIC_PACKAGE to QQ_MUSIC_DUER_RECEIVER
            AudioSourceTracker.ONLINE_MODE_TINGBAN -> TINGBAN_PACKAGE to TINGBAN_DUER_RECEIVER
            else -> return false
        }
        val intent = Intent("com.humaxdigital.automotive.action.DUEROS_MEDIA_COMMAND").apply {
            component = ComponentName(target.first, target.second)
            putExtra("action", command)
            putExtra("change_option", false)
            if (command == "PAUSE") putExtra("no_osd", true)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        return runCatching {
            if (ordered && onDelivered != null) {
                ctx.sendOrderedBroadcast(intent, null, object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, i: Intent?) {
                        onDelivered()
                    }
                }, null, 0, null, null)
            } else {
                ctx.sendBroadcast(intent)
            }
            Log.i(TAG, "发送 ${target.first} 控制命令 $command ordered=$ordered")
            true
        }.getOrElse { t ->
            Log.w(TAG, "发送 ${target.first} 控制命令 $command 失败：${t.message}")
            false
        }
    }

    /** 原厂 AUDIO_MUTE_ID_AV，Power 键关闭音频使用的静音位 */
    private const val MUTE_ID_AV = 1
    private const val LAST_MEDIA_MODE_KEY = "android.extension.car.LAST_MEDIA_MODE"

    /**
     * 按键映射非“我的音乐”音源暂停/播放专用：复刻原厂 Power 键的关闭音频处理。
     * CarAudioServiceEx 收到 setAudioMute(1, 1, 0) 后标记 AV 静音位和媒体路径，
     * 并执行 AudioSystem.setMasterMute(true)，不会改变当前音频源。
     */
    fun setPowerKeyAudioMuted(ctx: Context, muted: Boolean): Boolean {
        val ok = CarProps.setAudioMute(ctx, MUTE_ID_AV, if (muted) 1 else 0, 0)
        Log.i(TAG, "Power 键音频处理：AV mute=${if (muted) 1 else 0} ok=$ok")
        return ok
    }

    /** 当前 AV 静音位是否已置位；读不到返回 null */
    fun isPowerKeyAudioMuted(ctx: Context): Boolean? =
        CarProps.getAudioMuteStatus(ctx, MUTE_ID_AV)

    /** 按键映射暂停/播放专用：恢复到暂停前记录的 LAS 音频源 */
    fun restorePausedSource(ctx: Context, las: Int): Boolean {
        val ok = CarProps.setAudioSource(ctx, las)
        Log.i(TAG, "恢复音频源 LAS=$las ok=$ok")
        return ok
    }

    @Synchronized
    private fun switchToCarPlay(ctx: Context) {
        val ok = CarProps.setAudioSource(ctx, LAS_CARLIFE_MEDIA)
        Log.i(TAG, "CarPlay 前台：切换音频源到 LAS_CARLIFE_MEDIA($LAS_CARLIFE_MEDIA) ok=$ok")
    }

    @Synchronized
    private fun switchToMyMusic(ctx: Context, reason: String) {
        if (MusicHost.isBuiltInQqBound(ctx)) {
            switchToBuiltInQqMusic(ctx, reason)
            return
        }
        val intent = Intent(ACTION_MODE_CHANGE_MY_MUSIC).apply {
            component = ComponentName(MY_MUSIC_PACKAGE, MY_MUSIC_RECEIVER)
            putExtra("change_option", false)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        val sent = runCatching { ctx.sendBroadcast(intent); true }.getOrElse { t ->
            Log.w(TAG, "$reason：发送我的音乐 MODE_CHANGE 失败：${t.message}")
            false
        }
        val routeOk = CarProps.setAudioSource(ctx, LAS_USB)
        Log.i(
            TAG,
            "$reason：切换音频源到我的音乐 broadcast=$sent routeOk=$routeOk " +
                "currentLas=${CarProps.getAudioSource(ctx)}"
        )
    }
}