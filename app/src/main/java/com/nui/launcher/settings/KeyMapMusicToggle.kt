package com.nui.launcher.settings

import android.content.Context
import android.util.Log
import com.nui.launcher.car.AudioSourceTracker
import com.nui.launcher.car.CarAudioSourceController
import com.nui.launcher.music.MusicHost
import com.nui.launcher.video.VideoHost

/**
 * 仅用于按键映射 ACTION_MUSIC_TOGGLE 的暂停/播放逻辑，不影响普通播放/暂停入口。
 *
 * 音频源不再在暂停瞬间读取/保存：由桌面音乐区的 AudioSourceTracker 持续记录当前车机音频源。
 * 暂停操作：暂停正在播放的视频/音乐 → 音频源切到空（LAS_UNKNOWN）。
 * 播放操作：读取 AudioSourceTracker 的记录 → 恢复该 LAS；若记录的是我的音乐（LAS_USB）则播放绑定音乐，
 *          其他音频源只恢复路由，不再触发音乐播放。
 */
object KeyMapMusicToggle {
    private const val TAG = "NUI.KeyMapToggle"

    private var pausedByKeyMap = false
    private var pausedVideo = false
    private var pausedMusic = false

    /** 供桌面音频源卡片同步播放/暂停按钮图标 */
    var onPausedChanged: ((Boolean) -> Unit)? = null

    fun isPaused(): Boolean = pausedByKeyMap

    /** 车机主音频源已真正切换：新音频源视为正在播放，清掉旧的暂停态 */
    fun onAudioSourceChanged(source: Int?) {
        if (!pausedByKeyMap) return
        pausedByKeyMap = false
        pausedVideo = false
        pausedMusic = false
        notifyPausedChanged()
    }

    private fun notifyPausedChanged() {
        onPausedChanged?.invoke(pausedByKeyMap)
    }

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
        // 音频区记录的车机音频源不是“我的音乐”：优先暂停/恢复该外部音频源，
        // 不被暂停态的音乐会话抢走“播放”动作。
        val source = AudioSourceTracker.current
        if (AudioSourceTracker.isExternal(source)) {
            pauseOperation(appCtx, music, video, videoActive = false)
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
        if (source == null || source == AudioSourceTracker.LAS_UNKNOWN) {
            // 没有可暂停的车机音频源（如模拟器）时保留原来的拉起/播放逻辑
            music?.onPlayPressed()
            return
        }
        pauseOperation(appCtx, music, video, videoActive = false)
    }

    private fun pauseOperation(
        ctx: Context,
        music: MusicHost?,
        video: VideoHost?,
        videoActive: Boolean,
    ) {
        pausedByKeyMap = true
        pausedVideo = false
        pausedMusic = false
        notifyPausedChanged()
        if (videoActive && video != null && video.isActive() && video.isPlayingForKeyMap()) {
            video.pause()
            pausedVideo = true
            Log.i(TAG, "暂停操作：暂停视频")
        } else if (music != null && music.pauseForKeyMap()) {
            pausedMusic = true
            Log.i(TAG, "暂停操作：暂停音乐")
        } else {
            Log.i(TAG, "暂停操作：无 NUI 媒体在播放")
        }
        val ok = CarAudioSourceController.silenceOutput(ctx)
        Log.i(TAG, "暂停操作：音频源切到空(LAS_UNKNOWN) ok=$ok")
    }

    private fun playOperation(ctx: Context, music: MusicHost?, video: VideoHost?) {
        // 读取桌面音乐区持续记录的当前音频源，而不是使用暂停瞬间的快照
        val source = AudioSourceTracker.current
        val wasVideo = pausedVideo
        val wasMusic = pausedMusic
        pausedByKeyMap = false
        pausedVideo = false
        pausedMusic = false
        notifyPausedChanged()

        val routeOk = source?.let { CarAudioSourceController.restorePausedSource(ctx, it) } ?: false
        Log.i(TAG, "播放操作：恢复音频源 LAS=${source ?: "unknown"} ok=$routeOk")

        if (wasVideo && video != null && video.isActive()) {
            if (!video.isPlayingForKeyMap()) video.play()
            Log.i(TAG, "播放操作：恢复视频播放")
            return
        }
        if (AudioSourceTracker.isMyMusic(source) || (source == null && wasMusic)) {
            Log.i(TAG, "播放操作：音频源为我的音乐，播放绑定音乐")
            music?.playBoundForKeyMap()
        } else {
            Log.i(TAG, "播放操作：音频源 LAS=${source ?: "unknown"} 不是我的音乐，不再触发音乐播放")
        }
    }
}
