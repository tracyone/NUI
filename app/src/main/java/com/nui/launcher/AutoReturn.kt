package com.nui.launcher

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.nui.launcher.car.CarStateVoice
import com.nui.launcher.car.CarTurnCamera
import com.nui.launcher.map.MapHost
import com.nui.launcher.nav.NavHost

/**
 * 外部 App（高德/音乐/导航等）临时前台操作后的统一自动返回调度。
 *
 * 固定"到点发一次 HOME + 再补一次"的做法无法覆盖慢车机上外部 App 冷启动耗时波动：
 * 外部 App 如果在两次 HOME 之后才启动完成，会重新抢回前台，表现为偶发没有回到桌面。
 *
 * 这里改成与 NUI 生命周期联动的守护：
 * 1. 到达返回时刻发 HOME；
 * 2. NUI 还没真正 onResume 就每 800ms 重试，最长保护 [DEFAULT_GUARD_MS]；
 * 3. 回到桌面后的保护期内，如果外部 App 又把前台抢走（且不是用户主动打开别的 App），继续拉回；
 * 4. 用户从桌面主动打开别的 App 时由 MainActivity 取消当前守护，避免强行把用户拉回桌面。
 */
object AutoReturn {
    private const val TAG = "NuiAutoReturn"
    private const val TICK_MS = 500L
    private const val RETRY_MS = 800L
    private const val DEFAULT_GUARD_MS = 15_000L

    private val handler = Handler(Looper.getMainLooper())
    private var nextToken = 0
    private var activeToken = 0
    private var appContext: Context? = null
    private var forceDesktop = false
    private var active = false
    private var backStarted = false
    private var sawHostPause = false
    private var attempts = 0
    private var lastBackAt = 0L
    private var guardUntil = 0L
    private var doneFired = false
    private var startTask: Runnable? = null
    private var deadlineMs = 0L
    private var pausedForCritical = false
    private var pausedRemainingMs = -1L
    private var pausedGuardRemainingMs = -1L
    private var onDone: (() -> Unit)? = null

    /** 倒车 R 档 / 转向辅助摄像头属于关键驾驶场景：期间禁止 AutoReturn 自动回到桌面。 */
    private fun isCriticalSceneActive(): Boolean = runCatching {
        CarStateVoice.isReverseGear() ||
            CarTurnCamera.currentSignal() != CarTurnCamera.NONE
    }.getOrDefault(false)

    /** 由 MainActivity 在 R 档/转向摄像头状态变化时同步：暂停或按剩余时间恢复自动返回。 */
    fun syncSensitiveState() {
        if (isCriticalSceneActive()) pauseForCriticalScene() else resumeFromCriticalScene()
    }

    /** NUI 是否处于前台（由 MainActivity.onResume / onPause 更新）。
     *  默认 false：无障碍兜底等无桌面 Activity 的进程场景下，不能假设 NUI 已在前台，
     *  否则重试守护会误以为已回到桌面而只发一次 HOME。 */
    @Volatile
    private var hostResumed = false

    fun isHostResumed(): Boolean = hostResumed

    /**
     * 安排一次自动返回。
     * @param forceDesktop true=回桌面页（EXTRA_BACK_DESKTOP），false=保持当前页（EXTRA_AUTO_BACK）
     * @param onDone NUI 确认回到前台（或超时/取消收尾）时回调一次
     * @return 本次会话 token，可用 [cancel] 只取消这一轮
     */
    fun schedule(
        context: Context,
        delayMs: Long,
        forceDesktop: Boolean = false,
        guardMs: Long = DEFAULT_GUARD_MS,
        onDone: (() -> Unit)? = null,
    ): Int {
        cancelInternal()
        val token = ++nextToken
        activeToken = token
        // 保留传入的 Activity context（若为 Activity）：后台发 HOME 用 Activity context 比
        // applicationContext 更稳妥（避免部分 ROM 的后台启动限制差异）；生命周期最长 15s 守护期。
        appContext = context
        this.forceDesktop = forceDesktop
        active = true
        backStarted = false
        // 调度时若 NUI 已经不在前台（如语音兜底：先启动高德，几秒后才 schedule），
        // 视为已经离开过桌面，避免用户提前手动回桌面后被误发 HOME 翻页。
        sawHostPause = !hostResumed
        attempts = 0
        lastBackAt = 0L
        guardUntil = 0L
        doneFired = false
        this.onDone = onDone
        val task = Runnable {
            if (!active || activeToken != token) return@Runnable
            if (isCriticalSceneActive()) {
                pausedForCritical = true
                pausedRemainingMs = 0L
                deadlineMs = 0L
                Log.i(TAG, "关键场景生效（倒车R/转向摄像头）：到点暂停自动返回桌面，等待场景结束")
                return@Runnable
            }
            backStarted = true
            if (sawHostPause && hostResumed) {
                // NUI 离开过又在返回时刻前已经回到前台（用户手动返回/外部 App 秒退）：
                // 再发 HOME 会触发 onNewIntent 翻页/关弹窗，直接收尾。
                Log.d(TAG, "host already resumed before return, skip HOME")
                finish()
                return@Runnable
            }
            guardUntil = SystemClock.elapsedRealtime() + guardMs
            sendBack(token, first = true)
            handler.postDelayed(tick, TICK_MS)
        }
        startTask = task
        val delay = delayMs.coerceAtLeast(0L)
        if (isCriticalSceneActive()) {
            pausedForCritical = true
            pausedRemainingMs = delay
            deadlineMs = 0L
            Log.i(TAG, "关键场景生效（倒车R/转向摄像头）：自动返回桌面先暂停，剩余 ${delay}ms")
        } else {
            deadlineMs = SystemClock.elapsedRealtime() + delay
            handler.postDelayed(task, delay)
        }
        return token
    }

    /** 关键场景（倒车R/转向摄像头）出现：暂停尚未发出的 HOME 倒计时或正在重试的守护。 */
    private fun pauseForCriticalScene() {
        if (!active || pausedForCritical) return
        val now = SystemClock.elapsedRealtime()
        if (!backStarted) {
            val task = startTask ?: return
            handler.removeCallbacks(task)
            pausedRemainingMs = (deadlineMs - now).coerceAtLeast(0L)
            deadlineMs = 0L
            pausedForCritical = true
            Log.i(TAG, "暂停自动返回桌面倒计时，剩余 ${pausedRemainingMs}ms")
        } else {
            handler.removeCallbacks(tick)
            pausedGuardRemainingMs = (guardUntil - now).coerceAtLeast(0L)
            guardUntil = 0L
            pausedForCritical = true
            Log.i(TAG, "暂停自动返回桌面守护，剩余 ${pausedGuardRemainingMs}ms")
        }
    }

    /** 关键场景结束：按暂停时剩余时间继续自动返回。 */
    private fun resumeFromCriticalScene() {
        if (!pausedForCritical) return
        pausedForCritical = false
        if (!active) return
        val now = SystemClock.elapsedRealtime()
        if (!backStarted) {
            val remaining = pausedRemainingMs.coerceAtLeast(0L)
            pausedRemainingMs = -1L
            val task = startTask ?: return
            deadlineMs = now + remaining
            Log.i(TAG, "恢复自动返回桌面倒计时，剩余 ${remaining}ms")
            if (remaining > 0) handler.postDelayed(task, remaining) else handler.post(task)
        } else {
            val remaining = pausedGuardRemainingMs.coerceAtLeast(0L)
            pausedGuardRemainingMs = -1L
            guardUntil = now + remaining
            val token = activeToken
            Log.i(TAG, "恢复自动返回桌面守护，剩余 ${remaining}ms")
            if (!hostResumed && now - lastBackAt >= RETRY_MS) sendBack(token, first = false)
            handler.postDelayed(tick, TICK_MS)
        }
    }

    /** 取消当前会话（不回调 onDone）。用于清理或新一轮外部启动覆盖 */
    fun cancel(token: Int? = null) {
        if (token != null && token != activeToken) return
        cancelInternal()
    }

    /** 用户从桌面主动打开别的 App：取消尚未完成的自动返回，避免把用户强行拉回桌面 */
    fun onUserLaunchedExternal() {
        if (!active) return
        Log.d(TAG, "cancel by user external launch, backStarted=$backStarted")
        cancelInternal()
    }

    /** MainActivity.onResume：确认 NUI 真正回到前台 */
    fun onHostResumed() {
        hostResumed = true
        if (!active || !backStarted) return
        Log.d(TAG, "NUI resumed, attempts=$attempts")
        if (!doneFired) {
            doneFired = true
            val cb = onDone
            onDone = null
            cb?.invoke()
        }
    }

    /** MainActivity.onPause：若是用户主动打开别的 App，取消保护；外部 App 抢回则交给 tick 继续拉回 */
    fun onHostPaused(byExternalLaunch: Boolean) {
        hostResumed = false
        if (!active) return
        sawHostPause = true
        if (!backStarted) return
        if (byExternalLaunch && doneFired) {
            Log.d(TAG, "cancel guard: user launched external app")
            cancelInternal()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active || !backStarted || pausedForCritical) return
            if (isCriticalSceneActive()) {
                pauseForCriticalScene()
                return
            }
            val now = SystemClock.elapsedRealtime()
            val token = activeToken
            if (now > guardUntil) {
                if (!hostResumed && now - lastBackAt >= RETRY_MS) sendBack(token, first = false)
                Log.d(TAG, "watchdog finished, hostResumed=$hostResumed attempts=$attempts")
                finish()
                return
            }
            if (!hostResumed && now - lastBackAt >= RETRY_MS) sendBack(token, first = false)
            handler.postDelayed(this, TICK_MS)
        }
    }

    private fun sendBack(token: Int, first: Boolean) {
        if (!active || activeToken != token) return
        if (isCriticalSceneActive()) {
            pauseForCriticalScene()
            return
        }
        val ctx = appContext ?: return
        val now = SystemClock.elapsedRealtime()
        attempts++
        lastBackAt = now
        Log.d(TAG, "send HOME attempt=$attempts first=$first hostResumed=$hostResumed")
        val back = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // 限定到本包：隐式 HOME 会落到系统默认桌面，debug/release 共存时会拉起另一套 NUI
            setPackage(ctx.packageName)
            if (forceDesktop) putExtra(NavHost.EXTRA_BACK_DESKTOP, true)
            else putExtra(MapHost.EXTRA_AUTO_BACK, true)
        }
        runCatching { ctx.startActivity(back) }
    }

    private fun finish() {
        handler.removeCallbacks(tick)
        startTask?.let { handler.removeCallbacks(it) }
        startTask = null
        active = false
        backStarted = false
        appContext = null
        forceDesktop = false
        deadlineMs = 0L
        pausedForCritical = false
        pausedRemainingMs = -1L
        pausedGuardRemainingMs = -1L
        val cb = if (!doneFired) onDone else null
        doneFired = true
        onDone = null
        cb?.invoke()
    }

    private fun cancelInternal() {
        handler.removeCallbacks(tick)
        startTask?.let { handler.removeCallbacks(it) }
        startTask = null
        active = false
        backStarted = false
        sawHostPause = false
        appContext = null
        forceDesktop = false
        doneFired = false
        onDone = null
        guardUntil = 0L
        deadlineMs = 0L
        pausedForCritical = false
        pausedRemainingMs = -1L
        pausedGuardRemainingMs = -1L
    }
}