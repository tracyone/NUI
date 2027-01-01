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
 * 音频源由桌面音乐区的 AudioSourceTracker 持续记录，暂停瞬间再保存一份快照。
 * 非“我的音乐”音频源：
 *   暂停：记录当前音频源 → 执行原厂 Power 键关闭音频的处理（AV 静音，不改音频源）
 *   播放：恢复暂停前记录的音频源 → 取消 Power 键音频静音
 * “我的音乐”（LAS_USB）逻辑保持不变：
 *   暂停：暂停绑定音乐并把输出路由切到空（LAS_UNKNOWN）
 *   播放：恢复 LAS_USB 并播放绑定音乐
 */
object KeyMapMusicToggle {
    private const val TAG = "NUI.KeyMapToggle"

    private var pausedByKeyMap = false
    private var pausedVideo = false
    private var pausedMusic = false

    /** 暂停瞬间记录的车机音频源 LAS */
    private var pausedSource: Int? = null

    /** 本次暂停是否针对非“我的音乐”的外部音源（外部音源用 Power AV 静音暂停） */
    private var pausedExternal = false

    /** 供桌面音频源卡片同步播放/暂停按钮图标 */
    var onPausedChanged: ((Boolean) -> Unit)? = null

    fun isPaused(): Boolean = pausedByKeyMap

    /** 车机主音频源已真正切换：新音频源视为正在播放，清掉旧的暂停态 */
    fun onAudioSourceChanged(ctx: Context, source: Int?) {
        if (!pausedByKeyMap) return
        if (pausedExternal) {
            val ok = CarAudioSourceController.setPowerKeyAudioMuted(ctx.applicationContext, false)
            Log.i(TAG, "音频源已切换：取消按键映射设置的 Power 静音 ok=$ok")
        }
        pausedByKeyMap = false
        pausedVideo = false
        pausedMusic = false
        pausedExternal = false
        pausedSource = null
        notifyPausedChanged()
    }

    private fun notifyPausedChanged() {
        onPausedChanged?.invoke(pausedByKeyMap)
    }

    /**
     * 手动点击“我的音乐”播放按钮时调用：若之前是按键映射暂停了“我的音乐”
     * （音频源被切到 LAS_UNKNOWN），先把音频源恢复回来并清掉按键映射暂停态。
     * 普通手动暂停/播放路径不改变音频源，这里仅在按键映射暂停态下做补偿。
     */
    fun onMyMusicManualPlay(ctx: Context) {
        if (pausedExternal) return
        val appCtx = ctx.applicationContext
        if (CarAudioSourceController.isPowerKeyAudioMuted(appCtx) == true) {
            val unmuteOk = CarAudioSourceController.setPowerKeyAudioMuted(appCtx, false)
            Log.i(TAG, "手动播放我的音乐：取消残留 Power 键静音 ok=$unmuteOk")
        }
        if (!pausedByKeyMap) return
        val source = pausedSource
            ?.takeIf { it != AudioSourceTracker.LAS_UNKNOWN }
            ?: AudioSourceTracker.current
                ?.takeIf { it != AudioSourceTracker.LAS_UNKNOWN }
            ?: AudioSourceTracker.LAS_USB
        val ok = CarAudioSourceController.restorePausedSource(ctx.applicationContext, source)
        Log.i(TAG, "手动播放我的音乐：恢复按键映射暂停前的音频源 LAS=$source ok=$ok")
        pausedByKeyMap = false
        pausedVideo = false
        pausedMusic = false
        pausedExternal = false
        pausedSource = null
        notifyPausedChanged()
    }

    /**
     * 绑定音乐在任何入口（上下首、语音点歌、App 自身恢复等）进入播放态时兜底：
     * 如果此前是按键映射把“我的音乐”暂停并切到了 LAS_UNKNOWN，这里恢复音频源并清掉暂停态，
     * 避免按键映射状态残留导致下一次按键变成“播放”而不是“暂停”。
     */
    fun onMyMusicPlaybackStarted(ctx: Context) {
        if (!pausedByKeyMap || pausedExternal) return
        val appCtx = ctx.applicationContext
        val source = pausedSource
            ?.takeIf { it != AudioSourceTracker.LAS_UNKNOWN }
            ?: AudioSourceTracker.current
                ?.takeIf { it != AudioSourceTracker.LAS_UNKNOWN }
            ?: AudioSourceTracker.LAS_USB
        val ok = CarAudioSourceController.restorePausedSource(appCtx, source)
        Log.i(TAG, "我的音乐进入播放态：恢复按键映射暂停前的音频源 LAS=$source ok=$ok")
        pausedByKeyMap = false
        pausedVideo = false
        pausedMusic = false
        pausedExternal = false
        pausedSource = null
        notifyPausedChanged()
    }

    /**
     * 按键上下首：从任意音频源切到“我的音乐”播放。
     * 若当前是非我的音乐，清掉按键映射外部暂停态并主动切到 LAS_USB，等切源完成后再取消
     * Power AV 静音；若当前已在我的音乐但被按键映射暂停（LAS_UNKNOWN），先恢复音频源。
     */
    fun prepareMyMusicForKeyMap(ctx: Context, reason: String) {
        val appCtx = ctx.applicationContext
        val source = AudioSourceTracker.current
        if (!AudioSourceTracker.isExternal(source)) {
            onMyMusicManualPlay(appCtx)
            return
        }
        val wasExternalPause = pausedByKeyMap && pausedExternal
        val avMuted = CarAudioSourceController.isPowerKeyAudioMuted(appCtx) == true
        val needUnmute = wasExternalPause || avMuted
        if (pausedByKeyMap) {
            pausedByKeyMap = false
            pausedVideo = false
            pausedMusic = false
            pausedExternal = false
            pausedSource = null
        }
        Log.i(TAG, "$reason：从外部音源 LAS=$source 切换到我的音乐，取消暂停态=$wasExternalPause")
        CarAudioSourceController.forceSwitchToMyMusic(appCtx, reason) {
            if (needUnmute) {
                val ok = CarAudioSourceController.setPowerKeyAudioMuted(appCtx, false)
                Log.i(TAG, "$reason：已切到我的音乐，取消 Power 键静音 ok=$ok")
            }
            notifyPausedChanged()
        }
    }

    /** 外部音源卡片按上一首/下一首前：清按键暂停态并取消 Power AV 静音，确保切歌能出声 */
    fun prepareExternalSkip(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (pausedByKeyMap) {
            pausedByKeyMap = false
            pausedVideo = false
            pausedMusic = false
            pausedExternal = false
            pausedSource = null
        }
        if (CarAudioSourceController.isPowerKeyAudioMuted(appCtx) == true) {
            val ok = CarAudioSourceController.setPowerKeyAudioMuted(appCtx, false)
            Log.i(TAG, "外部音源切歌：取消 Power 键静音 ok=$ok")
        }
        notifyPausedChanged()
    }

    fun toggle(context: Context, music: MusicHost?, video: VideoHost?) {
        val appCtx = context.applicationContext
        val source = AudioSourceTracker.current
        val external = AudioSourceTracker.isExternal(source)
        // 我的音乐/无源场景：按键映射自己的暂停态优先走完整恢复流程
        if (!external && pausedByKeyMap) {
            playOperation(appCtx, music, video)
            return
        }
        // 视频活跃时保持原来的优先级：正在播放则“暂停”，已暂停则继续播放
        if (video != null && video.isActive()) {
            if (video.isPlayingForKeyMap()) {
                pauseOperation(appCtx, music, video, videoActive = true)
            } else if (pausedByKeyMap) {
                playOperation(appCtx, music, video)
            } else {
                video.togglePlay()
            }
            return
        }
        // 非“我的音乐”以原厂 Power 的 AV 静音位作为实际暂停状态：
        // 已静音则恢复音频源并取消静音，未静音才记录音频源后执行 Power 静音。
        // 这样即使 NUI 重启、用户先按过 Power，或暂停后硬件 Power 又切回播放，状态也不会反。
        if (external) {
            when (CarAudioSourceController.isPowerKeyAudioMuted(appCtx)) {
                true -> {
                    if (pausedByKeyMap) {
                        playOperation(appCtx, music, video)
                    } else {
                        resumeExternalFromPowerMute(appCtx, source)
                    }
                }
                false -> pauseOperation(appCtx, music, video, videoActive = false)
                null -> {
                    if (pausedByKeyMap) {
                        playOperation(appCtx, music, video)
                    } else {
                        pauseOperation(appCtx, music, video, videoActive = false)
                    }
                }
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
        val source = AudioSourceTracker.current
        val external = AudioSourceTracker.isExternal(source)
        pausedByKeyMap = true
        pausedVideo = false
        pausedMusic = false
        pausedExternal = external
        pausedSource = source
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
        if (external) {
            // 非“我的音乐”：记录音频源后复刻原厂 Power 键关闭音频的处理。
            val ok = CarAudioSourceController.setPowerKeyAudioMuted(ctx, true)
            Log.i(TAG, "暂停操作：记录音频源 LAS=$source，执行 Power 键关闭音频 ok=$ok")
            notifyPausedChanged()
            return
        }
        // “我的音乐”保持原有逻辑：输出路由切到空（LAS_UNKNOWN）。
        val ok = CarAudioSourceController.silenceOutput(ctx)
        Log.i(TAG, "暂停操作：音频源切到空(LAS_UNKNOWN) ok=$ok")
        notifyPausedChanged()
    }

    /** 外部音源已经处于 Power AV 静音：按“播放”处理，恢复音频源后取消静音 */
    private fun resumeExternalFromPowerMute(ctx: Context, source: Int?) {
        val routeOk = source?.let { CarAudioSourceController.restorePausedSource(ctx, it) } ?: false
        val unmuteOk = CarAudioSourceController.setPowerKeyAudioMuted(ctx, false)
        Log.i(
            TAG,
            "播放操作：检测到外部音源 LAS=${source ?: "unknown"} 已处于 Power AV 静音，" +
                "恢复音频源 ok=$routeOk，取消静音 ok=$unmuteOk"
        )
        notifyPausedChanged()
    }

    private fun playOperation(ctx: Context, music: MusicHost?, video: VideoHost?) {
        // 使用暂停时记录的音频源；若没有快照则回退到持续跟踪的当前音频源。
        val source = pausedSource ?: AudioSourceTracker.current
        val wasVideo = pausedVideo
        val wasMusic = pausedMusic
        val wasExternal = pausedExternal
        pausedByKeyMap = false
        pausedVideo = false
        pausedMusic = false
        pausedExternal = false
        pausedSource = null

        val routeOk = source?.let { CarAudioSourceController.restorePausedSource(ctx, it) } ?: false
        Log.i(TAG, "播放操作：恢复音频源 LAS=${source ?: "unknown"} ok=$routeOk")
        val avMuted = CarAudioSourceController.isPowerKeyAudioMuted(ctx) == true
        if (wasExternal || avMuted) {
            val unmuteOk = CarAudioSourceController.setPowerKeyAudioMuted(ctx, false)
            Log.i(TAG, "播放操作：取消 Power 键音频静音 ok=$unmuteOk")
        }
        notifyPausedChanged()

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
