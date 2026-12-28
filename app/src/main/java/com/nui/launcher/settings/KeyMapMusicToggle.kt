package com.nui.launcher.settings

import android.content.Context
import android.util.Log
import com.nui.launcher.car.CarAudioSourceController
import com.nui.launcher.car.CarProps
import com.nui.launcher.music.MusicHost
import com.nui.launcher.video.VideoHost

/**
 * 仅用于按键映射 ACTION_MUSIC_TOGGLE 的暂停/播放逻辑，不影响普通播放/暂停入口。
 *
 * 暂停操作：记录当前车机音频源 LAS → 暂停正在播放的视频/音乐 → 音频源切到空（LAS_UNKNOWN）。
 * 播放操作：切回暂停时记录的 LAS；若记录的是我的音乐（LAS_USB）则播放绑定音乐，
 *          其他音频源只恢复路由，不再触发音乐播放。
 */
object KeyMapMusicToggle {
    private const val TAG = "NUI.KeyMapToggle"

    private var pausedByKeyMap = false
    private var pausedSource: Int? = null
    private var pausedVideo = false
    private var pausedMusic = false

    fun toggle(context: Context, music: MusicHost?, video: VideoHost?) {
        val appCtx = context.applicationContext
        if (pausedByKeyMap) {
            playOperation(appCtx, music, video)
            return
        }
        // 视频活跃时保持原来的优先级：正在播放则“暂停”，已暂停则继续播放
        if (video != null && video.isActive()) {
            if (video.isPlayingForKeyMap()) {
                pauseOperation(appCtx, music, video, videoActive = true)
            } else {
                video.togglePlay()
            }
            return
        }
        if (music != null && music.isPlayingForKeyMap()) {
            pauseOperation(appCtx, music, video, videoActive = false)
            return
        }
        if (music != null && music.hasSessionForKeyMap()) {
            // 普通暂停态：仍按原逻辑恢复播放，不进入音频源暂停切换
            music.onPlayPressed()
            return
        }
        val source = readCurrentSource(appCtx)
        if (source == null || source == 0) {
            // 没有可暂停的车机音频源（如模拟器）时保留原来的拉起/播放逻辑
            music?.onPlayPressed()
            return
        }
        pauseOperation(appCtx, music, video, videoActive = false, knownSource = source)
    }

    private fun pauseOperation(
        ctx: Context,
        music: MusicHost?,
        video: VideoHost?,
        videoActive: Boolean,
        knownSource: Int? = null,
    ) {
        val source = knownSource ?: readCurrentSource(ctx)
        pausedByKeyMap = true
        pausedSource = source
        pausedVideo = false
        pausedMusic = false
        if (videoActive && video != null && video.isActive() && video.isPlayingForKeyMap()) {
            video.pause()
            pausedVideo = true
            Log.i(TAG, "暂停操作：暂停视频，记录音频源 LAS=${source ?: "unknown"}")
        } else if (music != null && music.pauseForKeyMap()) {
            pausedMusic = true
            Log.i(TAG, "暂停操作：暂停音乐，记录音频源 LAS=${source ?: "unknown"}")
        } else {
            Log.i(TAG, "暂停操作：无 NUI 媒体在播放，记录音频源 LAS=${source ?: "unknown"}")
        }
        val ok = CarAudioSourceController.silenceOutput(ctx)
        Log.i(TAG, "暂停操作：音频源切到空(LAS_UNKNOWN) ok=$ok")
    }

    private fun playOperation(ctx: Context, music: MusicHost?, video: VideoHost?) {
        val source = pausedSource
        val wasVideo = pausedVideo
        val wasMusic = pausedMusic
        pausedByKeyMap = false
        pausedSource = null
        pausedVideo = false
        pausedMusic = false

        val routeOk = source?.let { CarAudioSourceController.restorePausedSource(ctx, it) } ?: false
        Log.i(TAG, "播放操作：恢复音频源 LAS=${source ?: "unknown"} ok=$routeOk")

        if (wasVideo && video != null && video.isActive()) {
            if (!video.isPlayingForKeyMap()) video.play()
            Log.i(TAG, "播放操作：恢复视频播放")
            return
        }
        if (source == CarAudioSourceController.LAS_USB || (source == null && wasMusic)) {
            Log.i(TAG, "播放操作：音频源为我的音乐，播放绑定音乐")
            music?.playBoundForKeyMap()
        } else {
            Log.i(TAG, "播放操作：音频源 LAS=${source ?: "unknown"} 不是我的音乐，不再触发音乐播放")
        }
    }

    private fun readCurrentSource(ctx: Context): Int? =
        runCatching { CarProps.getAudioSource(ctx) }
            .onFailure { Log.w(TAG, "读取当前音频源失败：${it.message}") }
            .getOrNull()
}