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
 * 暂停操作：暂停正在播放的视频/音乐；若当前是原厂在线音乐（QQ音乐/听伴），先通过其 DuerOSReceiver
 *          发送真正的 PAUSE 命令，再把输出路由切到空（LAS_UNKNOWN）。
 * 播放操作：读取 AudioSourceTracker 的记录 → 恢复该 LAS；原厂在线音乐再补发 PLAY 恢复播放；
 *          若记录的是我的音乐（LAS_USB）则播放绑定音乐，其他音频源不触发绑定音乐。
 */
object KeyMapMusicToggle {
    private const val TAG = "NUI.KeyMapToggle"

    private var pausedByKeyMap = false
    private var pausedVideo = false
    private var pausedMusic = false

    /** 命令代次：快速暂停/播放或音源切换时丢弃过期的“切空”动作 */
    private var commandGeneration = 0

    /** 供桌面音频源卡片同步播放/暂停按钮图标 */
    var onPausedChanged: ((Boolean) -> Unit)? = null

    fun isPaused(): Boolean = pausedByKeyMap

    /** 车机主音频源已真正切换：新音频源视为正在播放，清掉旧的暂停态 */
    fun onAudioSourceChanged(source: Int?) {
        commandGeneration++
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
        val source = AudioSourceTracker.current
        val onlineMode = AudioSourceTracker.onlineMode
        val gen = ++commandGeneration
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
        if (source == AudioSourceTracker.LAS_ONLINEMUSIC &&
            CarAudioSourceController.canControlOnlineMusic(onlineMode)
        ) {
            // 先让原厂在线音乐 App 真正暂停（DuerOSReceiver），等它处理完再切空输出路由
            val sent = CarAudioSourceController.sendOnlineMusicCommand(
                ctx, onlineMode, "PAUSE", ordered = true
            ) {
                if (gen != commandGeneration) {
                    Log.i(TAG, "暂停操作：忽略过期的切空回调")
                    return@sendOnlineMusicCommand
                }
                val ok = CarAudioSourceController.silenceOutput(ctx)
                Log.i(TAG, "暂停操作：在线音乐已暂停，音频源切到空 ok=$ok")
            }
            if (!sent) {
                val ok = CarAudioSourceController.silenceOutput(ctx)
                Log.i(TAG, "暂停操作：在线音乐暂停命令发送失败，直接切空 ok=$ok")
            }
        } else {
            val ok = CarAudioSourceController.silenceOutput(ctx)
            Log.i(TAG, "暂停操作：音频源切到空(LAS_UNKNOWN) ok=$ok")
        }
    }

    private fun playOperation(ctx: Context, music: MusicHost?, video: VideoHost?) {
        // 读取桌面音乐区持续记录的当前音频源，而不是使用暂停瞬间的快照
        val source = AudioSourceTracker.current
        val onlineMode = AudioSourceTracker.onlineMode
        val wasVideo = pausedVideo
        val wasMusic = pausedMusic
        ++commandGeneration // 取消尚未执行的暂停切空回调
        pausedByKeyMap = false
        pausedVideo = false
        pausedMusic = false
        notifyPausedChanged()

        val routeOk = source?.let { CarAudioSourceController.restorePausedSource(ctx, it) } ?: false
        Log.i(TAG, "播放操作：恢复音频源 LAS=${source ?: "unknown"} ok=$routeOk")
        if (source == AudioSourceTracker.LAS_ONLINEMUSIC &&
            CarAudioSourceController.canControlOnlineMusic(onlineMode)
        ) {
            val sent = CarAudioSourceController.sendOnlineMusicCommand(ctx, onlineMode, "PLAY")
            Log.i(TAG, "播放操作：恢复在线音乐播放 onlineMode=$onlineMode sent=$sent")
        }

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
