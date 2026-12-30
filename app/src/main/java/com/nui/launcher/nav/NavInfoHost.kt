package com.nui.launcher.nav

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.nui.launcher.BuildConfig
import com.nui.launcher.car.CarPlaySession
import com.nui.launcher.R
import com.nui.launcher.voice.NuiTts
import org.json.JSONArray
import org.json.JSONObject

/**
 * 导航/巡航信息显示。同一时刻驱动两套卡片：
 *  - page0（桌面右侧面板，[Refs.page]=1）：导航/巡航中替换"回家/公司/收藏"按钮区；
 *  - 负一屏（[Refs.page]=0）：悬浮于底部横条上方居中，复用同一份 view_nav_info 布局。
 * 两套卡片内部 view id 相同，各自在容器内 findViewById，互不冲突；数据/模式/语音只有一份。
 *
 * 监听高德车机版广播：
 * - 10019：导航/巡航状态（权威判据）
 *   - EXTRA_STATE=8 → 导航中；9 → 导航结束（恢复按钮区）
 *   - EXTRA_STATE=24 → 巡航进入；25 → 巡航退出（恢复按钮区）
 * - 10001：导航/巡航信息
 *   - NEW_ICON/ICON：转向图标编号（2~20，映射 sou{N}_night_a530 资源）
 *   - endPOIName：终点名称；ROUTE_REMAIN_TIME_AUTO/DIS_AUTO：全程剩余
 *   - CAMERA_DIST / CAMERA_SPEED：电子眼距离 / 测速限速
 *   - EXIT_NAME_INFO / EXIT_DIRECTION_INFO：高速出口
 *   - CUR_SPEED / LIMITED_SPEED：当前速度 / 限速
 *   - ROAD_TYPE / SAPA_DIST_AUTO / SAPA_NAME / SAPA_NUM：服务区（仅高速）
 * - 60073：红绿灯数据（巡航模式 lightsData 多方向，取第一个=最近的显示）
 *
 * 显示策略：
 * - 导航中（ICON≠0 或 STATE=8）：显示导航卡（终点+全程 / 电子眼 / 出口 / 速度 / 服务区）
 * - 巡航中（ICON=0 且 STATE=24）：显示巡航卡（当前速度大字 / 最近测速 / 最近红绿灯）
 * - 超速检测：巡航下 CUR_SPEED > LIMITED_SPEED 时语音提醒 + 速度变红
 * - 变灯提醒：由 TrafficLightMonitor 负责（速度≤20km/h 时红灯倒计时≤3s 语音提醒）
 */
class NavInfoHost(
    private val context: Context,
    private val overlay: View,
) {
    companion object {
        private const val TAG = "NUI.NavInfo"
        private const val ACTION_SEND = "AUTONAVI_STANDARD_BROADCAST_SEND"
        private const val ACTION_RECV = "AUTONAVI_STANDARD_BROADCAST_RECV"
        private const val KEY_TYPE_NAV_STATE = 10019
        private const val KEY_TYPE_NAVI_INFO = 10001
        private const val KEY_TYPE_TRAFFIC_LIGHT = 60073
        private const val KEY_TYPE_TMC = 13011
        /** 向高德下发昼夜外观：10048 + EXTRA_DAY_NIGHT_MODE（0=自动，1=白天，2=夜间） */
        private const val KEY_TYPE_DAY_NIGHT_MODE = 10048
        private const val EXTRA_DAY_NIGHT_MODE = "EXTRA_DAY_NIGHT_MODE"
        private const val NAV_STATE_NAVIGATING = 8
        private const val NAV_STATE_NAV_EXIT = 9
        // 10019 状态表（参考 Navi-Link 实测）：25=巡航结束（退出巡航界面）；46/47 实车不可靠，已弃用
        private const val NAV_STATE_CRUISE_END = 25
        /** 限速摄像头语音播报距离（米） */
        private const val CAMERA_VOICE_DIST = 700
        /** 昼夜外观轮询间隔（毫秒）：60 秒 */
        private const val DAY_NIGHT_POLL_MS = 60_000L

        // ---------- 红绿灯语音状态（进程级共享） ----------
        // 桌面可能同时存在多个 MainActivity 实例（各持一份 NavInfoHost、各注册一个 receiver），
        // 同一帧 60073 会被处理多次。这些状态放在 companion 里全局共享，
        // 保证同一路口的提醒只播一次（UI 渲染仍由各实例各自负责）。
        private var cueDone = false       // 本轮倒计时的"注意即将变灯"是否已播
        private var lastCueAt = 0L        // 上次播报时间（20 秒冷却，防止倒计时抖动重播）
        private var lastVoiceJson: String? = null  // 上一帧已播报的灯数据（进程级去重）
        private var lastVoiceAt = 0L
    }

    /** 一套导航/巡航卡的视图引用（page0 或负一屏各一份）。[page] 为该卡片所在 ViewPager2 页索引。
     *  [showLights]：该卡片是否负责渲染红绿灯胶囊。桌面巡航卡本身不显示（改由音乐区上方的
     *  独立灯条显示），避免同一组灯上下重复出现。 */
    private class Refs(
        val root: View,
        val page: Int,
        val showLights: Boolean = false,
        /** 窄容器（负一屏底部横条空间有限）：无论灯数多少都用紧凑胶囊 */
        val compactLights: Boolean = false,
    ) {
        val turn: ImageView? = root.findViewById(R.id.navInfoTurn)
        val dest: TextView? = root.findViewById(R.id.navInfoDest)
        val eta: TextView? = root.findViewById(R.id.navInfoEta)
        val camera: ViewGroup? = root.findViewById(R.id.navInfoCamera)
        val exit: TextView? = root.findViewById(R.id.navInfoExit)
        val tmc: TextView? = root.findViewById(R.id.navInfoTmc)
        val speed: TextView? = root.findViewById(R.id.navSpeedCircle)
        val limit: TextView? = root.findViewById(R.id.navLimitCircle)
        val navBlock: View? = root.findViewById(R.id.navInfoNavBlock)
        val cruiseBlock: View? = root.findViewById(R.id.navInfoCruiseBlock)
        val cruiseSpeed: TextView? = root.findViewById(R.id.cruiseSpeed)
        val cruiseLimit: TextView? = root.findViewById(R.id.cruiseLimit)
        val cruiseCamOther: ViewGroup? = root.findViewById(R.id.cruiseCamOther)
        val cruiseLight: LinearLayout? = root.findViewById(R.id.cruiseLight)
        /** 负一屏底栏的速度/限速：与灯条同处 minusBar，但不在 root 子树内，需从父容器查找 */
        private val barParent: ViewGroup? = root.parent as? ViewGroup
        val dockSpeedBox: View? = barParent?.findViewById(R.id.minusSpeedBox)
        val dockSpeed: TextView? = barParent?.findViewById(R.id.minusSpeed)
        val dockLimit: TextView? = barParent?.findViewById(R.id.minusLimit)
        // 天气整行（时间下方：透明底图标 + 文字）仅 page0 右侧面板存在（导航时占用其位置）；负一屏树内无此 id → null
        val weather: View? = (root.parent as? ViewGroup)?.findViewById(R.id.weatherRow)
    }

    /** 当前已附加的全部卡片（仅桌面页 page=1；负一屏不显示导航信息） */
    private val refs = ArrayList<Refs>()

    // 模式：NONE=普通桌面 / NAVI=导航 / CRUISE=巡航
    private enum class Mode { NONE, NAVI, CRUISE }
    private var mode = Mode.NONE
    private var currentPage = 1   // 启动后默认落在桌面页（page=1）
    /** 高德广播接收器是否已注册（CarPlay 前台时注销，回 NUI 时重新注册） */
    private var receiverRegistered = false
    /** CarPlay 界面在前台：暂停接收高德巡航广播，避免红绿灯/限速等 TTS 与卡片刷新 */
    private var carPlayActive = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // ==================== 疲劳驾驶提醒 ====================
    // 进入导航/巡航（驾驶态）开始计时：连续 90 分钟语音提醒注意休息，
    // 共 3 次（每次间隔 2 分钟），3 次后重置计时进入下一轮。NAVI/CRUISE 都算驾驶。
    private val FATIGUE_FIRST_MS = 90 * 60 * 1000L
    private val FATIGUE_INTERVAL_MS = 2 * 60 * 1000L
    private val FATIGUE_REMIND_TIMES = 3
    private var drivingStartTime = 0L
    private var fatigueRemindCount = 0
    private val fatigueHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val fatigueRunnable = Runnable {
        speakFatigueRemind()
        fatigueRemindCount++
        if (fatigueRemindCount >= FATIGUE_REMIND_TIMES) {
            // 3 次提醒完成：重置计时，进入下一轮（重新 90 分钟）
            drivingStartTime = SystemClock.elapsedRealtime()
            fatigueRemindCount = 0
            Log.i(TAG, "疲劳提醒：3 次完成，重置新一轮 90 分钟计时")
        }
        scheduleFatigueRemind()
    }

    // 三按钮（回家/公司/收藏）：只作用于 page0。从 overlay 父容器动态查找——page0 由 ViewPager2
    // 管理，ViewHolder 重建后旧引用会失效，必须每次从当前视图树获取
    private fun navButton(id: Int): View? = (overlay.parent as? ViewGroup)?.findViewById(id)
    private val navButtonIds = listOf(R.id.btnNavHome, R.id.btnNavCompany, R.id.btnNavFavorite)

    // 巡航状态（供超速/变灯判断）
    private var curSpeed = 0
    private var limitedSpeed = 0
    // 巡航限速：车机巡航广播 LIMITED_SPEED 恒为 50（高德巡航默认值，不可信），
    // 巡航超速判断/播报改用测速点 CAMERA_SPEED；LIMITED_SPEED 仅导航卡使用
    private var cruiseLimit = 0
    private var overspeedAlerted = false   // 超速去重
    // 限速摄像头语音播报状态：距离 <=700m 时仅播报一次 → 通过后语音提示已通过
    private var camTracked = false         // 当前是否在跟踪限速摄像头
    private var camAnnounced = false       // 本轮已播报
    private var camLastDist = 0            // 上一帧摄像头距离（用于识别新摄像头）
    private var tts: NuiTts? = null

    // 红绿灯数据断流：高德只在有灯的路段约 1Hz 发 60073；超过该时长没收到 → 隐藏旧灯态
    private val lightHideHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // 多灯聚合：一个路口 size>1 时，高德按 index 分多条广播下发，需要按组暂存后一起渲染
    private val pendingLights = HashMap<Int, JSONObject>()
    /** 红绿灯残留检测：红灯倒计时必然每秒递减，若连续 FREEZE_TIMEOUT_MS 内容完全不变，
     *  说明高德在灯已过后仍在发同一帧（残留），直接隐藏而不是等断流。 */
    private val FREEZE_TIMEOUT_MS = 3_000L
    private var lastLightSig = ""
    private var lastLightSigAt = 0L
    private var pendingSize = 0
    private var pendingAt = 0L
    private var pendingFirstAt = 0L
    private val LIGHT_TIMEOUT_MS = 5_000L
    private val lightHideRunnable = Runnable {
        refs.forEach {
            it.cruiseLight?.visibility = View.GONE
            if (it.showLights) it.root.visibility = View.GONE
        }
        cueDone = false
        Log.i(TAG, "红绿灯数据断流，隐藏灯态")
    }

    // 数据断流看门狗：导航/巡航态下超过该时长收不到任何 10001/10019 → 恢复按钮区
    private val watchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val DATA_TIMEOUT_MS = 15_000L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val kt = intent?.getIntExtra("KEY_TYPE", -1)
            if (kt == KEY_TYPE_TRAFFIC_LIGHT) {
                // 高德 1Hz 发帧，release 包不打：字符串拼接与写日志都在 release 裁掉
                if (BuildConfig.DEBUG) Log.d(TAG, "60073 到达 NUI: extras=${dumpExtras(intent)}")
            }
            when (kt) {
                KEY_TYPE_NAV_STATE -> handleNavState(intent!!)
                KEY_TYPE_NAVI_INFO -> handleNaviInfo(intent!!)
                KEY_TYPE_TRAFFIC_LIGHT -> handleTrafficLight(intent!!)
                KEY_TYPE_TMC -> handleTmc(intent!!)
            }
        }
    }

    fun start() {
        refs.clear()
        refs.add(Refs(overlay, 1))
        tts = NuiTts(context)
        carPlayActive = CarPlaySession.isForeground
        if (carPlayActive) {
            // CarPlay 已在前台：不注册广播接收器，并保持高德巡航静音，避免高德自己播报巡航提示
            setAmapCruiseMute(true)
        } else {
            registerNavReceiver()
        }
        // 启动 2s 后主动查询：12404 导航状态 + 13030 昼夜模式，结果都通过 10019 返回
        mainHandler.postDelayed({
            if (!carPlayActive) {
                queryNavState()
                queryDayNight()
            }
        }, 2000L)
        // 昼夜外观周期轮询兜底：高德车机版会随位置/时间动态切换昼夜外观（进隧道、日出日落等），
        // 被动广播（10019 37/38）可能漏发或时机错过（如启动时高德未运行），周期性主动查询保证
        // FOLLOW_MAP 持续跟随。13030 查询轻量，60s 一次无压力。
        mainHandler.postDelayed(dayNightPoller, DAY_NIGHT_POLL_MS)
        Log.i(TAG, "导航/巡航信息显示已启动（卡片数=${refs.size}，carPlay=$carPlayActive）")
    }

    private fun registerNavReceiver() {
        if (receiverRegistered) return
        context.registerReceiver(receiver, IntentFilter(ACTION_SEND))
        receiverRegistered = true
    }

    private fun unregisterNavReceiver() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(receiver) }
        receiverRegistered = false
    }

    /**
     * CarPlay 界面进入/退出前台。
     *
     * 进入时注销高德广播接收器（不再处理 10019/10001/60073/13011 的巡航卡片与 TTS），
     * 同时主动发送 10047 让高德自身巡航播报保持静音（否则 NUI 不收广播后无人再发静音，
     * 高德原生巡航语音可能在 CarPlay 期间冒出来）。退出时重新注册并主动查询一次状态；
     * 导航/音乐不在这里恢复，由用户自己操作。
     */
    fun setCarPlayActive(active: Boolean) {
        if (carPlayActive == active) return
        carPlayActive = active
        if (active) {
            unregisterNavReceiver()
            stopDataWatchdog()
            lightHideHandler.removeCallbacks(lightHideRunnable)
            pendingLights.clear()
            tts?.stop()
            setAmapCruiseMute(true)
            Log.i(TAG, "CarPlay 前台：停止接收高德广播，巡航语音暂停")
        } else {
            registerNavReceiver()
            // 进入 CarPlay 时强制发过静音；回到 NUI 时只有仍在巡航才继续静音（NUI 自己播报），
            // 其余情况恢复高德原始巡航语音。
            if (mode != Mode.CRUISE) setAmapCruiseMute(false)
            if (mode != Mode.NONE) resetDataWatchdog()
            queryNavState()
            queryDayNight()
            Log.i(TAG, "回到 NUI：恢复接收高德广播，当前模式=${mode.name}")
        }
    }

    /** 附加红绿灯条（该块负责渲染胶囊；桌面巡航卡不再显示同一组灯）。
     *  [page]：所在页索引，负一屏=0、桌面=1。 */
    fun attachLightBar(view: View, page: Int = 1) {
        refs.removeAll { it.page == page && it.showLights }
        refs.add(Refs(view, page, showLights = true))
        syncRefsState()
    }

    /** 负一屏底部快捷横条里的灯条：绑定负一屏 ViewHolder、或切到负一屏时调用。
     *  重复调用只保留最新 View（旧 View 可能已随 ViewHolder 回收脱离窗口树）。 */
    fun attachMinusLightBar(view: View?) {
        refs.removeAll { it.page == 0 && it.showLights }
        // 负一屏底栏要同时放快捷圆、音乐卡和进度条，灯条一律用紧凑胶囊，避免把进度条挤没
        if (view != null) refs.add(Refs(view, 0, showLights = true, compactLights = true))
        syncRefsState()
    }

    /** 桌面页的 ViewHolder 被回收/重建后重新绑定：旧 View 已脱离窗口树，
     *  必须换成新 View，否则导航卡和红绿灯继续渲染到废弃布局（页面上什么都看不到）。
     *  只重建桌面页的卡片，负一屏的灯条 ref 保留（否则桌面重绑会把负一屏灯条一起清掉）。 */
    fun rebind(overlayView: View, lightBar: View?) {
        refs.removeAll { it.page != 0 }
        refs.add(Refs(overlayView, 1))
        if (lightBar != null) refs.add(Refs(lightBar, 1, showLights = true))
        syncRefsState()
    }

    /** 导航/巡航激活时回调（用于取消闲置自动进入负一屏计时等） */
    var onNavActive: (() -> Unit)? = null
    /** 导航/巡航结束时回调（用于重新安排闲置自动进入负一屏计时等） */
    var onNavInactive: (() -> Unit)? = null

    /** 把当前模式/可见性/数据块状态同步到所有卡片（附加新卡片或重建后调用） */
    private fun syncRefsState() {
        refs.forEach { r ->
            r.turn?.visibility = View.GONE
            r.navBlock?.visibility = if (mode == Mode.NAVI) View.VISIBLE else View.GONE
            r.cruiseBlock?.visibility = if (mode == Mode.CRUISE) View.VISIBLE else View.GONE
            // 红绿灯胶囊只由灯条负责（showLights），且只在巡航态显示；其余一律隐藏
            if (mode != Mode.CRUISE || !r.showLights) r.cruiseLight?.visibility = View.GONE
            renderDockSpeed(r, curSpeed, if (mode == Mode.CRUISE) cruiseLimit else limitedSpeed)
            r.root.visibility = when {
                // 灯条是独立容器：只在巡航 + 有灯数据时占位，导航/无数据时不留下空白条
                r.showLights -> if (mode == Mode.CRUISE && currentPage == r.page) View.VISIBLE else View.GONE
                mode != Mode.NONE && currentPage == r.page -> View.VISIBLE
                else -> View.GONE
            }
        }
    }

    /** 周期查询高德昼夜外观（13030），保证 FOLLOW_MAP 持续跟随高德外观变化 */
    private val dayNightPoller = object : Runnable {
        override fun run() {
            if (!carPlayActive) queryDayNight()
            mainHandler.postDelayed(this, DAY_NIGHT_POLL_MS)
        }
    }

    /** 高德巡航播报临时静音：10047 EXTRA_CASUAL_MUTE（进巡航静音，退巡航/导航恢复）。
     *  对齐实测用法（CSDN/am 命令）：显式指定 AmapAutoBroadcastReceiver、只带 EXTRA_CASUAL_MUTE；
     * 部分高德版本 receiver 类名可能不同，隐式 action 版本兜底双发（静音幂等，重复无害）。 */
    private fun setAmapCruiseMute(mute: Boolean) {
        val v = if (mute) 1 else 0
        val intents = listOf(
            Intent().apply {
                setClassName("com.autonavi.amapauto", "com.autonavi.amapauto.adapter.internal.AmapAutoBroadcastReceiver")
                action = ACTION_RECV
                putExtra("KEY_TYPE", 10047)
                putExtra("EXTRA_CASUAL_MUTE", v)
                putExtra("SOURCE_APP", context.packageName)
            },
            Intent(ACTION_RECV).apply {
                putExtra("KEY_TYPE", 10047)
                putExtra("EXTRA_CASUAL_MUTE", v)
                putExtra("SOURCE_APP", context.packageName)
            },
        )
        intents.forEach { q -> runCatching { context.sendBroadcast(q) } }
        Log.i(TAG, if (mute) "高德巡航播报临时静音(10047 显式+隐式)" else "高德巡航播报恢复(10047 显式+隐式)")
    }

    /** SYSTEM 模式随系统深浅主动设置高德外观：1=白天（浅色），2=夜间（深色）。
     *  对齐高德车机版协议：显式指定 AmapAutoBroadcastReceiver + 隐式 action 兜底双发。
     *  高德 9.5 已实测：收到后立即切换地图配色，并可能回发 10019 EXTRA_STATE=37/38。 */
    fun setAmapDayNightMode(mode: Int) {
        val intents = listOf(
            Intent().apply {
                setClassName("com.autonavi.amapauto", "com.autonavi.amapauto.adapter.internal.AmapAutoBroadcastReceiver")
                action = ACTION_RECV
                putExtra("KEY_TYPE", KEY_TYPE_DAY_NIGHT_MODE)
                putExtra(EXTRA_DAY_NIGHT_MODE, mode)
                putExtra("SOURCE_APP", context.packageName)
            },
            Intent(ACTION_RECV).apply {
                putExtra("KEY_TYPE", KEY_TYPE_DAY_NIGHT_MODE)
                putExtra(EXTRA_DAY_NIGHT_MODE, mode)
                putExtra("SOURCE_APP", context.packageName)
            },
        )
        intents.forEach { q -> runCatching { context.sendBroadcast(q) } }
        Log.i(TAG, "已向高德下发昼夜外观(10048 mode=$mode 显式+隐式)")
    }

    /** 主动查询导航状态：12404 EXTRA_REQUEST_AUTO_STATE=1 → 高德回 10019 STATE=8/9 */
    fun queryNavState() {
        val q = Intent(ACTION_RECV).apply {
            putExtra("KEY_TYPE", 12404)
            putExtra("EXTRA_REQUEST_AUTO_STATE", 1)
            putExtra("SOURCE_APP", context.packageName)
        }
        runCatching { context.sendBroadcast(q) }
            .onSuccess { Log.i(TAG, "已主动查询导航状态(12404)") }
    }

    /** 主动查询昼夜模式：13030 → 高德回 10019 EXTRA_STATE=37/38 */
    fun queryDayNight() {
        val q = Intent(ACTION_RECV).apply {
            putExtra("KEY_TYPE", 13030)
            putExtra("SOURCE_APP", context.packageName)
        }
        runCatching { context.sendBroadcast(q) }
            .onSuccess { Log.i(TAG, "已向高德查询昼夜模式(13030)") }
    }

    /** 外观切换时调用：导航卡背景是深蓝黑实色卡片，内部文字固定白色/浅蓝，不随外观 */
    fun applyTheme() {
        refs.forEach { it.turn?.setColorFilter(0xFFFFFFFF.toInt(), android.graphics.PorterDuff.Mode.SRC_IN) }
        Log.i(TAG, "导航/巡航卡固定深色底白字（不随外观）")
    }

    fun stop() {
        stopDataWatchdog()
        mainHandler.removeCallbacks(dayNightPoller)
        mainHandler.removeCallbacksAndMessages(null)
        unregisterNavReceiver()
        tts = null
        Log.i(TAG, "导航/巡航信息显示已停止")
    }

    // ---------- 10019 状态 ----------

    private fun handleNavState(intent: Intent) {
        val state = intent.getIntExtra("EXTRA_STATE", -1)
        when (state) {
            // 8：导航中（权威导航判据）
            NAV_STATE_NAVIGATING -> setMode(Mode.NAVI)
            // 9：导航结束（回桌面）。仅结束导航态：巡航中收到 STATE=9（高德巡航下
            // 12404 查询即返回 9，会被周期性查询误杀巡航），巡航退出靠 STATE=25 / 看门狗
            NAV_STATE_NAV_EXIT -> {
                if (mode == Mode.NAVI) setMode(Mode.NONE)
            }
            // 25：巡航结束（退出巡航界面）
            NAV_STATE_CRUISE_END -> {
                if (mode == Mode.CRUISE) setMode(Mode.NONE)
            }
        }
        // 路口大图状态（无图片内容，仅状态）1=显示 0=消失
        if (intent.hasExtra("EXTRA_CROSS_MAP")) {
            Log.i(TAG, "路口大图: ${if (intent.getIntExtra("EXTRA_CROSS_MAP", 0) == 1) "显示" else "消失"}")
        }
    }

    /** 页面切换回调：0=负一屏，1=桌面页，其它=应用列表页。每套卡片只在自己所在页可见 */
    fun onPageChanged(page: Int) {
        currentPage = page
        refs.forEach { r ->
            r.root.visibility =
                if (mode != Mode.NONE && page == r.page) View.VISIBLE else View.GONE
            // 负一屏底栏速度/限速：随页面切换显示或隐藏（速度块不在灯条 root 子树内）
            renderDockSpeed(r, curSpeed, if (mode == Mode.CRUISE) cruiseLimit else limitedSpeed)
        }
        Log.i(TAG, "onPageChanged page=$page 卡片=${refs.joinToString { "p${it.page}=vis${it.root.visibility}" }}")
    }

    private fun setMode(newMode: Mode) {
        if (mode == newMode) return
        val old = mode
        mode = newMode
        // 退出驾驶态：底栏速度圈常驻显示，无数据即 0
        if (newMode == Mode.NONE) {
            curSpeed = 0
            limitedSpeed = 0
            cruiseLimit = 0
        } else if (old == Mode.CRUISE) {
            cruiseLimit = 0
        }
        // 高德巡航播报静音：进入巡航时让高德闭嘴，由 NUI 负责红绿灯语音提醒；
        // 退出巡航（含转导航）恢复高德播报。
        if (newMode == Mode.CRUISE && old != Mode.CRUISE) setAmapCruiseMute(true)
        if (old == Mode.CRUISE && newMode != Mode.CRUISE) setAmapCruiseMute(false)
        Log.i(TAG, "模式: ${old.name} -> ${newMode.name}")
        val active = newMode != Mode.NONE
        if (active) onNavActive?.invoke()       // 进入导航/巡航：取消闲置计时
        else onNavInactive?.invoke()            // 退出导航/巡航：重新安排闲置计时
        // 疲劳提醒：进入驾驶态开始计时，退出驾驶态停止/重置
        val wasDriving = old == Mode.NAVI || old == Mode.CRUISE
        val nowDriving = newMode == Mode.NAVI || newMode == Mode.CRUISE
        if (!wasDriving && nowDriving) {
            drivingStartTime = SystemClock.elapsedRealtime()
            fatigueRemindCount = 0
            scheduleFatigueRemind()
        } else if (wasDriving && !nowDriving) {
            stopFatigueRemind()
        }
        // page0：导航时三按钮让位给导航卡（全屏信息）；巡航保留三按钮，巡航卡显示在其下方。
        // 负一屏横条按钮不与卡片抢位置，保持不变。
        val curButtons = navButtonIds.mapNotNull { navButton(it) }
        curButtons.forEach { it.visibility = if (newMode == Mode.NAVI) View.GONE else View.VISIBLE }
        // 两套卡片：导航/巡航内容块互斥 + 可见性跟随当前页
        refs.forEach { r ->
            r.navBlock?.visibility = if (newMode == Mode.NAVI) View.VISIBLE else View.GONE
            r.cruiseBlock?.visibility = if (newMode == Mode.CRUISE) View.VISIBLE else View.GONE
            r.root.visibility = when {
                r.showLights -> if (newMode == Mode.CRUISE && currentPage == r.page) View.VISIBLE else View.GONE
                active && currentPage == r.page -> View.VISIBLE
                else -> View.GONE
            }
            renderDockSpeed(r, curSpeed, if (newMode == Mode.CRUISE) cruiseLimit else limitedSpeed)
            // 占用天气区域（仅 page0 有 weather）：隐藏天气文字；退出恢复
            r.weather?.visibility = if (active) View.GONE else View.VISIBLE
            if (!active || !r.showLights) r.cruiseLight?.visibility = View.GONE
        }
        // 退出巡航/导航：取消红绿灯断流隐藏计时
        if (!active) lightHideHandler.removeCallbacks(lightHideRunnable)
        if (!active) {
            overspeedAlerted = false
            stopDataWatchdog()
        }
        if (active) resetDataWatchdog() else stopDataWatchdog()
    }

    /** MainActivity 更新天气时调用：导航/巡航中返回 true 则不显示天气文字（区域被占用） */
    fun isNavActive(): Boolean = mode != Mode.NONE

    /** 是否处于导航中（不含巡航）：用于决定是否阻止自动进入负一屏。
     *  巡航仍允许自动进入负一屏（巡航卡显示在负一屏上，不冲突）。 */
    fun isNavigating(): Boolean = mode == Mode.NAVI

    // ==================== 疲劳驾驶提醒 ====================
    private fun isDriving(): Boolean = mode == Mode.NAVI || mode == Mode.CRUISE

    /** 安排下一次疲劳提醒：第一次 90 分钟，之后每次 +2 分钟（共 3 次） */
    private fun scheduleFatigueRemind() {
        fatigueHandler.removeCallbacks(fatigueRunnable)
        if (!isDriving()) return
        val target = drivingStartTime + FATIGUE_FIRST_MS + fatigueRemindCount * FATIGUE_INTERVAL_MS
        val delay = (target - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        fatigueHandler.postDelayed(fatigueRunnable, delay)
        Log.i(TAG, "疲劳提醒：${delay / 1000}s 后第 ${fatigueRemindCount + 1} 次提醒")
    }

    private fun stopFatigueRemind() {
        fatigueHandler.removeCallbacks(fatigueRunnable)
        fatigueRemindCount = 0
        Log.i(TAG, "疲劳提醒：退出驾驶态，停止计时")
    }

    private fun speakFatigueRemind() {
        if (carPlayActive) {
            Log.i(TAG, "CarPlay 前台：跳过 NUI 疲劳提醒")
            return
        }
        Log.i(TAG, "疲劳提醒：已连续驾驶 ${FATIGUE_FIRST_MS / 60000} 分钟，语音提醒注意休息")
        runCatching {
            NuiTts(context).speak("主人，您已连续驾驶一个半小时，请注意休息")
        }
    }

    /** 看门狗：每次收到导航数据重置 15s 计时，超时自动恢复按钮区 */
    private val watchdog = Runnable {
        Log.i(TAG, "看门狗超时：15s 无导航/巡航数据，恢复按钮区")
        setMode(Mode.NONE)
    }
    private fun resetDataWatchdog() {
        watchdogHandler.removeCallbacks(watchdog)
        watchdogHandler.postDelayed(watchdog, DATA_TIMEOUT_MS)
    }

    private fun stopDataWatchdog() {
        watchdogHandler.removeCallbacks(watchdog)
    }

    // ---------- 10001 导航/巡航信息 ----------

    private fun handleNaviInfo(intent: Intent) {
        // 模式判据（对齐 Navi-Link 实测方式）：
        // - ICON≠0（NEW_ICON 优先，ICON 兜底）：有转向引导 → 导航模式
        // - ICON=0：巡航数据。非导航模式下进入/更新巡航；导航模式下忽略巡航数据（不打断导航，
        //   导航活跃只由 ICON≠0 定义，导航结束由 STATE=9 或导航看门狗处理）
        // - 巡航结束：10019 STATE=25
        var icon = intent.getIntExtra("NEW_ICON", 0)
        if (icon == 0) icon = intent.getIntExtra("ICON", 0)

        // 速度/限速：导航和巡航都更新（超速检测）
        val speed = intent.getIntExtra("CUR_SPEED", 0)
        val limited = intent.getIntExtra("LIMITED_SPEED", 0)
        // 0 也写回：速度数据断流/退出驾驶后底栏速度圈显示 0，而不是停在旧值
        if (intent.hasExtra("CUR_SPEED")) curSpeed = speed
        if (intent.hasExtra("LIMITED_SPEED")) limitedSpeed = limited

        if (icon == 0) {
            when (mode) {
                Mode.NAVI -> {
                    // 导航中忽略巡航广播（双高德共存时不打断导航）；仅更新速度/限速/电子眼供导航卡
                    refs.forEach { r ->
                        updateCamera(intent, r.camera)
                        renderNavSpeed(r, curSpeed, limitedSpeed)
                    }
                    resetDataWatchdog()
                    checkOverspeed()
                }
                else -> {
                    // ICON=0 → 巡航数据：进入或更新巡航卡
                    if (mode != Mode.CRUISE) {
                        setMode(Mode.CRUISE)
                        Log.i(TAG, "巡航进入: ICON=0")
                    }
                    refs.forEach { updateCruise(it, intent) }
                    // 限速摄像头语音（全局只播一次，与两套卡片渲染解耦）：
                    // 有距离且 TYPE=0 测速才播报；无距离视为通过（复位 + 语音提示已通过）
                    val cdRaw = intent.extras?.get("CAMERA_DIST")
                    val cd = when (cdRaw) {
                        is Int -> cdRaw
                        is String -> cdRaw.toIntOrNull() ?: 0
                        else -> 0
                    }
                    val ctype = intent.getIntExtra("CAMERA_TYPE", 0)
                    when {
                        cd <= 0 -> checkCameraVoice(0, 0)
                        ctype == 0 -> checkCameraVoice(cd, intent.getIntExtra("CAMERA_SPEED", 0))
                    }
                    resetDataWatchdog()
                    checkOverspeed()
                }
            }
            return
        }

        // ICON≠0：导航数据，立即显示导航卡
        setMode(Mode.NAVI)
        resetDataWatchdog()

        // 终点名 + 全程剩余
        val dest = intent.getStringExtra("endPOIName") ?: ""
        val remainTime = intent.getStringExtra("ROUTE_REMAIN_TIME_AUTO") ?: ""
        val remainDis = intent.getStringExtra("ROUTE_REMAIN_DIS_AUTO")
            ?: intent.getStringExtra("ROUTE_REMAIN_DIS") ?: ""
        val destText = dest.ifBlank { "导航中" }
        // 到达时间 = 当前时间 + 剩余时长（ROUTE_REMAIN_TIME_AUTO 如"50分钟"/"1小时20分钟"）
        val arriveTime = formatArriveTime(parseRemainMinutes(remainTime))
        val etaText = listOf(arriveTime, remainDis)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
            .ifBlank { "导航中" }

        // 出口
        val exitName = intent.getStringExtra("EXIT_NAME_INFO") ?: ""
        val exitDir = intent.getStringExtra("EXIT_DIRECTION_INFO") ?: ""
        val exitText = if (exitName.isNotBlank()) {
            "出口 $exitName" + if (exitDir.isNotBlank()) " · $exitDir" else ""
        } else ""

        refs.forEach { r ->
            // 导航卡不显示转向图标/信息，速度区尽量放大当前速度
            r.turn?.visibility = View.GONE
            r.dest?.text = destText
            r.eta?.text = etaText
            // 电子眼
            updateCamera(intent, r.camera)
            // 出口
            if (exitText.isNotBlank()) {
                r.exit?.text = exitText
                r.exit?.visibility = View.VISIBLE
            } else {
                r.exit?.visibility = View.GONE
            }
            // 当前速度大字（含限速小字）
            renderNavSpeed(r, curSpeed, limitedSpeed)
        }

        Log.i(TAG, "导航信息: 转向=$icon 终点=$dest 全程=$etaText " +
            "出口=$exitText 速度=${curSpeed}km/h 限速=$limitedSpeed")
    }

    /** 巡航卡更新：当前速度大字 + 最近测速 */
    private fun updateCruise(r: Refs, intent: Intent) {
        val speedText = if (curSpeed > 0) "$curSpeed" else "--"
        adjustCircleText(r.cruiseSpeed, speedText)
        // 巡航限速：只认测速点 CAMERA_SPEED（LIMITED_SPEED 巡航下恒 50 不可信）
        val camSpeed = intent.getIntExtra("CAMERA_SPEED", 0)
        if (camSpeed > 0) {
            cruiseLimit = camSpeed
            r.cruiseLimit?.apply {
                adjustCircleText(this, "$cruiseLimit")
                visibility = View.VISIBLE
            }
        } else {
            // 测速点已过/本帧没有 CAMERA_SPEED：清零，避免残留上一处限速
            cruiseLimit = 0
            r.cruiseLimit?.visibility = View.GONE
        }
        // 超速时速度变红 + 限速圈数字变红
        if (cruiseLimit > 0 && curSpeed > cruiseLimit) {
            r.cruiseSpeed?.setTextColor(0xFFFF6B6B.toInt())
            r.cruiseLimit?.setTextColor(0xFFE53935.toInt())
        } else {
            r.cruiseSpeed?.setTextColor(0xFFFFFFFF.toInt())
            r.cruiseLimit?.setTextColor(0xFF1C1C1E.toInt())
        }
        renderDockSpeed(r, curSpeed, cruiseLimit)
        updateCruiseCamera(r, intent)
    }

    /** 巡航摄像头：所有类型统一在第二行显示 类型图标 + 距离（限速摄像头用摄像头本身图标）。
     *  第一行只保留 速度圈 + 限速值红圈。 */
    private fun updateCruiseCamera(r: Refs, intent: Intent) {
        val view = r.cruiseCamOther ?: return
        val camDistRaw = intent.extras?.get("CAMERA_DIST")
        val cameraDistInt = when (camDistRaw) {
            is Int -> camDistRaw
            is String -> camDistRaw.toIntOrNull() ?: 0
            else -> 0
        }
        val cameraDist = if (cameraDistInt > 0) "$cameraDistInt" else ""
        val cameraType = intent.getIntExtra("CAMERA_TYPE", 0)
        if (cameraDist.isNotBlank()) {
            val icon = view.findViewById<ImageView>(R.id.cruiseCamOtherIcon)
            val text = view.findViewById<TextView>(R.id.cruiseCamOtherText)
            icon?.setImageResource(cameraIconRes(cameraType))
            text?.text = cameraDist.withSmallUnit()
            view.visibility = View.VISIBLE
            // 限速摄像头语音播报（TYPE=0 测速/限速；TYPE=1 监控不做语音，避免轰炸）。
            // 语音只播一次（用第一套卡片驱动即可），故放在调用方统一处理。
        } else {
            view.visibility = View.GONE
        }
    }

    /** 限速摄像头语音提醒：接近 700m 时仅播报一次"前方700米限速XX"；通过后播报"已通过限速摄像头"。
     *  超速提醒由 checkOverspeed 负责（有摄像头超 10%、无摄像头超 20%）。
     *  camDist<=0 视为通过（重置状态）；距离回跳（如 100→400）视为进入下一个摄像头，重新播报。 */
    private fun checkCameraVoice(camDist: Int, camSpeed: Int) {
        if (camDist > 0) {
            // 距离回跳（通过后又遇到新的摄像头）重置跟踪
            if (camAnnounced && camDist > camLastDist + 100) {
                camTracked = false
                camAnnounced = false
            }
            if (!camTracked) {
                camTracked = true
                camAnnounced = false
            }
            camLastDist = camDist
            // 只提醒一次：进入 700m 范围时播报，固定报"前方700米限速XX"
            if (!camAnnounced && camDist <= CAMERA_VOICE_DIST) {
                camAnnounced = true
                val text = "前方${CAMERA_VOICE_DIST}米限速${camSpeed}"
                tts?.speak(text)
                Log.i(TAG, "限速摄像头提醒: $text (${camDist}米)")
            }
        } else {
            camLastDist = 0
            if (camTracked) {
                camTracked = false
                camAnnounced = false
                tts?.speak("已通过限速摄像头")
                Log.i(TAG, "限速摄像头已通过")
            }
        }
    }

    /** 摄像头类型 → 图标（完整映射对齐 Navi-Link CameraWarningView.getIconRes）。
     *  重点：2/15=闯红灯拍照（红绿灯图标）；0=测速；1=监控；4=公交专用道。 */
    private fun cameraIconRes(cameraType: Int): Int = when (cameraType) {
        6, 20 -> R.drawable.camera_bicycle
        4, 16 -> R.drawable.camera_bus
        13, 1015 -> R.drawable.camera_byfoot
        11, 1099 -> R.drawable.camera_etc
        29, 1029 -> R.drawable.camera_hov
        22, 1001 -> R.drawable.camera_lamp
        2, 15 -> R.drawable.camera_light
        21, 1017 -> R.drawable.camera_park
        19, 1005 -> R.drawable.camera_phone
        12, 1030 -> R.drawable.camera_press
        26, 1024 -> R.drawable.camera_railway
        30, 1012 -> R.drawable.camera_recycle
        25, 1016 -> R.drawable.camera_reverse
        18, 1002 -> R.drawable.camera_safe
        24, 1021 -> R.drawable.camera_sonar
        28, 1028 -> R.drawable.camera_space
        5 -> R.drawable.camera_urgen
        27, 1011 -> R.drawable.camera_tail
        else -> R.drawable.camera_default
    }

    /** 电子眼（导航卡）：距离+限速/类型；有则显示黄色警示，无则隐藏 */
    private fun updateCamera(intent: Intent, view: ViewGroup?) {
        if (view == null) return
        // 兼容两种类型：部分高德版本 CAMERA_DIST 是 int（实测），部分可能是字符串
        val camDistRaw = intent.extras?.get("CAMERA_DIST")
        val cameraDist = when (camDistRaw) {
            is Int -> if (camDistRaw > 0) "$camDistRaw" else ""
            is String -> camDistRaw
            else -> ""
        }
        val cameraSpeed = intent.getIntExtra("CAMERA_SPEED", 0)
        val cameraType = intent.getIntExtra("CAMERA_TYPE", 0)
        val icon = view.findViewById<ImageView>(R.id.navInfoCameraIcon)
        val text = view.findViewById<TextView>(R.id.navInfoCameraText)
        if (cameraDist.isNotBlank()) {
            // 摄像头类型图标（完整映射对齐 Navi-Link，见 cameraIconRes）
            icon?.setImageResource(cameraIconRes(cameraType))
            val warn = buildString {
                append(cameraDist.withSmallUnit())
                when {
                    cameraSpeed > 0 -> append(" 限速$cameraSpeed")          // 测速摄像头（含限速）
                    cameraType == 1 -> append(" 违章抓拍")                   // 监控/压线摄像头
                    cameraType == 4 -> append(" 公交专用道")                  // 公交专用道摄像头
                }
            }
            text?.text = warn
            view.visibility = View.VISIBLE
        } else {
            view.visibility = View.GONE
        }
    }

    // ---------- 60073 红绿灯（巡航显示 + 变灯提醒） ----------

    /**
     * 巡航红绿灯：两套卡片各自的 cruiseLight 容器内，按方向动态生成"胶囊"（深蓝圆角背景 +
     * 圆形灯(颜色随灯状态) + 圆内白色方向箭头 + 右侧白色倒计时数字），
     * 参考 Navi-Link TrafficLightView 样式，多个方向横排。
     */
    /** 立即隐藏红绿灯胶囊并清空红灯状态（无灯数据/退出巡航/断流时调用） */
    private fun hideLights() {
        lightHideHandler.removeCallbacks(lightHideRunnable)
        refs.forEach {
            it.cruiseLight?.visibility = View.GONE
            // 灯条容器一并收起：无灯数据时不留下 8dp 空白，时钟区自动下移
            if (it.showLights) it.root.visibility = View.GONE
        }
        cueDone = false
    }

    /** 语音用的一盏灯 */
    private class CueLight(val isRed: Boolean, val sec: Int, val dir: String)

    /** 收集同组有效灯（绿灯 0 秒属于高德占位帧，忽略） */
    private fun collectCueLights(array: JSONArray): List<CueLight> {
        val out = ArrayList<CueLight>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val dir = obj.optString("dir", obj.optString("direction", ""))
            val status = obj.optString(
                "trafficLightStatus",
                obj.optString("status", obj.optString("state", "unknown"))
            )
            val countdown = obj.optInt(
                "redLightCountDownSeconds",
                obj.optInt("countdown", obj.optInt("countDown",
                    obj.optInt("remaining_time", -1)))
            )
            val isRed = status.contains("red", ignoreCase = true) || status == "0"
            if (!isRed && countdown <= 0) continue
            if (countdown <= 0) continue
            out.add(CueLight(isRed, countdown, dir))
        }
        return out
    }

    /** dir → 语音里的方向词 */
    private fun cueDirWord(dir: String): String = when {
        dir.contains("左") -> "左转"
        dir.contains("右") -> "右转"
        dir.contains("掉") || dir.contains("回转") || dir.contains("调头") -> "掉头"
        dir.contains("直") -> "直行"
        else -> ""
    }

    /** 读取 extras 里的整数，兼容 Int / 其它 Number / String 三种传法 */
    private fun extraInt(intent: Intent, key: String, def: Int): Int {
        val v = intent.extras?.get(key) ?: return def
        return when (v) {
            is Int -> v
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull() ?: def
            else -> def
        }
    }

    /** 打印 60073 的全部 extras：key(类型)=值；数组打印完整内容，便于确认高德多灯的真实格式 */
    private fun dumpExtras(intent: Intent?): String {
        val b = intent?.extras ?: return "null"
        val sb = StringBuilder("[")
        b.keySet().forEach { k ->
            val v = b.get(k)
            sb.append(k).append('(').append(v?.javaClass?.simpleName ?: "null").append(")=")
            when (v) {
                is IntArray -> sb.append(v.toList())
                is LongArray -> sb.append(v.toList())
                is FloatArray -> sb.append(v.toList())
                is Array<*> -> sb.append(v.toList())
                else -> sb.append(v)
            }
            sb.append(' ')
        }
        sb.append(']')
        // Bundle 全量可能很长，截断防止刷爆日志
        return sb.toString().take(900)
    }

    /** 解析 60073 红绿灯广播：新版高德按 (size, index) 逐条下发，需聚合成一组后渲染 */
    private fun handleTrafficLight(intent: Intent) {
        // 60073 红绿灯是巡航专属广播：高德发它说明正在巡航。若巡航检测（46/ICON=0）
        // 因版本差异失败，收到有效红绿灯数据仍进入巡航显示，避免"有数据不显示"
        val lights = intent.getStringExtra("lightsData")
            ?: intent.getStringExtra("LIGHTS_DATA")
        // 新版高德不再发 lightsData(JSON 数组)，改用单独字段：trafficLightStatus/dir/
        // redLightCountDownSeconds/greenLightLastSecond/size。需自行构造 JSONArray。
        // 多灯组是否已收齐：语音只在整组齐了再判断方向，否则先到的那条会被当成
        // "只有一个灯"，方向词和"倒计时接近"的判断都会出错
        var groupComplete = true
        var skipRender = false
        val array: JSONArray = if (!lights.isNullOrBlank()) {
            try {
                JSONArray(lights)
            } catch (e: Exception) {
                Log.w(TAG, "解析 lightsData 失败: ${e.message}")
                if (mode != Mode.NAVI) hideLights()
                return
            }
        } else {
            // 实测高德车机版格式：一个路口有 size 个灯，但每帧只发其中一个，
            // 用 index 指明是第几个（0,1,2…），同一个路口的几条广播间隔只有几毫秒。
            // 必须按 (size, index) 聚合成一组再渲染，否则永远只显示最后一个。
            val status = extraInt(intent, "trafficLightStatus", -1)
            if (status == -1) {
                if (mode != Mode.NAVI) hideLights()
                return
            }
            val dir = extraInt(intent, "dir", 2)
            val redCd = extraInt(intent, "redLightCountDownSeconds", 0)
            val greenCd = extraInt(intent, "greenLightLastSecond", 0)
            val statusStr = when {
                // 颜色优先按倒计时字段判定；红灯帧两个倒计时可能同值，回落到 status
                redCd > 0 && greenCd <= 0 -> "red"
                greenCd > 0 && redCd <= 0 -> "green"
                status == 0 -> "red"
                status == 1 -> "green"
                status == 2 -> "yellow"
                else -> "unknown"
            }
            val dirStr = when (dir) {
                1 -> "左转"
                2 -> "直行"
                3 -> "右转"
                4 -> "掉头"
                else -> "路口"
            }
            // 红灯取 redLightCountDownSeconds，绿灯取 greenLightLastSecond（可能为 0 = 无读秒）
            val cd = if (statusStr == "red") redCd else greenCd
            val one = JSONObject()
                .put("dir", dirStr)
                .put("trafficLightStatus", statusStr)
                .put("redLightCountDownSeconds", cd)

            val size = extraInt(intent, "size", 1)
            val index = extraInt(intent, "index", 0)
            val frameAt = SystemClock.elapsedRealtime()
            if (size <= 1) {
                pendingLights.clear()
                pendingSize = 0
                JSONArray().put(one)
            } else {
                // 新一轮（index 回到 0）或距上一条超过 1.2s（高德 1Hz）时重置这一组
                if (index <= 0 || pendingSize != size || frameAt - pendingAt > 1_200L) {
                    pendingLights.clear()
                    pendingSize = size
                    pendingFirstAt = frameAt
                }
                pendingLights[index] = one
                pendingAt = frameAt
                val arr = JSONArray()
                for (i in 0 until size) pendingLights[i]?.let { arr.put(it) }
                if (arr.length() == size) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "红绿灯组: size=$size 已收=${arr.length()}")
                } else if (frameAt - pendingFirstAt < 1_200L) {
                    // 半组：同组其余灯几毫秒后才到。若此时重绘，胶囊会由 N 个变 1 个、
                    // 再变回 N 个，每秒整排重建两次——这就是肉眼看到的闪烁。
                    // 本帧跳过渲染，保持上一帧完整灯组，等收齐后一次性更新。
                    skipRender = true
                }
                groupComplete = arr.length() == size
                arr
            }
        }
        if (mode == Mode.NAVI || array.length() == 0) {
            if (mode != Mode.NAVI) hideLights()
            return
        }
        if (mode != Mode.CRUISE) setMode(Mode.CRUISE)
        resetDataWatchdog()
        val nowMs = SystemClock.elapsedRealtime()
        if (array.length() == 0) {
            // 高德当前路段无灯数据（常见）：立即隐藏，避免残留上一组灯
            hideLights()
            return
        }
        // 只由灯条渲染（桌面巡航卡不再显示同一组灯，避免上下重复）
        refs.forEach { r ->
            // 负一屏 ref 的 root 就是 cruiseLight 容器本身（findViewById 找不到自身），
            // 桌面页 lightBar 才有独立的子 cruiseLight；这里做兜底，避免负一屏灯渲染不到。
            val box = r.cruiseLight ?: (r.root as? LinearLayout)?.takeIf { r.compactLights } ?: return@forEach
            if (r.showLights) {
                // 灯条根容器可能已被 hideLights()/syncRefsState() 收起（无灯路段、断流、切页），
                // 恢复数据时必须重新展开根容器，否则子容器设为 VISIBLE 也看不见——
                // 现象就是"日志在渲染红绿灯，屏幕上却没有灯条"。
                if (currentPage == r.page) r.root.visibility = View.VISIBLE
                if (!skipRender) buildCruiseLights(box, array, r.compactLights)
            } else box.visibility = View.GONE
        }
        // 断流兜底：超过 LIGHT_TIMEOUT_MS 没再收到 60073 就隐藏（灯已过/高德停止下发）
        lightHideHandler.removeCallbacks(lightHideRunnable)
        lightHideHandler.postDelayed(lightHideRunnable, LIGHT_TIMEOUT_MS)

        // 残留检测：只有当组内存在倒计时数字（红灯/读秒绿灯）时才判断冻结——
        // 这类灯倒计时必然每秒递减，连续 3s 内容不变就是高德在发残留帧。
        val hasCountdown = (0 until array.length()).any { i ->
            array.optJSONObject(i)?.optInt("redLightCountDownSeconds", -1) ?: -1 > 0
        }
        if (hasCountdown) {
            val sig = array.toString()
            if (sig == lastLightSig) {
                if (nowMs - lastLightSigAt > FREEZE_TIMEOUT_MS) {
                    Log.i(TAG, "红绿灯数据冻结 ${FREEZE_TIMEOUT_MS}ms 不变，判定残留并隐藏")
                    hideLights()
                    return
                }
            } else {
                lastLightSig = sig
                lastLightSigAt = nowMs
            }
        } else {
            lastLightSig = ""
            lastLightSigAt = 0L
        }

        // 组还没收齐：先不播，等这一组的其余灯（间隔仅几毫秒）到齐后再统一判断
        if (!groupComplete) return

        // 语音去重（进程级）：高德同一帧会连发两条相同广播（隐式 + 显式兜底），且桌面可能
        // 存在多个 MainActivity 实例各注册一个 receiver——同内容 500ms 内只让一帧进入语音逻辑，
        // 否则同一句提醒会播 2~4 遍。UI 渲染已在上面完成，不受此处影响。
        // 注意去重键必须用聚合后的数组内容：单灯格式下 lightsData 恒为 null，用它当 key
        // 会把同一帧里的第二个灯（直行）当成重复帧丢掉，直行语音就永远不会触发。
        val voiceKey = array.toString()
        if (voiceKey == lastVoiceJson && nowMs - lastVoiceAt < 500) return
        lastVoiceJson = voiceKey
        lastVoiceAt = nowMs

        // 语音播报：只看已进入 <8 秒窗口的灯，车速 <25km/h 才播，每轮只播一次
        // （倒计时回到 8 秒以上或断流后重新允许）。
        // 方向词：同组两个灯倒计时相差不到 3 秒时方向没有区分度，只说"注意即将变灯"。
        val cueLights = collectCueLights(array)
        val lowSpeedCue = curSpeed < 25
        if (cueLights.isNotEmpty()) {
            // 代表灯：窗口内优先直行（直行是用户真正要走的方向），否则取倒计时最短的
            var inWindowBest: CueLight? = null
            var straightAny: CueLight? = null
            var shortestAny: CueLight? = null
            for (l in cueLights) {
                if (straightAny == null && l.dir.contains("直")) straightAny = l
                if (shortestAny == null || l.sec < shortestAny!!.sec) shortestAny = l
                if (l.sec in 1..7) {
                    if (inWindowBest == null) inWindowBest = l
                    else if (!inWindowBest!!.dir.contains("直") && l.dir.contains("直")) inWindowBest = l
                    else if (inWindowBest!!.dir == l.dir && l.sec < inWindowBest!!.sec) inWindowBest = l
                }
            }
            val chosen = inWindowBest ?: straightAny ?: shortestAny!!
            val sec = chosen.sec
            if (sec > 7) cueDone = false
            if (sec in 1..7 && !cueDone && lowSpeedCue && nowMs - lastCueAt > 20_000L) {
                var minSec = Int.MAX_VALUE
                var maxSec = Int.MIN_VALUE
                for (l in cueLights) {
                    if (l.sec < minSec) minSec = l.sec
                    if (l.sec > maxSec) maxSec = l.sec
                }
                val near = cueLights.size >= 2 && (maxSec - minSec) < 3
                val prefix = if (near) "" else cueDirWord(chosen.dir)
                cueDone = true
                lastCueAt = nowMs
                tts?.speak("注意${prefix}即将变灯")
                Log.i(TAG, "红绿灯提醒(巡航): 注意${prefix}即将变灯 ${sec}秒 速度=${curSpeed}")
            }
        }
        // 无有效灯：保持当前状态，等断流超时或下一个有效帧再重置
    }

    /** 一排胶囊里单个灯的可复用视图（避免每秒重建 View 造成闪烁） */
    private class LightItem(
        val root: LinearLayout,
        val dot: View,
        val arrow: ImageView,
        val time: TextView,
        /** 尺寸档位：0=常规（桌面巡航卡），1=紧凑（多灯），2=超紧凑（负一屏底栏） */
        val sizeClass: Int
    ) {
        var lastColor: Int = Int.MIN_VALUE
        var lastArrowRes: Int = 0
        var lastText: String = ""
        var lastDigits: Int = 0
    }

    /** 把红绿灯 JSON 数组渲染为一排胶囊到 [container]（每套卡片各调一次）
     *  [forceCompact]：窄容器（负一屏底栏）强制紧凑尺寸，不随灯数变化 */
    private fun buildCruiseLights(container: LinearLayout, array: JSONArray, forceCompact: Boolean = false) {
        try {
            val dm = context.resources.displayMetrics.density
            fun dp(v: Int): Int = (v * dm + 0.5f).toInt()
            // 尺寸档位：0=常规（桌面巡航卡）；1=紧凑（>=3 个灯）；2=负一屏底栏（灯球与左侧
            // 回家/公司/收藏三颗 44dp 圆同视觉尺寸）；3=负一屏底栏 4 灯及以上（略收一档，
            // 否则 4 个灯会把进度条挤没）
            val sizeClass = when {
                forceCompact -> 2
                array.length() >= 3 -> 1
                else -> 0
            }
            // 视图复用：60073 每秒一帧（同一帧还会连发两条），若每帧都 removeAllViews()+new View，
            // 整排会被重新测量/布局/重绘，看起来就是"倒计时在闪"（摄像头卡是原地 setText，所以不闪）。
            // 只在灯数量或尺寸档位变化时重建，其余情况只改颜色/箭头/文字。
            val cached = container.tag as? MutableList<LightItem>
            val items: MutableList<LightItem> =
                if (cached != null && cached.size == array.length() &&
                    cached.firstOrNull()?.sizeClass == sizeClass
                ) {
                    cached
                } else {
                    container.removeAllViews()
                    // 负一屏档位 2：再放大一档——44dp 灯球 + 30sp 数字（与 page0 大档同尺寸），
                    // 所有灯数（1~4）统一；空间不够时由进度条让位
                    val dotSize = when (sizeClass) { 2 -> dp(44); 1 -> dp(26); else -> dp(44) }
                    val timeSize = when (sizeClass) { 2 -> 36f; 1 -> 20f; else -> 30f }
                    val padH = when (sizeClass) { 2 -> dp(2); 1 -> dp(3); else -> dp(6) }
                    val itemMargin = when (sizeClass) { 2 -> dp(3); 1 -> dp(3); else -> dp(8) }
                    val arrowPad = when (sizeClass) { 2 -> dp(6); 1 -> dp(6); else -> dp(6) }
                    val built = ArrayList<LightItem>(array.length())
                    for (i in 0 until array.length()) {
                        // 胶囊：深蓝圆角背景 + [圆形灯(带箭头) + 倒计时数字]
                        val item = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            setPadding(padH, dp(2), padH, dp(2))
                            background = android.graphics.drawable.GradientDrawable().apply {
                                cornerRadius = dp(24).toFloat()
                                setColor(0xE61E2A3A.toInt())   // 深蓝半透明胶囊
                            }
                        }
                        // 圆形灯 FrameLayout：底层圆形(灯色) + 上层箭头
                        val dotBox = FrameLayout(context)
                        dotBox.layoutParams = LinearLayout.LayoutParams(dotSize, dotSize)
                        val dot = View(context)
                        dot.layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        dot.background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                        }
                        val arrowIv = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER_INSIDE
                            setPadding(arrowPad, arrowPad, arrowPad, arrowPad)
                            setColorFilter(0xFFFFFFFF.toInt(), android.graphics.PorterDuff.Mode.SRC_IN)
                        }
                        dotBox.addView(dot)
                        dotBox.addView(arrowIv, FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        // 绿灯常见 0 秒（无读秒）：不显示数字，只留灯色和方向箭头
                        val timeTv = TextView(context).apply {
                            setTextColor(0xFFFFFFFF.toInt())
                            textSize = timeSize
                            setTypeface(null, android.graphics.Typeface.BOLD)
                            includeFontPadding = false
                            // 三位数（如 114 秒）在窄面板里会被折成竖排，必须强制单行
                            maxLines = 1
                            isSingleLine = true
                            gravity = android.view.Gravity.CENTER
                            // 最小宽度按两位数字给，秒数 2 位→1 位时胶囊不会左右跳动
                            minWidth = when (sizeClass) { 2 -> dp(42); 1 -> dp(24); else -> dp(36) }
                        }
                        timeTv.layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = if (sizeClass == 2) dp(2) else dp(4); marginEnd = dp(2)
                        }
                        item.addView(dotBox)
                        item.addView(timeTv)
                        container.addView(item, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = itemMargin
                        })
                        built.add(LightItem(item, dot, arrowIv, timeTv, sizeClass))
                    }
                    container.tag = built
                    built
                }
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val dir = obj.optString("dir", obj.optString("direction", "路口"))
                val status = obj.optString(
                    "trafficLightStatus",
                    obj.optString("status", obj.optString("state", "unknown"))
                )
                val countdown = obj.optInt(
                    "redLightCountDownSeconds",
                    obj.optInt("countdown", obj.optInt("countDown",
                        obj.optInt("remaining_time", -1)))
                )
                val isRed = status.contains("red", ignoreCase = true) || status == "0"
                val color = when {
                    isRed -> 0xFFFF3333.toInt()
                    status.contains("green", true) -> 0xFF34C759.toInt()
                    else -> 0xFFCC9900.toInt()
                }
                // 方向 → 箭头图标（Navi-Link 同款矢量箭头，叠加在圆形灯上）
                val arrowRes = when {
                    dir.contains("左") -> R.drawable.light_left
                    dir.contains("右") -> R.drawable.light_right
                    dir.contains("掉头") || dir.contains("回转") || dir.contains("调头") -> R.drawable.light_u_turn
                    else -> R.drawable.light_straight
                }
                val it = items[i]
                // 只有真的变化才改动，避免每秒无谓 invalidate
                if (it.lastColor != color) {
                    (it.dot.background as? android.graphics.drawable.GradientDrawable)?.setColor(color)
                    it.lastColor = color
                }
                if (it.lastArrowRes != arrowRes) {
                    it.arrow.setImageResource(arrowRes)
                    it.lastArrowRes = arrowRes
                }
                // 无有效读秒（0/缺字段）显示占位符，避免出现"只有方向没有数字"的胶囊；
                // 三位数（如 114 秒）按位数缩小字号并放宽最小宽度，否则窄面板里会被压到显示不全
                val text = if (countdown > 0) "$countdown" else "--"
                val digits = if (countdown > 0) text.length else 2
                if (it.lastDigits != digits) {
                    // 右侧面板宽度有限：两个三位数胶囊并按会超出，必须同时缩小字号和最小宽度，
                    // 否则最后一个数字会被父容器裁掉
                    // 字号必须与建胶囊时的 timeSize 一致，否则会把已设好的字号覆盖掉
                    // （负一屏曾写死 13f，导致 30sp/36sp 全部不生效，数字始终只有 13sp）
                    val baseSize = when (sizeClass) { 2 -> 36f; 1 -> 20f; else -> 30f }
                    it.time.textSize = if (digits >= 3) baseSize * 0.62f else baseSize
                    it.time.minWidth = dp(
                        when {
                            digits >= 3 -> when (sizeClass) { 2 -> 40; 1 -> 20; else -> 34 }
                            sizeClass == 2 -> 42
                            sizeClass == 1 -> 24
                            else -> 36
                        })
                    it.lastDigits = digits
                }
                if (it.lastText != text) {
                    it.time.text = text
                    it.lastText = text
                }
                Log.d(TAG, "巡航红绿灯[$i]: dir=$dir status=$status ${countdown}秒 速度=${curSpeed}km/h")
            }
            container.visibility = View.VISIBLE
        } catch (e: Exception) {
            Log.w(TAG, "构建红绿灯胶囊失败: ${e.message}")
        }
    }

    // ---------- 13011 TMC 实时路况（前方拥堵） ----------

    /**
     * 导航卡"前方拥堵"：
     * 分段坐标系判定——协议文档称所有段距离之和=residual_distance（分段覆盖剩余路程、从当前位置起算），
     * 但实测（参考 Navi-Link 实现按 total_distance 画比例）高德真实广播的分段覆盖全程（段之和≈total_distance），
     * 段0 是路线起点而非当前位置，必须用 finish_distance（已行驶里程）定位当前位置所在的段，再从当前段往后找拥堵。
     * 兼容两种坐标系。解析一次，两套卡片同步显示。
     */
    private fun handleTmc(intent: Intent) {
        if (mode != Mode.NAVI) return
        val json = intent.getStringExtra("EXTRA_TMC_SEGMENT") ?: return
        try {
            val root = JSONObject(json)
            Log.i(TAG, "TMC原始: $json")
            if (!root.optBoolean("tmc_segment_enabled", true)) {
                refs.forEach { it.tmc?.visibility = View.GONE }
                return
            }
            val info = root.optJSONArray("tmc_info")
            if (info == null || info.length() == 0) {
                refs.forEach { it.tmc?.visibility = View.GONE }
                return
            }
            val totalDistance = root.optInt("total_distance", 0)
            val residualDistance = root.optInt("residual_distance", 0)
            val finishDistance = root.optInt("finish_distance", 0)

            // 每段起点（分段坐标系内）+ 段总距离
            val segStart = IntArray(info.length())
            var segSum = 0
            for (i in 0 until info.length()) {
                segStart[i] = segSum
                segSum += info.getJSONObject(i).optInt("tmc_segment_distance", 0)
            }

            val isTotalCoords = totalDistance > 0 &&
                Math.abs(segSum - totalDistance) <= Math.max(100, totalDistance / 10)
            val isResidualCoords = !isTotalCoords && residualDistance > 0 &&
                Math.abs(segSum - residualDistance) <= Math.max(100, residualDistance / 10)
            val curOffset = if (isResidualCoords) 0 else finishDistance

            // 起点段：residual 坐标系=段0；全程坐标系=finish_distance 落在的段
            var firstIdx = 0
            if (!isResidualCoords) {
                firstIdx = -1
                for (i in info.length() - 1 downTo 0) {
                    if (segStart[i] <= curOffset) {
                        firstIdx = i
                        break
                    }
                }
                if (firstIdx < 0) firstIdx = 0
            }

            var aheadMeters = -1
            var targetStatus = -1
            var congestionEndMeters = -1
            for (i in firstIdx until info.length()) {
                val status = info.getJSONObject(i).optInt("tmc_status", -1)
                // 缓行(2)/拥堵(3)/严重拥堵(4) 都纳入，颜色区分；10=已驶过(灰)等其它状态跳过
                if (status == 2 || status == 3 || status == 4) {
                    aheadMeters = segStart[i] - curOffset
                    targetStatus = status
                    congestionEndMeters = segStart[i] +
                        info.getJSONObject(i).optInt("tmc_segment_distance", 0) - curOffset
                    break
                }
            }
            if (targetStatus < 0) {
                refs.forEach { it.tmc?.visibility = View.GONE }
                return
            }
            val level = when (targetStatus) {
                4 -> "严重拥堵"
                3 -> "拥堵"
                else -> "缓行"
            }
            val text = if (aheadMeters <= 0) {
                val remain = if (congestionEndMeters > 0) congestionEndMeters else 0
                "当前$level · 剩余${formatAhead(remain)}"
            } else {
                "前方${formatAhead(aheadMeters)} $level"
            }
            val color = when (targetStatus) {
                4 -> 0xFFD50000.toInt() // 严重拥堵：深红
                3 -> 0xFFFF5252.toInt() // 拥堵：红
                else -> 0xFFFFC400.toInt() // 缓行：黄
            }
            refs.forEach { t ->
                t.tmc?.apply {
                    this.text = text
                    setTextColor(color)
                    visibility = View.VISIBLE
                }
            }
            resetDataWatchdog()
            Log.i(TAG, "前方拥堵: $text (status=$targetStatus 距=${aheadMeters}m 结束=${congestionEndMeters}m 坐标系=${if (isResidualCoords) "剩余路程" else "全程"} 段和=$segSum total=$totalDistance residual=$residualDistance finish=$finishDistance)")
        } catch (e: Exception) {
            Log.w(TAG, "解析TMC路况失败: ${e.message}")
        }
    }

    /** 米 → 友好文本：≥1000 米转公里（1位小数），并缩小单位字 */
    private fun formatAhead(meters: Int): CharSequence {
        val text = if (meters >= 1000) {
            val km = meters / 1000.0
            (if (km >= 10) "${km.toInt()}" else String.format("%.1f", km)) + "公里"
        } else "${meters}米"
        return text.withSmallUnit()
    }

    /**
     * 速度/限速圆圈文字渲染：1-2 位保持 36sp 大字，3 位（≥100）自动缩到 26sp，
     * 避免"100/120"溢出 64dp 圆圈显示不全（巡航卡与导航卡统一）。
     */
    private fun adjustCircleText(view: TextView?, text: String) {
        if (view == null) return
        view.text = text
        view.textSize = if (text.length >= 3) 26f else 36f
    }

    /**
     * 导航卡当前速度圈渲染（与巡航卡样式对齐）：速度黑底蓝圈大字（无单位），
     * 限速红圈白底黑字（可选）。超速时速度圈红字、限速圈红字；不超速白/黑字。
     */
    /** 负一屏底栏的当前速度/限速（样式与桌面速度圈一致，尺寸适配 44dp 底栏）：
     *  速度固定占位（三快捷圆右侧），限速有值才显示，无值 GONE 不留空。
     *  只在导航/巡航态且当前停在负一屏时显示。 */
    private fun renderDockSpeed(r: Refs, speed: Int, limit: Int) {
        val box = r.dockSpeedBox ?: return
        val sp = r.dockSpeed ?: return
        // 速度圈常驻（无数据时显示 --），限速圈按有无限速显示/隐藏
        box.visibility = View.VISIBLE
        sp.text = if (speed > 0) "$speed" else "0"
        sp.textSize = if (speed >= 100) 19f else 24f
        val lm = r.dockLimit
        if (lm != null) {
            if (limit > 0) {
                lm.text = "$limit"
                lm.textSize = if (limit >= 100) 19f else 24f
                lm.visibility = View.VISIBLE
            } else {
                lm.visibility = View.GONE
            }
            if (limit > 0 && speed > limit) {
                sp.setTextColor(0xFFFF6B6B.toInt())
                lm.setTextColor(0xFFE53935.toInt())
            } else {
                sp.setTextColor(0xFFFFFFFF.toInt())
                lm.setTextColor(0xFF1C1C1E.toInt())
            }
        }
    }

    private fun renderNavSpeed(r: Refs, speed: Int, limit: Int) {
        adjustCircleText(r.speed, if (speed > 0) "$speed" else "--")
        if (limit > 0) {
            r.limit?.apply {
                adjustCircleText(this, "$limit")
                visibility = View.VISIBLE
            }
        } else {
            r.limit?.visibility = View.GONE
        }
        if (limit > 0 && speed > limit) {
            r.speed?.setTextColor(0xFFFF6B6B.toInt())
            r.limit?.setTextColor(0xFFE53935.toInt())
        } else {
            r.speed?.setTextColor(0xFFFFFFFF.toInt())
            r.limit?.setTextColor(0xFF1C1C1E.toInt())
        }
        renderDockSpeed(r, speed, limit)
    }

    /** 超速检测语音（仅巡航模式；导航模式高德软件自己播报，NUI 不重复）：
     *  - 巡航 + 跟踪限速摄像头：超限速 10% 播"您已超速，当前限速XX"；
     *  - 巡航 + 无限速摄像头：超限速 20% 才播。 */
    private fun checkOverspeed() {
        if (mode != Mode.CRUISE) return
        if (curSpeed <= 0) return
        // 巡航限速只认测速点 CAMERA_SPEED（cruiseLimit）
        val limit = cruiseLimit
        if (limit <= 0) return
        // 没有摄像头跟踪 → 超 20%；跟踪摄像头中 → 超 10%
        val threshold = if (!camTracked) limit * 12 / 10 else limit * 11 / 10
        if (curSpeed > threshold) {
            if (!overspeedAlerted) {
                overspeedAlerted = true
                tts?.speak("您已超速，当前限速${limit}")
                Log.i(TAG, "超速提醒: ${curSpeed}km/h > 限速${limit}km/h (超${if (!camTracked) 20 else 10}%)")
            }
        } else {
            overspeedAlerted = false
        }
    }

    /** 距离单位缩小（数字大、单位小） */
    private fun CharSequence.withSmallUnit(): SpannableString {
        val s = SpannableString(this)
        val m = Regex("(\\d+(?:\\.\\d+)?)\\s*(公里|千米|米|km|m)\\b").find(this)
        if (m != null) {
            val unitStart = m.range.first + m.groupValues[1].length
            s.setSpan(RelativeSizeSpan(0.55f), unitStart, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return s
    }

    /** 解析高德剩余时长文本（"50分钟"/"1小时20分钟"）为分钟数；无法解析返回 -1 */
    private fun parseRemainMinutes(raw: String): Int {
        if (raw.isBlank()) return -1
        var minutes = 0
        Regex("(\\d+(?:\\.\\d+)?)\\s*小时").find(raw)?.let {
            minutes += (it.groupValues[1].toDouble() * 60).toInt()
        }
        Regex("(\\d+(?:\\.\\d+)?)\\s*分钟").find(raw)?.let {
            minutes += it.groupValues[1].toDouble().toInt()
        }
        if (minutes == 0) {
            // 纯数字兜底（万一格式是"120"）
            raw.trim().toIntOrNull()?.let { minutes = it }
        }
        return if (minutes > 0) minutes else -1
    }

    /** 到达时间 = 当前时间 + 剩余分钟，格式 HH:mm */
    private fun formatArriveTime(minutes: Int): String {
        if (minutes <= 0) return ""
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.MINUTE, minutes)
        return String.format(
            "%02d:%02d",
            cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE),
        )
    }

    /** 转向图标编号 → 资源（高德风格白色箭头） */
    private fun turnIconRes(icon: Int): Int {
        val name = "sou${icon}_night_a530"
        val id = context.resources.getIdentifier(name, "drawable", context.packageName)
        return if (id != 0) id else R.drawable.sou20_night_a530
    }
}
