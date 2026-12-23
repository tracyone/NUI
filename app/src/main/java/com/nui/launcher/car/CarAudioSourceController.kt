package com.nui.launcher.car

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.Executors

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

    private const val LAS_USB = 3
    private const val LAS_CARLIFE_MEDIA = 8

    /** 串行执行，避免快速进出 CarPlay 时音频路由和广播乱序 */
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nui-audio-source").apply { isDaemon = true }
    }

    fun onCarPlayForegroundChanged(ctx: Context, foreground: Boolean) {
        val appCtx = ctx.applicationContext
        executor.execute {
            if (CarPlaySession.isForeground != foreground) return@execute
            if (foreground) switchToCarPlay(appCtx) else switchToMyMusic(appCtx)
        }
    }

    private fun switchToCarPlay(ctx: Context) {
        val ok = CarProps.setAudioSource(ctx, LAS_CARLIFE_MEDIA)
        Log.i(TAG, "CarPlay 前台：切换音频源到 LAS_CARLIFE_MEDIA($LAS_CARLIFE_MEDIA) ok=$ok")
    }

    private fun switchToMyMusic(ctx: Context) {
        val intent = Intent(ACTION_MODE_CHANGE_MY_MUSIC).apply {
            component = ComponentName(MY_MUSIC_PACKAGE, MY_MUSIC_RECEIVER)
            putExtra("change_option", false)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        val sent = runCatching { ctx.sendBroadcast(intent); true }.getOrElse { t ->
            Log.w(TAG, "CarPlay 退出：发送我的音乐 MODE_CHANGE 失败：${t.message}")
            false
        }
        val routeOk = CarProps.setAudioSource(ctx, LAS_USB)
        Log.i(
            TAG,
            "CarPlay 退出：切换音频源到我的音乐 broadcast=$sent routeOk=$routeOk " +
                "currentLas=${CarProps.getAudioSource(ctx)}"
        )
    }
}