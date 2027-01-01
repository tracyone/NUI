package com.nui.launcher.voice

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.nui.launcher.car.CarPlaySession
import com.nui.launcher.climate.ClimateHost
import com.nui.launcher.settings.KeyMapConfig

/**
 * 语音助手感知（无障碍服务）。
 *
 * 分工：
 *  1. 窗口级：判断"语音助手窗口是否出现了"，通过 [VoiceAssistBus] 通知宿主收起/恢复悬浮地图、暂停音乐；
 *  2. 文字级：读取语音界面上的文字（车机语音助手会把识别结果画在自己的界面上），
 *     停顿一下（[TEXT_IDLE_MS]）认为一句话说完了，交给 [VoiceCommandParser] 解析成指令再分发。
 *
 * 结束判断的三个来源：
 *  1. 别的窗口（桌面/别的应用）成为前台 → 400ms 后判定语音结束；
 *  2. 语音窗口自身还有内容变化 → 延长活跃时长；
 *  3. 最长兜底：[MAX_ACTIVE_MS] 后强制结束，防止卡在"一直隐藏地图"。
 */
class VoiceAssistService : AccessibilityService() {

    companion object {
        private const val TAG = "NuiVoiceAssist"
        /** 语音窗口消失后，等这么久再恢复悬浮地图（避免开口/收尾时闪一下） */
        private const val END_DELAY_MS = 400L
        /** 语音界面有内容变化就延长，超过这个时长没有任何事件则强制结束 */
        private const val MAX_ACTIVE_MS = 15_000L
        /** 文字停止变化这么久 = 一句话说完，开始解析执行 */
        private const val TEXT_IDLE_MS = 900L
        /** 同一条指令的执行冷却，防止同一句话被反复读到、反复执行 */
        private const val COMMAND_COOLDOWN_MS = 5000L
        /** 一句话期间最多保留多少条文字快照 */
        private const val MAX_SNAPSHOTS = 24
        /**
         * 导航类指令下发后，趁语音助手还没走完自己的流程（它会自己去拉百度地图）按返回把它关掉。
         * 多打几发是因为语音窗口可能在识别收尾时重建；只在"前台仍是语音助手"时才发，避免误关别的应用。
         */
        /** 关语音窗口只按一次 BACK：连发多次时，第一下关掉窗口后前台已经是下面那个应用，
         *  而窗口事件/root 节点有 200ms 级延迟，第二下就会打进高德——导航中等于退出导航。 */
        private const val CLOSE_VOICE_DELAY_MS = 120L
        /** 夏天模式发 BACK 后语音窗口仍在时，等这么久再用 HOME 兜底回桌面 */
        private const val SUMMER_HOME_FALLBACK_MS = 600L
        /** 兜底轮询间隔：常驻进程的语音窗口复用时不发 WINDOW_STATE_CHANGED，只有事件流会漏检 */
        private const val WATCH_MS = 500L
        /** CarPlay 窗口状态刷新防抖：窗口切换事件后等窗口列表稳定再查 */
        private const val CARPLAY_REFRESH_DELAY_MS = 120L
        /** CarPlay 界面回到前台后，等界面/语音窗口切换稳定（约 1 秒）再隐藏系统底部 Dock */
        private const val CARPLAY_DOCK_HIDE_DELAY_MS = 1000L
        /** 隐藏 Dock 的无障碍悬浮层驻留时长：等系统完成一次系统栏可见性计算后自动移除 */
        private const val CARPLAY_DOCK_HIDE_DWELL_MS = 320L
        /** 两次隐藏 Dock 的最短间隔，防止窗口事件抖动导致反复抢焦点 */
        private const val CARPLAY_DOCK_HIDE_COOLDOWN_MS = 800L
        /**
         * 车机语音助手（百度 CoDriver）的帮助/提示控件 id。
         * 这些控件只放演示文案（如「我要听刘德华的歌」「我要听歌」），不是用户说的指令；
         * 必须在采集阶段跳过，否则会被听歌/导航解析误当成真实指令执行。
         */
        private val VOICE_HINT_VIEW_IDS = setOf(
            "tipsMessage",          // dialog_main 随机帮助提示
            "guide_title", "guide_text_one", "guide_text_two", // item_conversation_nlp_guide
            "help_title", "child_text", "group_text", "group_text_two", // activity_help
            "cmd_tip", "tipTitle", "tvTips", // layout_command_tips / dialog_tips
        )
        /** 只隐藏导航栏/Dock（不改变内容区），同时保持状态栏全屏避免顶部状态栏闪一下 */
        @Suppress("DEPRECATION")
        private val CARPLAY_IMMERSIVE_FLAGS =
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private val handler = Handler(Looper.getMainLooper())
    private var activeSince = 0L
    private var lastVoicePkg: String? = null

    /**
     * 本轮"一句话"期间读到的文字快照，新的在前。
     *
     * 只留最长的那条会漏掉指令：唤醒后界面先出现提示语/"在呢"，用户说完话，
     * 识别结果往往比提示语短，按长度过滤就把真正的指令丢掉了。
     */
    private val recentTexts = java.util.ArrayDeque<String>()

    /** 最近一次读到的文字（日志用） */
    private var sessionText = ""
    private var lastCommandKey: String? = null
    private var lastCommandAt = 0L

    /** 兜底轮询用：上一次读到的文字 / 语音窗口消失的起始时刻 */
    private var lastReadText = ""
    private var voiceMissingSince = 0L

    /** 已识别到“打开夏天模式”，等语音助手界面退出后再用 TTS 播报确认 */
    private var pendingSummerModeAnnounce = false

    private val endRunnable: Runnable = Runnable {
        if (!VoiceAssistBus.active) return@Runnable
        // 其它窗口事件经常插进来（高德的悬浮窗/地图刷新），先确认语音窗口是不是真的没了，
        // 否则一次误判就会把整轮会话结束掉，后面的文字全部丢掉。
        if (voiceSessionAlive()) {
            handler.removeCallbacks(endRunnable)
            handler.postDelayed(endRunnable, END_DELAY_MS)
            return@Runnable
        }
        Log.d(TAG, "voice end")
        activeSince = 0L
        lastVoicePkg = null
        voiceMissingSince = 0L
        lastReadText = ""
        VoiceAssistBus.setActive(false)
        announceSummerModeIfPending()
    }

    /** 语音助手退出后再播报夏天模式确认，避免和语音助手自己的播报抢焦点 */
    private fun announceSummerModeIfPending() {
        if (!pendingSummerModeAnnounce) return
        pendingSummerModeAnnounce = false
        if (VoiceAssistBus.active) return
        Log.i(TAG, "announce summer mode after voice exit")
        NuiTts(applicationContext).speak("这就为您打开锁车散热功能")
    }

    /**
     * 兜底轮询。
     *
     * 车机语音助手是常驻服务：再次唤醒时窗口只是复用/重新显示，系统不会补发
     * WINDOW_STATE_CHANGED（实测 voicemock 进程存活时二次唤醒只拿到一条别的窗口事件），
     * 纯事件驱动就整轮漏检。这里每 500ms 直接看窗口和焦点，把"语音窗口是不是在前台"
     * 当作唯一事实来源；事件只负责更快响应。
     */
    private val watchRunnable = object : Runnable {
        override fun run() {
            handler.postDelayed(this, WATCH_MS)
            watchTick()
        }
    }

    private val carPlayRefreshRunnable = Runnable { refreshCarPlayForeground() }

    /** 窗口切换事件后尽快刷新一次 CarPlay 前台状态（轮询兜底，防事件丢失/复用） */
    private fun scheduleCarPlayRefresh() {
        handler.removeCallbacks(carPlayRefreshRunnable)
        handler.postDelayed(carPlayRefreshRunnable, CARPLAY_REFRESH_DELAY_MS)
    }

    /** 上一次刷新时 CarPlay 是否处于最顶层应用窗口（语音助手压在上面时为 false） */
    private var lastCarPlayOnTop = false
    /** 上一次刷新时语音助手是否正压在 CarPlay 上（用于兜底语音助手只是悬浮窗的情况） */
    private var voiceActiveOnCarPlay = false

    private val dockHideShowRunnable = Runnable { showDockHideOverlay() }
    private val dockHideFinishRunnable = Runnable { dismissDockHideOverlay(scheduleRetry = true) }
    private var dockHideView: View? = null
    private var lastDockHideAt = 0L
    /** 本次悬浮层是否真正拿到了窗口焦点（拿不到焦点系统栏不会隐藏，需再试一次） */
    private var dockHideGotFocus = false
    private var dockHideRetryCount = 0

    /** CarPlay 界面是否在前台：只认应用窗口，忽略 NUI 自己的悬浮窗 */
    private fun refreshCarPlayForeground() {
        val visible = appWindowVisible(CarPlaySession.UI_PACKAGE) || runCatching {
            rootInActiveWindow?.packageName?.toString() == CarPlaySession.UI_PACKAGE
        }.getOrDefault(false)
        val wasVisible = CarPlaySession.isForeground
        val voiceActive = VoiceAssistBus.active
        val voiceEndedOnCarPlay = wasVisible && voiceActiveOnCarPlay && !voiceActive
        val onTop = visible && isCarPlayTopApp()
        val entered = visible && !wasVisible
        val cameBackToTop = onTop && !lastCarPlayOnTop
        CarPlaySession.updateForeground(visible)
        // 每次 CarPlay 回到前台 / 从语音助手或别的窗口后面回到最上层时，主动隐藏一次系统底部 Dock。
        // 不在语音助手显示期间常驻悬浮层：那会抢走焦点，导致返回键/方向盘键送不到语音助手。
        if (visible && (entered || cameBackToTop || voiceEndedOnCarPlay)) {
            scheduleCarPlayDockHide()
        }
        lastCarPlayOnTop = onTop
        voiceActiveOnCarPlay = visible && voiceActive
    }

    /** 窗口列表最上层的应用窗口是不是 CarPlay（语音助手若为应用窗口则压在上面，返回 false） */
    private fun isCarPlayTopApp(): Boolean = runCatching {
        val topApp = windows.firstOrNull {
            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: return@runCatching false
        val pkg = topApp.root?.packageName?.toString()
            ?: rootInActiveWindow?.packageName?.toString()
        pkg == CarPlaySession.UI_PACKAGE
    }.getOrDefault(false)

    private fun scheduleCarPlayDockHide() {
        handler.removeCallbacks(dockHideShowRunnable)
        dockHideRetryCount = 0
        handler.postDelayed(dockHideShowRunnable, CARPLAY_DOCK_HIDE_DELAY_MS)
    }

    /**
     * 用无障碍悬浮窗（TYPE_ACCESSIBILITY_OVERLAY）短暂成为焦点窗口并声明隐藏导航栏。
     *
     * Android 9 只看当前焦点窗口的 systemUiVisibility；CarPlay 在前台时 NUI 改自己窗口无效。
     * 之前 1x1 的小窗在实车没生效，怀疑小窗尺寸不满足系统全屏/焦点窗口策略：
     * 这里改为 MATCH_PARENT + FLAG_FULLSCREEN 的透明不可触摸窗口，并显式 requestFocus / 监听焦点，
     * 拿到焦点后立刻再次提交沉浸标志；驻留 320ms 等系统栏完成一次计算即移除，把焦点还给 CarPlay。
     * 不启动 Activity，不会让 CarPlay 进入 pause/重启。
     */
    private fun showDockHideOverlay() {
        val now = SystemClock.elapsedRealtime()
        if (!CarPlaySession.isForeground) return
        if (VoiceAssistBus.active) {
            handler.removeCallbacks(dockHideShowRunnable)
            handler.postDelayed(dockHideShowRunnable, 400L)
            return
        }
        if (now - lastDockHideAt < CARPLAY_DOCK_HIDE_COOLDOWN_MS) return
        lastDockHideAt = now
        dismissDockHideOverlay(scheduleRetry = false)
        dockHideGotFocus = false
        dockHideRetryCount++
        runCatching {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val view = object : View(this) {
                override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                    super.onWindowFocusChanged(hasWindowFocus)
                    Log.i(TAG, "CarPlay dock: overlay windowFocus=$hasWindowFocus")
                    if (hasWindowFocus) {
                        dockHideGotFocus = true
                        @Suppress("DEPRECATION")
                        systemUiVisibility = CARPLAY_IMMERSIVE_FLAGS
                    }
                }
            }.apply {
                setBackgroundColor(Color.TRANSPARENT)
                @Suppress("DEPRECATION")
                systemUiVisibility = CARPLAY_IMMERSIVE_FLAGS
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_FULLSCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                @Suppress("DEPRECATION")
                systemUiVisibility = CARPLAY_IMMERSIVE_FLAGS
                setTitle("NuiCarPlayDockHider")
            }
            wm.addView(view, lp)
            dockHideView = view
            view.requestFocus()
            view.post {
                if (dockHideView === view) {
                    @Suppress("DEPRECATION")
                    view.systemUiVisibility = CARPLAY_IMMERSIVE_FLAGS
                    view.requestFocus()
                }
            }
            Log.i(TAG, "CarPlay dock: fullscreen overlay shown")
            handler.removeCallbacks(dockHideFinishRunnable)
            handler.postDelayed(dockHideFinishRunnable, CARPLAY_DOCK_HIDE_DWELL_MS)
        }.onFailure { Log.w(TAG, "CarPlay dock: overlay failed: $it") }
    }

    private fun dismissDockHideOverlay(scheduleRetry: Boolean = false) {
        handler.removeCallbacks(dockHideFinishRunnable)
        val v = dockHideView ?: return
        val gotFocus = dockHideGotFocus
        dockHideView = null
        runCatching {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeViewImmediate(v)
        }.onFailure { Log.w(TAG, "CarPlay dock: remove overlay failed: $it") }
        // 没抢到焦点说明被语音窗口/系统窗口挡住，最多再补一次（避开冷却即可）
        if (scheduleRetry && !gotFocus && dockHideRetryCount < 2 &&
            CarPlaySession.isForeground && !VoiceAssistBus.active) {
            lastDockHideAt = 0L
            handler.postDelayed(dockHideShowRunnable, 260L)
        }
    }

    private val finalizeRunnable = Runnable { dispatchCommand() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        VoiceAssistBus.setBackHandler { performGlobalAction(GLOBAL_ACTION_BACK) }
        // 前台探测：只认应用窗口，忽略自家的悬浮窗/弹窗事件干扰
        VoiceAssistBus.setForegroundProbe { pkg -> appWindowVisible(pkg) }
        refreshCarPlayForeground()
        Log.d(
            TAG,
            "service connected, hideFloat=${VoiceAssist.enabled(this)}, commands=${VoiceAssist.commandEnabled(this)}",
        )
        handler.removeCallbacks(watchRunnable)
        handler.postDelayed(watchRunnable, WATCH_MS)
    }

    /** 窗口列表里是否有该包的"应用窗口"（TYPE_APPLICATION），不受悬浮窗/弹窗事件影响 */
    private fun appWindowVisible(pkg: String): Boolean = runCatching {
        windows.any { w ->
            w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                w.root?.packageName?.toString() == pkg
        }
    }.getOrDefault(false)

    /**
     * 全局按键：桌面在前台时由 MainActivity.dispatchKeyEvent 处理，这里只管"别的应用在前台"的情况。
     * 典型场景：方向盘按键拉起空调面板后，面板在前台，桌面收不到按键，按第二下无法关闭面板。
     * 只有明确的其它前台包时才接管，前台未知（刚开机还没收到窗口事件）一律放行，避免和桌面重复处理。
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            Log.d(TAG, "无障碍收到按键 keyCode=${event.keyCode} repeat=${event.repeatCount} 桌面在前台=${appWindowVisible(packageName)}")
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
        // 桌面在前台：交给 MainActivity
        if (appWindowVisible(packageName)) return false
        if (KeyMapConfig.isKeyMapBlocked(this, event.keyCode)) {
            Log.d(TAG, "当前为车机自带 QQ 音乐音源，忽略全局按键映射 keyCode=${event.keyCode}")
            return false
        }
        val rec = KeyMapConfig.load(this).firstOrNull { it.keyCode == event.keyCode } ?: return false
        return when (rec.action) {
            KeyMapConfig.ACTION_CLIMATE_TOGGLE -> {
                Log.d(TAG, "global key ${event.keyCode} -> climate toggle, climateFront=${appWindowVisible(ClimateHost.PKG)}")
                ClimateHost.toggleWithFeedback(this)
                true
            }
            else -> false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val pkg = e.packageName?.toString()
        val cls = e.className?.toString()
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                Log.d(TAG, "window: $pkg / $cls")
                VoiceAssistBus.updateForeground(pkg)
                scheduleCarPlayRefresh()
                if (!VoiceAssist.enabled(this) && !VoiceAssist.commandEnabled(this)) {
                    if (VoiceAssistBus.active) handler.post(endRunnable)
                    return
                }
                if (VoiceAssist.isVoiceWindow(pkg)) {
                    beginSession(pkg)
                } else if (VoiceAssistBus.active) {
                    // 有新窗口顶上来（回到桌面/别的应用）：语音界面已经退了
                    handler.removeCallbacks(endRunnable)
                    handler.postDelayed(endRunnable, END_DELAY_MS)
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (pkg != null && VoiceAssist.isVoiceWindow(pkg)) {
                    // 语音包自己的界面在更新：即使上一轮被判结束、或窗口没重建，也把会话拉起来
                    if (VoiceAssist.enabled(this) || VoiceAssist.commandEnabled(this)) {
                        if (!VoiceAssistBus.active || lastVoicePkg != pkg) beginSession(pkg)
                    }
                    if (VoiceAssistBus.active) {
                        handler.removeCallbacks(endRunnable)
                        val elapsed = System.currentTimeMillis() - activeSince
                        if (elapsed < MAX_ACTIVE_MS) handler.postDelayed(endRunnable, MAX_ACTIVE_MS - elapsed)
                        // 文字变化：记下当前界面文字，等它停下来再解析
                        if (VoiceAssist.commandEnabled(this)) onVoiceTextChanged(e)
                    }
                }
            }
        }
    }

    /**
     * 记录语音界面当前可见文字。
     *
     * 不能按"只增不减"过滤：唤醒后界面先有提示语（"在呢""你可以说…"），
     * 用户说完话后出现的识别结果常常比提示语短，按长度过滤会把指令整条丢掉。
     * 这里把每一条变化都存下来，解析时从新到旧依次试。
     */
    private fun onVoiceTextChanged(e: AccessibilityEvent?) {
        val text = captureText(e).trim()
        if (text.isEmpty()) return
        applyText(text)
    }

    private fun applyText(text: String) {
        lastReadText = text
        sessionText = text
        VoiceAssistBus.setLastVoiceText(text)
        if (recentTexts.peekFirst() != text) {
            recentTexts.addFirst(text)
            while (recentTexts.size > MAX_SNAPSHOTS) recentTexts.removeLast()
        }
        handler.removeCallbacks(finalizeRunnable)
        handler.postDelayed(finalizeRunnable, TEXT_IDLE_MS)
    }

    /**
     * 把界面文字解析成指令并分发（同一指令 5s 内只执行一次）。
     *
     * 一句话期间可能先后出现多条快照（提示语 → 识别中间态 → 识别结果），
     * 从新到旧依次尝试解析，命中第一条就执行；这一轮读完就清空快照，避免下一句话又把旧指令捞出来。
     */
    private fun dispatchCommand() {
        if (!VoiceAssist.commandEnabled(this)) {
            recentTexts.clear()
            return
        }
        val snapshots = ArrayList(recentTexts)
        recentTexts.clear()
        if (sessionText.isBlank() && snapshots.isEmpty()) return
        if (snapshots.isEmpty() && sessionText.isNotBlank()) snapshots.add(sessionText)
        // 只用"非可点击"的正文解析：整屏文字里有按钮/建议词（"导航到北京南站"这类），
        // 拿它们当指令会误触发，宁可这次不执行。
        var usedText = ""
        var command: VoiceCommand? = null
        for (t in snapshots) {
            val c = VoiceCommandParser.parse(t)
            if (c != null) {
                command = c
                usedText = t
                break
            }
        }
        if (command == null) {
            Log.d(TAG, "no command in: ${sessionText.replace('\n', '|')}")
            return
        }
        val cmd = command
        val text = usedText
        val key = cmd.toString()
        val now = SystemClock.elapsedRealtime()
        if (key == lastCommandKey && now - lastCommandAt < COMMAND_COOLDOWN_MS) return
        lastCommandKey = key
        lastCommandAt = now
        Log.i(TAG, "command=$cmd text=${text.replace('\n', '|')}")
        if (cmd is VoiceCommand.SummerMode) {
            pendingSummerModeAnnounce = true
        }
        val handled = VoiceAssistBus.dispatchCommand(cmd)
        if (!handled) {
            // 桌面 Activity 不在（例如导航中停在高德、桌面被回收）：服务兜底执行，
            // 否则指令解析出来了却没人动，用户表现为"导航中没法再发起导航"。
            Log.i(TAG, "no desktop listener, fallback execute: $cmd")
            VoiceCommandFallback.execute(this, cmd)
        }
        // 极端情况下识别完成时语音窗口已经结束，不再等 endRunnable，直接播确认
        if (cmd is VoiceCommand.SummerMode && !VoiceAssistBus.active) {
            announceSummerModeIfPending()
        }
        // 导航类（含结束导航）抢在语音助手自己拉起地图前关掉它
        if (cmd is VoiceCommand.NaviHome || cmd is VoiceCommand.NaviCompany ||
            cmd is VoiceCommand.NaviSearch || cmd is VoiceCommand.NaviStop
        ) {
            closeVoiceWindowSoon()
        } else if (cmd is VoiceCommand.SummerMode) {
            // 夏天模式需要明确回到桌面；语音助手可能吞掉第一次 BACK，再 HOME 兜底。
            // TTS 仍由 endRunnable 在语音窗口真正退出后播报。
            closeSummerVoiceWindowSoon()
        } else if (cmd is VoiceCommand.OpenLauncherSettings) {
            // 收起语音窗口，露出 NUI 的桌面设置弹窗
            closeVoiceWindowSoon()
        } else if ((cmd is VoiceCommand.MusicSearch || cmd is VoiceCommand.MusicPlay) &&
            VoiceMusicSearch.canHandle(this)
        ) {
            // 绑定的是酷我：收起语音窗口，露出酷我界面；
            // 未绑定/绑定其他音乐 App 时什么都不做，也不关语音窗口。
            closeVoiceWindowSoon()
        }
    }

    /** 读取语音窗口里的文字；跳过可点击控件（按钮/建议词），避免把界面文案当成指令 */
    private fun captureText(e: AccessibilityEvent?): String {
        val sb = StringBuilder()
        // 优先读语音窗口自己的根节点，而不是焦点根（高德小窗可能压在顶层）
        val root = voiceRoot()
        if (root != null) collectNode(root, sb, 0)
        if (sb.isBlank() && e != null) {
            e.text.forEach { sb.append(it).append('\n') }
            e.contentDescription?.let { sb.append(it) }
        }
        return sb.toString()
    }

    private fun collectNode(node: AccessibilityNodeInfo, sb: StringBuilder, depth: Int) {
        if (depth > 8 || sb.length > 2000) return
        val viewId = node.viewIdResourceName?.substringAfterLast('/')
        if (viewId != null && viewId in VOICE_HINT_VIEW_IDS) return
        if (!node.isClickable) {
            val text = node.text?.toString()
            if (!text.isNullOrBlank()) sb.append(text).append('\n')
            val desc = node.contentDescription?.toString()
            if (!desc.isNullOrBlank() && desc != text) sb.append(desc).append('\n')
        }
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectNode(child, sb, depth + 1)
        }
    }

    /**
     * 语音助手自己的窗口。
     *
     * 不能只看 rootInActiveWindow：高德导航在后台时会挂一个小窗在最顶层，焦点根是它，
     * 语音界面虽然显示着却拿不到根节点。这里直接从窗口列表按 z 序找语音包的窗口。
     */
    private fun voiceWindow(): android.view.accessibility.AccessibilityWindowInfo? = runCatching {
        windows.firstOrNull { w ->
            val p = w.root?.packageName?.toString()
            p != null && VoiceAssist.isVoiceWindow(p)
        }
    }.getOrNull()

    /** 语音窗口的根节点；窗口列表不可用时退回当前焦点根 */
    private fun voiceRoot(): AccessibilityNodeInfo? {
        val fromWindow = voiceWindow()?.root
        val pkg = fromWindow?.packageName?.toString()
        if (pkg != null && VoiceAssist.isVoiceWindow(pkg)) return fromWindow
        val active = runCatching { rootInActiveWindow }.getOrNull()
        val activePkg = active?.packageName?.toString()
        return if (activePkg != null && VoiceAssist.isVoiceWindow(activePkg)) active else null
    }

    private fun watchTick() {
        // CarPlay 前台探测独立于语音助手功能开关：即使用户关了语音指令，也要检测 CarPlay 进出
        refreshCarPlayForeground()
        if (!VoiceAssist.enabled(this) && !VoiceAssist.commandEnabled(this)) {
            if (VoiceAssistBus.active) handler.post(endRunnable)
            return
        }
        val win = voiceWindow()
        val root = win?.root
        val rootPkg = root?.packageName?.toString()
        val voiceFront = rootPkg != null && VoiceAssist.isVoiceWindow(rootPkg)
        if (voiceFront) {
            voiceMissingSince = 0L
            if (!VoiceAssistBus.active || lastVoicePkg != rootPkg) {
                beginSession(rootPkg)
            } else {
                handler.removeCallbacks(endRunnable)
                val elapsed = System.currentTimeMillis() - activeSince
                if (elapsed < MAX_ACTIVE_MS) handler.postDelayed(endRunnable, MAX_ACTIVE_MS - elapsed)
            }
            if (VoiceAssist.commandEnabled(this) && root != null) {
                val sb = StringBuilder()
                collectNode(root, sb, 0)
                val text = sb.toString().trim()
                if (text.isNotEmpty() && text != lastReadText) {
                    Log.d(TAG, "watch text: ${text.replace('\n', '|')}")
                    applyText(text)
                }
            }
        } else if (VoiceAssistBus.active) {
            // 语音窗口已经不在窗口列表里：等 END_DELAY_MS 确认不是瞬时切换，再结束会话
            val now = System.currentTimeMillis()
            if (voiceMissingSince == 0L) voiceMissingSince = now
            if (now - voiceMissingSince >= END_DELAY_MS) handler.post(endRunnable)
            else if (voiceSessionAlive()) voiceMissingSince = 0L
        }
    }

    /** 只在语音助手仍在前台时发返回，别把已经把别的应用拉到前台的情况误伤 */
    private fun closeVoiceWindowSoon() {
        handler.postDelayed({
            if (!voiceSessionAlive()) {
                Log.i(TAG, "close voice window skipped: already gone")
                return@postDelayed
            }
            performGlobalAction(GLOBAL_ACTION_BACK)
            Log.i(TAG, "close voice window")
        }, CLOSE_VOICE_DELAY_MS)
    }

    /** 夏天模式：先按 BACK 收起语音助手；若它仍停留，再按 HOME 保证回到桌面主界面 */
    private fun closeSummerVoiceWindowSoon() {
        handler.postDelayed({
            if (!voiceSessionAlive()) {
                Log.i(TAG, "summer close voice: already gone")
                return@postDelayed
            }
            val backOk = performGlobalAction(GLOBAL_ACTION_BACK)
            Log.i(TAG, "summer close voice: back=$backOk")
            handler.postDelayed({
                if (!voiceSessionAlive()) return@postDelayed
                val homeOk = performGlobalAction(GLOBAL_ACTION_HOME)
                Log.i(TAG, "summer close voice: still alive, home=$homeOk")
            }, SUMMER_HOME_FALLBACK_MS)
        }, CLOSE_VOICE_DELAY_MS)
    }

    /** 新一轮语音会话：清掉上一轮的文字，避免旧指令被再次捞出来执行 */
    private fun beginSession(pkg: String?) {
        handler.removeCallbacks(finalizeRunnable)
        sessionText = ""
        recentTexts.clear()
        lastCommandKey = null
        lastReadText = ""
        startActive(pkg)
    }

    /** 语音窗口是否还真实存在（焦点根或窗口列表），用于结束判定 */
    private fun voiceSessionAlive(): Boolean {
        if (voiceWindow() != null) return true
        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        return rootPkg != null && VoiceAssist.isVoiceWindow(rootPkg)
    }

    private fun startActive(pkg: String?) {
        handler.removeCallbacks(endRunnable)
        lastVoicePkg = pkg
        if (!VoiceAssistBus.active) {
            activeSince = System.currentTimeMillis()
            Log.d(TAG, "voice start: $pkg")
            VoiceAssistBus.setActive(true)
        } else if (activeSince == 0L) {
            activeSince = System.currentTimeMillis()
        }
        val elapsed = System.currentTimeMillis() - activeSince
        handler.postDelayed(endRunnable, (MAX_ACTIVE_MS - elapsed).coerceAtLeast(END_DELAY_MS))
    }

    private fun resetCarPlayState() {
        lastCarPlayOnTop = false
        voiceActiveOnCarPlay = false
        dockHideRetryCount = 0
        handler.removeCallbacks(dockHideShowRunnable)
        dismissDockHideOverlay()
    }

    override fun onInterrupt() {
        VoiceAssistBus.setBackHandler(null)
        handler.removeCallbacks(watchRunnable)
        handler.removeCallbacks(endRunnable)
        handler.removeCallbacks(finalizeRunnable)
        handler.removeCallbacks(carPlayRefreshRunnable)
        resetCarPlayState()
        CarPlaySession.updateForeground(false)
        if (VoiceAssistBus.active) VoiceAssistBus.setActive(false)
    }

    override fun onDestroy() {
        VoiceAssistBus.setBackHandler(null)
        handler.removeCallbacks(watchRunnable)
        handler.removeCallbacks(endRunnable)
        handler.removeCallbacks(finalizeRunnable)
        handler.removeCallbacks(carPlayRefreshRunnable)
        resetCarPlayState()
        CarPlaySession.updateForeground(false)
        if (VoiceAssistBus.active) VoiceAssistBus.setActive(false)
        super.onDestroy()
    }
}