package com.nui.launcher.voice

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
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
        private val CLOSE_VOICE_DELAYS_MS = longArrayOf(120, 260, 450, 700, 1000)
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

    private val endRunnable = Runnable {
        if (!VoiceAssistBus.active) return@Runnable
        Log.d(TAG, "voice end")
        activeSince = 0L
        lastVoicePkg = null
        VoiceAssistBus.setActive(false)
    }

    private val finalizeRunnable = Runnable { dispatchCommand() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        VoiceAssistBus.setBackHandler { performGlobalAction(GLOBAL_ACTION_BACK) }
        // 前台探测：只认应用窗口，忽略自家的悬浮窗/弹窗事件干扰
        VoiceAssistBus.setForegroundProbe { pkg -> appWindowVisible(pkg) }
        Log.d(
            TAG,
            "service connected, hideFloat=${VoiceAssist.enabled(this)}, commands=${VoiceAssist.commandEnabled(this)}",
        )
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
                if (!VoiceAssist.enabled(this) && !VoiceAssist.commandEnabled(this)) {
                    if (VoiceAssistBus.active) handler.post(endRunnable)
                    return
                }
                if (VoiceAssist.isVoiceWindow(pkg)) {
                    // 新一轮语音：清掉上一轮的文字
                    handler.removeCallbacks(finalizeRunnable)
                    sessionText = ""
                    recentTexts.clear()
                    lastCommandKey = null
                    startActive(pkg)
                } else if (VoiceAssistBus.active) {
                    // 有新窗口顶上来（回到桌面/别的应用）：语音界面已经退了
                    handler.removeCallbacks(endRunnable)
                    handler.postDelayed(endRunnable, END_DELAY_MS)
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (VoiceAssistBus.active && pkg != null && pkg == lastVoicePkg) {
                    // 语音界面还在更新（识别文字变化/动效），刷新超时时间
                    handler.removeCallbacks(endRunnable)
                    val elapsed = System.currentTimeMillis() - activeSince
                    if (elapsed < MAX_ACTIVE_MS) handler.postDelayed(endRunnable, MAX_ACTIVE_MS - elapsed)
                    // 文字变化：记下当前界面文字，等它停下来再解析
                    if (VoiceAssist.commandEnabled(this)) onVoiceTextChanged(e)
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
    private fun onVoiceTextChanged(e: AccessibilityEvent) {
        val text = captureText(e).trim()
        if (text.isEmpty()) return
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
        VoiceAssistBus.dispatchCommand(cmd)
        // 导航类：抢在语音助手拉起百度地图之前，把它自己的界面关掉
        if (cmd is VoiceCommand.NaviHome || cmd is VoiceCommand.NaviCompany ||
            cmd is VoiceCommand.NaviSearch
        ) {
            closeVoiceWindowSoon()
        }
    }

    /** 读取语音窗口里的文字；跳过可点击控件（按钮/建议词），避免把界面文案当成指令 */
    private fun captureText(e: AccessibilityEvent): String {
        val sb = StringBuilder()
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root != null) {
            val rootPkg = root.packageName?.toString()
            // 只读语音助手自己的窗口，别把桌面/别的应用文字当成指令
            if (rootPkg == null || rootPkg == VoiceAssist.VOICE_PACKAGE) {
                collectNode(root, sb, 0)
            }
        }
        if (sb.isBlank()) {
            e.text.forEach { sb.append(it).append('\n') }
            e.contentDescription?.let { sb.append(it) }
        }
        return sb.toString()
    }

    private fun collectNode(node: AccessibilityNodeInfo, sb: StringBuilder, depth: Int) {
        if (depth > 8 || sb.length > 2000) return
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

    /** 只在语音助手仍在前台时发返回，别把已经把别的应用拉到前台的情况误伤 */
    private fun closeVoiceWindowSoon() {
        CLOSE_VOICE_DELAYS_MS.forEach { delay ->
            handler.postDelayed({
                if (VoiceAssistBus.currentPackage == VoiceAssist.VOICE_PACKAGE) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    Log.i(TAG, "close voice window (+${delay}ms)")
                }
            }, delay)
        }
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

    override fun onInterrupt() {
        VoiceAssistBus.setBackHandler(null)
        handler.removeCallbacks(endRunnable)
        handler.removeCallbacks(finalizeRunnable)
        if (VoiceAssistBus.active) VoiceAssistBus.setActive(false)
    }

    override fun onDestroy() {
        VoiceAssistBus.setBackHandler(null)
        handler.removeCallbacks(endRunnable)
        handler.removeCallbacks(finalizeRunnable)
        if (VoiceAssistBus.active) VoiceAssistBus.setActive(false)
        super.onDestroy()
    }
}