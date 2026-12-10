package com.nui.launcher.settings

import android.content.Context
import com.nui.launcher.UiTheme
import com.nui.launcher.climate.ClimateHost
import com.nui.launcher.music.MusicHost
import com.nui.launcher.nav.NavHost
import com.nui.launcher.video.VideoHost

/** 全局按键分发：命中映射则执行对应操作 */
object KeyMapExecutor {
    /** @param onSystemDockToggle 切换系统 Dock 显隐后回调（MainActivity 用来重新应用窗口标志/insets） */
    fun handle(
        context: Context,
        keyCode: Int,
        music: MusicHost?,
        nav: NavHost?,
        video: VideoHost? = null,
        onSystemDockToggle: (() -> Unit)? = null,
        onClimateToggle: (() -> Unit)? = null,
    ): Boolean {
        val rec = KeyMapConfig.load(context).firstOrNull { it.keyCode == keyCode } ?: return false
        when (rec.action) {
            // 上一首/下一首：视频播放中优先切视频（同目录循环），否则切音乐
            KeyMapConfig.ACTION_MUSIC_NEXT ->
                if (video != null && video.isActive()) video.next() else music?.next()
            KeyMapConfig.ACTION_MUSIC_PREV ->
                if (video != null && video.isActive()) video.prev() else music?.prev()
            // 暂停/播放：视频播放中优先控视频；音乐有会话则切状态，无会话则拉起绑定音乐
            KeyMapConfig.ACTION_MUSIC_TOGGLE ->
                if (video != null && video.isActive()) video.togglePlay() else music?.onPlayPressed()
            KeyMapConfig.ACTION_NAV_HOME -> nav?.naviHome()
            KeyMapConfig.ACTION_NAV_COMPANY -> nav?.naviCompany()
            // 空调：面板在前台就关，否则拉起（关不掉时会提示需要无障碍服务）
            KeyMapConfig.ACTION_CLIMATE_TOGGLE ->
                onClimateToggle?.invoke() ?: ClimateHost.toggleWithFeedback(context)
            KeyMapConfig.ACTION_TOGGLE_DOCK -> {
                UiTheme.setShowSystemDock(context, !UiTheme.showSystemDock(context))
                onSystemDockToggle?.invoke()
            }
        }
        return true
    }
}
