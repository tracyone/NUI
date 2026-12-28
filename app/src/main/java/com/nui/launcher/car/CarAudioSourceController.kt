package com.nui.launcher.car

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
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
     * NUI 第一次尝试播放音乐：检查当前音频通道，不是我的音乐（LAS_USB=3）则切换过去。
     * 整个进程只执行一次，后续播放不再重复查询/切换。
     */
    @Synchronized
    fun ensureMyMusicSourceOnFirstPlay(ctx: Context) {
        if (!firstPlaySourceChecked.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        val current = CarProps.getAudioSource(appCtx)
        if (current == LAS_USB) {
            Log.i(TAG, "首次播放音乐：当前已是我的音乐 LAS=$current")
            return
        }
        Log.i(TAG, "首次播放音乐：当前音频源 LAS=${current ?: "unknown"} 不是我的音乐，切换")
        switchToMyMusic(appCtx, "首次播放音乐")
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

    fun forceSwitchToMyMusic(ctx: Context, reason: String) {
        // 已主动切过，后续“首次播放前检查”不再重复切换
        firstPlaySourceChecked.set(true)
        val appCtx = ctx.applicationContext
        executor.execute { switchToMyMusic(appCtx, reason) }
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