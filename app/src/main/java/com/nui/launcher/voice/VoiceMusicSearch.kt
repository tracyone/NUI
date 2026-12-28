package com.nui.launcher.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import com.nui.launcher.AutoReturn
import com.nui.launcher.car.CarAudioSourceController
import com.nui.launcher.music.MusicHost
import com.nui.launcher.music.MusicListenerService

/**
 * 语音点歌：把“我想听/我要听/播放”后面的文字交给绑定的音乐 App 搜索并播放。
 *
 * 目前只接入了酷我车机版的对外接口：
 *   cn.kuwo.kwmusicauto.action.SEARCH_MUSIC + WelcomeActivity + extra "name"
 * 酷我 7.8.2.20 实测会自动搜并播放第一条单曲结果。
 *
 * 绑定不是酷我（或未绑定/未安装）时直接忽略，不做任何动作。
 */
object VoiceMusicSearch {
    private const val TAG = "NuiVoiceMusic"
    private const val ACTION_SEARCH_MUSIC = "cn.kuwo.kwmusicauto.action.SEARCH_MUSIC"
    private const val KUWO_CAR_PKG = "cn.kuwo.kwmusiccar"
    private const val KUWO_CAR_WELCOME = "cn.kuwo.kwmusiccar.ui.WelcomeActivity"
    private val KUWO_PACKAGES = setOf(KUWO_CAR_PKG, "cn.kuwo.player")
    private const val AUTO_RETURN_DELAY_MS = 3000L
    private const val POST_SEARCH_PLAY_DELAY_MS = 5000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var postSearchTask: Runnable? = null

    /** 当前绑定的音乐 App 是否是可执行点歌的酷我（服务用它决定要不要收起语音窗口） */
    fun canHandle(context: Context): Boolean {
        val pkg = MusicHost.boundPackage(context) ?: return false
        if (pkg !in KUWO_PACKAGES) return false
        return runCatching {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    fun search(context: Context, query: String) {
        val app = context.applicationContext
        val kw = query.trim()
        if (kw.isEmpty() || !canHandle(app)) return
        val pkg = MusicHost.boundPackage(app) ?: return
        val intent = searchIntent(pkg, kw)
        if (runCatching { intent.resolveActivity(app.packageManager) }.getOrNull() == null) {
            Log.w(TAG, "SEARCH_MUSIC unresolvable for $pkg")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        AutoReturn.onUserLaunchedExternal()
        runCatching { app.startActivity(intent) }
            .onSuccess {
                Log.i(TAG, "music search: pkg=$pkg query=$kw")
                // 给酷我搜索/起播留出时间，随后由 AutoReturn 守护拉回 NUI（保持当前页）。
                AutoReturn.schedule(app, AUTO_RETURN_DELAY_MS, forceDesktop = false)
                Log.i(TAG, "music search: auto return scheduled in ${AUTO_RETURN_DELAY_MS}ms")
                // 延迟 5 秒再兜底起播并切到“我的音乐”：车机自带语音助手会同时拉起
                // 自带 QQ 音乐，立即切换容易被 QQ 音乐随后抢回音频源。
                CarAudioSourceController.suppressFirstPlayCheck()
                scheduleDelayedPlayAndSwitch(app, pkg)
            }
            .onFailure { Log.w(TAG, "music search failed: $pkg ${it.message}") }
    }

    /**
     * 泛化听歌（“我要听歌”“播放音乐”）：绑定酷我时，若当前不在播放状态则发送开始播放；
     * 已经在播放则不重复动作。
     */
    fun playIfNotPlaying(context: Context) {
        val app = context.applicationContext
        if (!canHandle(app)) return
        val pkg = MusicHost.boundPackage(app) ?: return
        val controller = findController(app, pkg)
        if (controller != null) {
            if (isPlaying(controller.playbackState)) {
                Log.i(TAG, "music play skipped: already playing pkg=$pkg")
                return
            }
            startPlay(app, controller, pkg, "语音播放")
            return
        }
        // 酷我进程/会话还没起来：先拉起酷我，等 MediaSession 就绪后再补发播放指令。
        Log.i(TAG, "music play: no active session for $pkg, launch app and retry")
        launchKuwo(app, pkg)
        retryPlay(app, pkg, delayMs = 700L, remaining = 4)
    }

    private fun scheduleDelayedPlayAndSwitch(app: Context, pkg: String) {
        postSearchTask?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            postSearchTask = null
            if (!canHandle(app)) return@Runnable
            val controller = findController(app, pkg)
            if (controller != null) {
                Log.i(TAG, "music search: delayed play pkg=$pkg state=${controller.playbackState?.state}")
                runCatching { controller.transportControls.play() }
                    .onSuccess { Log.i(TAG, "music search: delayed play sent pkg=$pkg") }
                    .onFailure { Log.w(TAG, "music search: delayed play failed $pkg ${it.message}") }
            } else {
                Log.i(TAG, "music search: delayed play skipped (no controller) pkg=$pkg")
            }
            // 等 QQ 音乐抢源动作过去后，再把音频源切回“我的音乐”。
            CarAudioSourceController.forceSwitchToMyMusic(app, "语音点歌延时")
        }
        postSearchTask = task
        mainHandler.postDelayed(task, POST_SEARCH_PLAY_DELAY_MS)
        Log.i(TAG, "music search: delayed play+switch scheduled in ${POST_SEARCH_PLAY_DELAY_MS}ms")
    }

    private fun retryPlay(app: Context, pkg: String, delayMs: Long, remaining: Int) {
        mainHandler.postDelayed({
            if (!canHandle(app)) return@postDelayed
            val controller = findController(app, pkg)
            if (controller != null) {
                if (isPlaying(controller.playbackState)) {
                    Log.i(TAG, "music play retry skipped: already playing pkg=$pkg")
                } else {
                    startPlay(app, controller, pkg, "语音播放")
                }
                return@postDelayed
            }
            if (remaining > 1) retryPlay(app, pkg, delayMs, remaining - 1)
        }, delayMs)
    }

    private fun startPlay(app: Context, controller: MediaController, pkg: String, reason: String) {
        Log.i(TAG, "music play: pkg=$pkg state=${controller.playbackState?.state}")
        runCatching { controller.transportControls.play() }
            .onSuccess { CarAudioSourceController.forceSwitchToMyMusic(app, reason) }
            .onFailure { Log.w(TAG, "music play failed: $pkg ${it.message}") }
    }

    private fun isPlaying(state: PlaybackState?): Boolean =
        state != null && state.state == PlaybackState.STATE_PLAYING

    private fun findController(app: Context, pkg: String): MediaController? {
        return try {
            val manager = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                ?: return null
            val listener = ComponentName(app, MusicListenerService::class.java)
            manager.getActiveSessions(listener).firstOrNull { it.packageName == pkg }
        } catch (e: SecurityException) {
            Log.w(TAG, "music play: no notification listener access: ${e.message}")
            null
        } catch (t: Throwable) {
            Log.w(TAG, "music play: query sessions failed: ${t.message}")
            null
        }
    }

    private fun launchKuwo(app: Context, pkg: String) {
        val intent = app.packageManager.getLaunchIntentForPackage(pkg)
            ?: if (pkg == KUWO_CAR_PKG) {
                Intent().setComponent(ComponentName(pkg, KUWO_CAR_WELCOME))
            } else null
        if (intent == null) {
            Log.w(TAG, "music play: no launch intent for $pkg")
            dispatchPlayKeyFallback(app)
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        AutoReturn.onUserLaunchedExternal()
        runCatching { app.startActivity(intent) }
            .onSuccess { Log.i(TAG, "music play: launched $pkg") }
            .onFailure {
                Log.w(TAG, "music play: launch failed $pkg ${it.message}")
                dispatchPlayKeyFallback(app)
            }
    }

    /** 没有通知监听权限时的兜底：直接发系统媒体播放键 */
    private fun dispatchPlayKeyFallback(app: Context) {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
            Log.i(TAG, "music play: dispatched MEDIA_PLAY key")
        }
    }

    private fun searchIntent(pkg: String, keyword: String): Intent {
        val i = if (pkg == KUWO_CAR_PKG) {
            Intent(ACTION_SEARCH_MUSIC).setComponent(ComponentName(pkg, KUWO_CAR_WELCOME))
        } else {
            Intent(ACTION_SEARCH_MUSIC).setPackage(pkg)
        }
        // 只传 name；singer/album 也会被拼进搜索词，重复传同一段文本会导致关键词翻倍。
        return i.putExtra("name", keyword)
    }
}
