package com.nui.launcher

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.card.MaterialCardView
import com.nui.launcher.car.CarAudioSourceController
import com.nui.launcher.car.CarProps
import com.nui.launcher.car.CarPlaySession
import com.nui.launcher.climate.ClimateHost
import com.nui.launcher.databinding.ActivityMainBinding
import com.nui.launcher.map.MapHost
import com.nui.launcher.weather.WeatherFetcher
import com.nui.launcher.weather.WeatherActivity
import com.nui.launcher.weather.WeatherSurfaceView
import com.nui.launcher.weather.WeatherVoice
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt
import com.nui.launcher.map.MapApps
import com.nui.launcher.map.MapBinding
import com.nui.launcher.map.MapPickerDialog
import com.nui.launcher.map.MapSource
import com.nui.launcher.map.MapSources
import com.nui.launcher.music.MusicHost
import com.nui.launcher.nav.NavHost
import com.nui.launcher.UiTheme
import com.nui.launcher.voice.NuiTts
import com.nui.launcher.voice.VoiceAssist
import com.nui.launcher.voice.VoiceAssistBus

class MainActivity : AppCompatActivity() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(UiTheme.overrideUiDpi(base))
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var mapHost: MapHost
    /** 统一圆角遮罩层：给地图 / 音乐等外部浮窗补圆角（单 overlay 窗口，多浮窗共用） */
    private lateinit var cornerMaskLayer: com.nui.launcher.map.CornerMaskLayer
    private lateinit var navHost: NavHost
    private lateinit var musicHost: MusicHost
    /** 视频播放器承载：复用音乐窗口，视频与音乐二选一显示 */
    private lateinit var videoHost: com.nui.launcher.video.VideoHost
    private lateinit var wallpaper: WallpaperController
    private lateinit var weatherFetcher: WeatherFetcher
    private var weatherText: android.widget.TextView? = null
    private var weatherRow: View? = null
    private var weatherIcon: android.widget.ImageView? = null
    private var rightPanelWeatherBg: android.widget.ImageView? = null
    /** 桌面全屏透明天气动画层（叠加在壁纸/界面上方，跟随实时天气） */
    private lateinit var weatherLayer: WeatherSurfaceView
    /** 桌面天气语音播报（首次获取 + 重大天气突发） */
    private lateinit var weatherVoice: WeatherVoice

    /** 当前打开的桌面设置面板（选壁纸返回后刷新状态） */
    private var settingsDialog: com.nui.launcher.settings.SettingsDialog? = null
    /** 首次安装引导弹窗 */
    private var onboardingDialog: OnboardingDialog? = null
    /** 通过显式 Intent 请求打开桌面设置（语音指令兜底拉起 Activity 时使用） */
    private var pendingOpenSettings = false

    /** 车控音频文件选择回调（系统文件浏览器返回） */
    private var pendingVoiceAudioPick: ((android.net.Uri?, String) -> Unit)? = null

    /**
     * 语音助手唤醒/结束：唤醒时把高德悬浮地图（含分割条、圆角遮罩）收起来，
     * 否则语音界面会被浮窗压住；语音结束后按原状态恢复。
     */
    private val voiceAssistListener = VoiceAssistBus.Listener { active -> onVoiceAssistChanged(active) }

    /** CarPlay 界面进入/退出：由无障碍服务检测前台窗口后回调（每次进出都会触发，不限于首次连接） */
    private val carPlaySessionListener = CarPlaySession.Listener { foreground ->
        runOnUiThread { onCarPlayForegroundChanged(foreground) }
    }

    /** 语音界面里读到的指令（导航到XX / 回家 / 打开XX），在无障碍服务线程回调，切到主线程执行 */
    private val voiceCommandListener = VoiceAssistBus.CommandListener { command ->
        runOnUiThread {
            // 权限申请等流程可能在 standard task 留下不可见的僵尸 MainActivity；
            // VoiceAssistBus 会通知所有实例，僵尸先消费会导致候选界面/弹窗挂在不可见窗口上。
            // 只允许最近一次真正处于前台的桌面实例处理语音指令。
            if (primaryInstance === this) executeVoiceCommand(command)
        }
    }

    /** 当前桌面主实例（最近一次 onResume 的 MainActivity），用于过滤隐藏的僵尸实例 */
    private fun isPrimaryInstance(): Boolean = primaryInstance === this

    /** 桌面天气动画每次展示时长（毫秒），展示结束后淡出隐藏 */
    private val weatherLayerShowMs = 20_000L
    private var mapSourcesCache: List<MapSource>? = null
    private val mapSources: List<MapSource>
        get() = mapSourcesCache ?: MapSources.build(this).also { mapSourcesCache = it }

    /** 选择器/设置页打开时重新扫描已安装地图，用户新装或改包高德后无需重启 NUI。 */
    private fun refreshMapSources(): List<MapSource> =
        MapSources.build(this).also { mapSourcesCache = it }

    /**
     * 本实例已应用的地图昼夜状态（实例级去重）。
     * 动态注册的广播接收器在每个 Activity 实例都会触发；权限请求等流程可能在 standard task
     * 留下不可见的僵尸 MainActivity 实例。若用全局 SP 状态去重，僵尸实例先收到广播写入 SP 后，
     * 可见的桌面实例会误判"无需刷新"而不更新屏幕（表现为切高德外观 NUI 不跟随）。
     * 因此每个实例只和自己上一次应用的状态比较，独立刷新自己的 View。
     */
    private var appliedMapDark: Boolean? = null
    /** 本实例最近一次主动下发给高德的外观模式（1=白天，2=夜间，-1=未下发）；仅在 SYSTEM 模式使用 */
    private var appliedAmapDayNightMode: Int = -1

    /** 应用安装/卸载/变更：重扫应用列表。
     *  之前只在 NUI 内部长按卸载时置 pendingReloadOnResume，从系统设置卸载、或第三方装/卸 App
     *  都不会刷新；且重载还会被 loadAppGrid 的「高度未变跳过」缓存拦住，已卸载的应用一直留在列表里。 */
    private val packageChangeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            val action = intent?.action ?: return
            if (action != Intent.ACTION_PACKAGE_ADDED &&
                action != Intent.ACTION_PACKAGE_REMOVED &&
                action != Intent.ACTION_PACKAGE_CHANGED
            ) return
            // 覆盖安装（升级）时包仍存在，无需重扫
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            // 一次安装/卸载常伴随 ADDED+CHANGED（或 REMOVED+CHANGED）多条广播，
            // 先撤掉待执行的重扫，只保留最后一次；延后 300ms 等包管理器状态落定再扫
            binding.root.removeCallbacks(appGridReload)
            binding.root.postDelayed(appGridReload, 300)
        }
    }

    private val appGridReload = Runnable {
        if (!isDestroyed && !isFinishing) loadAppGrid(force = true)
    }

    // 高德地图昼夜模式广播接收器（FOLLOW_MAP 模式下同步桌面深浅外观）
    /** 高德隧道播报：高德进程里没有可用语音，改由 NUI 用系统语音播（见 AmapTunnelSignal） */
    private val amapTunnelReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            val ctx = context ?: this@MainActivity
            runCatching { com.nui.launcher.nav.AmapTunnelSignal.onReceive(ctx, intent) }
                .onFailure { android.util.Log.w("AmapTunnelSignal", "onReceive fail", it) }
        }
    }

    /** 高德续航不足提示：高德导航在前台盖住 NUI，由这里用悬浮窗提示 */
    private val amapRangeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            val ctx = context ?: this@MainActivity
            runCatching {
                com.nui.launcher.nav.AmapRangeAlert.onReceive(ctx, intent) {
                    if (::navHost.isInitialized) {
                        // 续航提醒来自高德前台，不弹 NUI 候选列表，直接取第一个加油站导航
                        navHost.naviKeyword("加油站", showPicker = false)
                    } else {
                        com.nui.launcher.NuiToast.show(ctx, "导航尚未就绪，请稍后重试", android.widget.Toast.LENGTH_SHORT)
                    }
                }
            }.onFailure { android.util.Log.w("AmapRangeAlert", "onReceive fail", it) }
        }
    }

    private val amapDayNightReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            val keyType = intent?.getIntExtra("KEY_TYPE", -1) ?: return
            if (keyType != 10019) return
            val state = intent.getIntExtra("EXTRA_STATE", -1)
            val mapDark = when (state) {
                37 -> false
                38 -> true
                else -> return
            }
            if (UiTheme.mode(this@MainActivity) != UiTheme.Mode.FOLLOW_MAP) return
            // 写入全局状态（供新启动实例/其他组件读取）
            UiTheme.setMapDark(this@MainActivity, mapDark)
            // 本实例 UI 与目标状态不一致才刷新（实例级判断，不受其他实例影响）
            if (appliedMapDark != mapDark) {
                appliedMapDark = mapDark
                refreshForThemeChange()
            }
        }
    }

    // 红绿灯倒计时监控（测试版）：红灯倒计时 <=3 秒时语音提醒
    private lateinit var trafficLightMonitor: com.nui.launcher.nav.TrafficLightMonitor

    // Page0 (desktop) 里的 view 引用
    private var desktopMapPanel: MaterialCardView? = null
    private var desktopMapContainer: android.widget.FrameLayout? = null
    private var desktopRightPanel: FrameLayout? = null
    private var desktopRightPanelContent: LinearLayout? = null
    private var desktopRightPanelCover: ImageView? = null
    private var desktopClockArea: LinearLayout? = null
    private var desktopClockTime: TextView? = null
    private var desktopClockDate: TextView? = null
    private var desktopMusicPanel: com.google.android.material.card.MaterialCardView? = null
    private var desktopVideoOverlay: FrameLayout? = null
    /** 右侧面板自适应：导航/巡航挤压时优先保时间+导航，压缩音乐区（最低只剩三按钮高度） */
    private var rightPanelLayoutScheduled = false
    private var rightPanelAdaptiveActive = false
    private var preferredMusicHeightPx = -1
    /** 上一次自适应计算时音乐区是否是非“我的音乐”外部音源卡片（用于切回我的音乐时避免沿用小卡片高度） */
    private var rightPanelLastExternalAudio = false
    private var rightPanelCoverBitmap: android.graphics.Bitmap? = null
    private var clockDateForcedHidden = false
    private var savedClockDateBlockPx = 0
    // 视频画中画小窗（activity_main.xml 顶层）：切离桌面页时承载播放器 UI
    private var videoPipContainer: FrameLayout? = null
    private var videoPipWindow: FrameLayout? = null
    /** 视频是否处于画中画小窗模式（切离桌面页继续播放） */
    private var videoPipActive = false

    /** 画中画小窗是否处于放大（半屏）状态，双击切换 */
    private var pipWindowLarge = false
    private var desktopBtnSwitchMap: ImageButton? = null
    /** CarPlay 连接时替代悬浮地图的桌面占位 */
    private var desktopCarPlayPlaceholder: View? = null
    private var carPlayLinkedState = false
    private var carPlayStateInitialized = false
    private var carPlayPlaceholderShown = false
    @Volatile private var carPlayLinkCheckInFlight = false
    private val carPlayLinkHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val carPlayLinkExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var desktopMusicContainer: android.widget.FrameLayout? = null
    private var desktopBtnNavHome: View? = null
    private var desktopBtnNavCompany: View? = null
    private var desktopBtnNavFavorite: View? = null
    private var desktopNavRow: View? = null
    private var desktopNavInfoOverlay: View? = null
    private var desktopLightBar: View? = null
    private var minusLightBar: View? = null
    private var navInfoHost: com.nui.launcher.nav.NavInfoHost? = null
    // 负一屏（最左页）view 引用
    private var minusVideo: VideoWallpaperView? = null
    /** 左右转向盲区触发时，若当时在负一屏则暂停视频壁纸；盲区画面结束且仍停在负一屏时恢复 */
    private var minusWallpaperPausedForCamera = false
    private var ivMinusWallpaper: ImageView? = null
    private var minusSong: TextView? = null
    private var minusProgressArea: View? = null
    private var minusMusicArea: LinearLayout? = null
    private var minusArtist: TextView? = null
    private var minusCover: ImageView? = null
    private var minusBar: LinearLayout? = null
    private var minusBtnPlay: ImageView? = null
    /** 负一屏底栏：内外循环按钮 + 当前状态（true=内循环，false=外循环，null=还读不到车机状态） */
    private var minusRecirc: android.view.View? = null
    private var minusRecircIcon: ImageView? = null
    private var minusFanSpeed: TextView? = null
    /** 当前风速档位（面板口径：0=关，1~8）；null=还读不到 */
    private var fanLevel: Int? = null
    private var recircInner: Boolean? = null
    /** 车机读写是阻塞的（CarProps 内部最多等 5s 连接），同一时刻只允许一个后台任务 */
    private var recircBusy = false
    /** 负一屏 1s 轮询计数：每 3 拍回读一次内外循环状态，跟随车机面板/语音的改动 */
    private var recircTick = 0
    /** 负一屏底栏：空调状态按钮（A/C 开关 + 当前设定温度），点击打开系统空调面板 */
    private var minusAcBox: android.view.View? = null
    private var minusAcState: TextView? = null
    private var minusAcTemp: TextView? = null
    /** 车机回读的空调状态：null=还读不到 */
    private var acOn: Boolean? = null
    /** 当前设定温度（℃）；null=未知 */
    private var acTempC: Float? = null
    /** LO / HI 档位：非 null 时优先于 acTempC 显示 */
    private var acTempExtreme: String? = null
    private var acBusy = false
    /** 手势/语音写风速、温度的时间戳：短时间内忽略轮询旧回读，防止数字闪回 */
    private var lastFanWriteAt = 0L
    private var lastTempWriteAt = 0L
    private val climateWriteLock = Any()
    private var fanWriteBusy = false
    private var pendingFanTarget: Int? = null
    /** 原本未开 A/C 时，写风速后延时关闭 A/C（避免过早写 0 被车机联动覆盖） */
    private val acOffHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingAcOffRunnable: Runnable? = null
    private var acOffPending = false
    private var tempWriteBusy = false
    private var pendingTempTarget: Float? = null
    private var minusRoot: View? = null
    private var minusBigClock: View? = null
    /** 大时钟手势：点按开日历 / 长按不松手拖动移动 / 长按松手进入调大小 */
    private val clockHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var clockLongPress: Runnable? = null
    private var clockLongPressed = false
    /** 长按后手的位移是否已超过 touchSlop（区分"拖动了"还是"原地点按"） */
    private var clockMoved = false
    private var clockDownRawX = 0f
    private var clockDownRawY = 0f
    private var clockStartTx = 0f
    private var clockStartTy = 0f
    /** 长按松手后进入"调整大小"模式：拖动右下角圆点缩放，点按完成 */
    private var clockResizing = false
    /** 调整大小时叠加在大时钟外沿的提示外框 */
    private var clockEditFrame: View? = null
    /** 外框右下角的拖拽把手（明显的"可缩放"标记） */
    private var clockEditHandle: View? = null
    /** 调整模式的全屏遮罩：点按时钟以外任意位置即保存并退出 */
    private var clockEditScrim: View? = null
    private var clockHandleDownX = 0f
    private var clockHandleDownY = 0f
    private var clockHandleStartScale = 1f
    private var clockHandleStartW = 0
    private var clockHandleStartH = 0
    /** 大时钟当前缩放（1.0 = XML 默认字号） */
    private var clockScale = 1f
    /** XML 中的原始字号（sp），首次绑定记录，缩放时以此基准乘系数 */
    private var clockBaseTimeSp = 0f
    private var clockBaseDateSp = 0f
    private var clockBaseLunarSp = 0f
    private var clockBaseWeatherSp = 0f
    /** 负一屏横条播放进度刷新（每秒一次，仅在负一屏可见时更新） */
    private val minusProgressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var minusProgressTick: Runnable? = null
    /** 负一屏进度条是否正在被用户拖动（拖动期间暂停自动刷新） */
    private var minusSeeking = false
    /** 已展示的农历日期 key（"y-m-d"），跨天才重算农历/节气文本 */
    private var lastLunarKey = ""
    /** 负一屏当前会话总时长（毫秒），拖动结束按比例 seek */
    private var minusDurationMs = 0L
    // 闲置自动进入负一屏（类似屏保）：用户无操作达设定分钟后切到负一屏
    private val autoMinusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var autoMinusRunnable: Runnable? = null
    private var criticalSceneActive = false
    /** Activity 是否处于 onResume 状态：用于语音设置等前台判断 */
    private var activityResumed = false
    private var page0Ready = false
    private var appGridLoaded = false
    /** 上次计算应用网格时的 ViewPager2 高度（px），高度不变时跳过重算避免切页卡顿 */
    private var lastAppGridVpH = -1
    /** 上次应用的系统 Dock 显隐状态（null=尚未记录）；切换时需重算应用网格高度 */
    private var lastSystemDock: Boolean? = null
    /** 从系统卸载页返回后需重载应用网格 */
    private var pendingReloadOnResume = false
    /** 分页应用网格：外层 ViewPager2 每页一个 6 列 RecyclerView；key=页索引(0..N) */
    private val appPageViews = mutableMapOf<Int, RecyclerView>()
    /** 分页应用网格每页对应的适配器（多选批量隐藏时统一刷新角标）；key=页索引 */
    private val appPageAdapters = mutableMapOf<Int, AppListAdapter>()
    /** 应用网格多选（批量隐藏）共享状态，跨页共用同一实例 */
    private val multiState = MultiSelectState()
    /** 是否从桌面启动了外部 app——按 home 回来时恢复到启动前的 page */
    private var launchedExternalApp = false
    /** 启动外部 app 前所在的 page */
    private var pageBeforeLaunch = 0

    companion object {

        /** 最近一次 onResume 的桌面实例；语音指令只由它处理，避免僵尸实例抢走弹窗 */
        @Volatile
        private var primaryInstance: MainActivity? = null

        /** 显式打开 NUI 桌面设置弹窗的 Intent extra（供语音指令兜底拉起） */
        const val EXTRA_OPEN_SETTINGS = "com.nui.launcher.extra.OPEN_SETTINGS"

        /** CarPlay 连接占位刷新间隔；轮询仅在 NUI 前台进行 */
        private const val CARPLAY_LINK_POLL_MS = 2000L

        /** 车机空调：写内/外循环用 vendor 属性（1=内循环，0=外循环，area 0） */
        private const val RECIRC_SERVICE = "hvac"
        private const val PROP_RECIRC_SET = 557852689   // VENDOR_CANTX_HVAC_RECIRC
        /** 回读真实状态用标准属性 HVAC_RECIRC_ON，area 117 */
        private const val PROP_RECIRC_ON = 354419976
        private const val RECIRC_AREA = 117
        /** 空调状态/温度回读（见《车机空调_接口逆向分析.md》§3） */
        /** 标准属性 ID_ZONED_AC_ON，boolean，area 117 */
        private const val PROP_AC_ON = 354419973
        /** vendor 设置 A/C 压缩机开关 VENDOR_CANTX_HVAC_AC，int，area 0；0=关，1=开 */
        private const val PROP_AC_SET = 557852690
        /** vendor 回读 VENDOR_CANRX_HVAC_TEMPERATURE_C，area 1（主驾）；编码同 TX：(℃-14)*2，1=LO 254=HI */
        private const val PROP_AC_TEMP_RX = 624959489
        /** vendor 设置值 VENDOR_CANTX_HVAC_TEMPERATURE_C，area 1，仅回读作兜底 */
        private const val PROP_AC_TEMP_SET = 624961539
        private const val AC_TEMP_AREA = 1
        /** 鼓风机风速回读 ID_ZONED_FAN_SPEED_SETPOINT，int，area 117；回读 2~9 = 1~8 档，<=1 为空调关闭 */
        private const val PROP_FAN_SPEED_RX = 356517120
        /** 鼓风机风速写入 VENDOR_CANTX_HVAC_MAIN_BLOWER，int，area 0；0=关闭空调，2~9=1~8 档（原车语音关闭空调也写 0） */
        private const val PROP_FAN_SPEED_SET = 557852680
        /** 原本未开 A/C 时，写风速后延时关闭 A/C 的时间 */
        private const val AC_OFF_DELAY_MS = 3_000L
        /** 内外循环底圆颜色：内循环蓝底、外循环全透明、读不到车机灰底（图标统一白色） */
        /** 内循环：车身填蓝（成品图 ic_recirc_car_inner 已内置 #0A84FF） */
        private const val RECIRC_FILL_INNER = 0xFF0A84FF.toInt()
        /** 外循环 / 读不到车机：车身填灰（成品图 ic_recirc_car_outer 已内置 #8D9098） */
        private const val RECIRC_FILL_IDLE = 0xFF8D9098.toInt()

        /** 车控播报音频文件选择请求码 */
        private const val REQ_VOICE_AUDIO_PICK = 0x4E41

        /** 语音命令进程级去重（见 lastVoiceCmdSt 注释） */
        private object St {
            var lastCmd: String? = null
            var lastCmdAt = 0L
        }
        /** 天气全屏动画是否已展示过（进程级静态变量，Activity 重建不重置） */
        private var weatherLayerShown = false
        /** 上次天气预警 key 集合（用于检测新出现的重大天气变化） */
        private var lastAlertKeys = emptySet<String>()
        /** 首次启动语音播报是否已调度：进程级，Activity 重建（首次启动常见）不再重复调度，
         *  否则两个实例各挂一个 30s 定时器 → 欢迎语说两遍 */
        @Volatile
        private var firstWeatherVoiceScheduled = false
    }

    private inner class PagerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        /** 应用分页数据（由 loadAppGrid 异步填充后增量 notify）；页面 0=桌面，1..N=应用各页 */
        var appPages: List<List<AppModel>> = emptyList()
        var appRowHeightDp: Float = 0f

        init {
            // stable ids = position：桌面页(0)的 ViewHolder 永不重建，
            // mapHost/musicHost 等持有的 View 引用不失效；应用页变化只做增量插入/删除
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = position.toLong()

        // 分页：0=负一屏（最左，动态壁纸+底部快捷横条），1=桌面（地图），2..N=应用各页
        override fun getItemCount() = 2 + appPages.size
        override fun getItemViewType(position: Int) = when (position) {
            0 -> 0    // 负一屏
            1 -> 1    // 桌面
            else -> 2 // 应用页
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            val v = when (viewType) {
                0 -> inflater.inflate(R.layout.page_minus_one, parent, false)
                1 -> inflater.inflate(R.layout.page_desktop, parent, false)
                else -> {
                    // 应用页容器：必须 MATCH_PARENT（ViewPager2 要求页面占满），
                    // 内容为单页 6 列网格（上/右 padding 在此设置；让位由 rv/root insets 统一处理）
                    FrameLayout(parent.context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        val dp = resources.displayMetrics.density
                        // 左侧让位由 applyDockStyle 按 dock 形态统一设置在 RecyclerView 上，
                        // 底部让位同理（系统 Dock 显示时 root insets 已让位、隐藏时仅给分页
                        // 指示器留空），容器本身不再设底部 padding，避免双重叠加
                        setPadding(
                            0,
                            (32 * dp).toInt(),
                            (32 * dp).toInt(),
                            0,
                        )
                    }
                }
            }
            return object : RecyclerView.ViewHolder(v) {}
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (position) {
                0 -> bindMinusOne(holder.itemView)
                1 -> bindDesktop(holder.itemView)
                else -> bindAppPage(holder.itemView as ViewGroup, position - 2)
            }
        }
    }

    /** 应用网格左侧让位宽度（dp）：dock 宽 96dp + 12dp 间距；悬浮形态再 +8dp 左边距 */
    /** 负一屏歌名字号：字数越多越小，保证单行完整显示（不省略） */
    private fun songTextSizeSp(title: String): Float = when {
        title.length <= 8 -> 28f
        title.length <= 14 -> 22f
        title.length <= 20 -> 18f
        else -> 15f
    }

    /** 负一屏歌手字号：同理，保证完整显示 */
    private fun artistTextSizeSp(artist: String): Float = when {
        artist.length <= 8 -> 20f
        artist.length <= 12 -> 16f
        else -> 13f
    }

    private fun appGridLeftPadDp(): Float {
        val edge = UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE
        val dockW = 96f
        return if (edge) dockW + 12 else 8 + dockW + 12
    }

    /** 应用网格底部内边距（dp）：系统 Dock 显示时 root insets 已让位（网格贴 ViewPager2 底）；
     *  系统 Dock 隐藏（沉浸）时仅给底部分页指示器留出空间，避免网格贴底后指示器压住最后一行。 */
    private fun appGridBottomPadDp(): Float =
        if (UiTheme.showSystemDock(this)) 0f else 28f

    /** 应用页：往容器里放一个静态 6 列网格（不参与滚动，翻页由外层 ViewPager2 驱动） */
    private fun bindAppPage(container: ViewGroup, pageIndex: Int) {
        val pa = binding.viewPager.adapter as? PagerAdapter ?: return
        val pages = pa.appPages
        if (pageIndex < 0 || pageIndex >= pages.size) return
        val gridAdapter = AppListAdapter(
            context = this@MainActivity,
            apps = pages[pageIndex],
            onClick = { app ->
                if (app.onClick != null) app.onClick.invoke()
                else startActivity(app.launchIntent)
            },
            onLongClick = { app -> if (app.onClick == null) showAppMenu(app) },
            rowHeightDp = pa.appRowHeightDp,
            multi = multiState,
        )
        val rv = RecyclerView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            layoutManager = GridLayoutManager(this@MainActivity, 6)
            setHasFixedSize(true)
            itemAnimator = null
            isNestedScrollingEnabled = false
            adapter = gridAdapter
        }
        appPageAdapters[pageIndex] = gridAdapter
        // 立即按当前 dock 形态设置左侧让位（与 applyDockStyle 同一口径），避免首次显示贴住 dock
        val dp = resources.displayMetrics.density
        rv.setPadding((appGridLeftPadDp() * dp).toInt(), 0, 0, (appGridBottomPadDp() * dp).toInt())
        appPageViews[pageIndex] = rv
        // 同一 ViewHolder 可能被多次 re-bind（图标比例/数据变化时 notifyItemRangeChanged），先清空再挂
        container.removeAllViews()
        container.addView(rv)
    }

    /** 负一屏（最左页）：全屏动态/静态壁纸 + 底部半透横条（快捷入口/音乐/歌词/时间天气）。
     *  音乐区/歌词/天气数据由 setupMusic/天气回调接入；壁纸由 applyMinusWallpaper 应用。 */
    private fun bindMinusOne(v: View) {
        minusRoot = v
        minusVideo = v.findViewById(R.id.mvWallpaper)
        minusSong = v.findViewById(R.id.minusSong)
        minusProgressArea = v.findViewById(R.id.minusProgressArea)
        minusMusicArea = v.findViewById(R.id.minusMusicArea)
        minusArtist = v.findViewById(R.id.minusArtist)
        minusCover = v.findViewById(R.id.minusCover)
        ivMinusWallpaper = v.findViewById(R.id.ivMinusWallpaper)
        minusBar = v.findViewById(R.id.minusBar)
        minusBar?.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (top != oldTop || bottom != oldBottom) {
                binding.root.post {
                    if (!isDestroyed && !isFinishing && ::musicHost.isInitialized) {
                        musicHost.refreshLyricFloatPosition()
                    }
                }
            }
        }
        minusBtnPlay = v.findViewById(R.id.btnMinusPlay)
        minusBigClock = v.findViewById(R.id.minusBigClock)
        // 页面晚于天气回调建立时（如重建）直接用缓存天气补一次
        if (::weatherFetcher.isInitialized) updateMinusWeather(weatherFetcher.current)
        // 记录 XML 原始字号（缩放以此为基准，避免反复绑定时叠加）
        if (clockBaseTimeSp <= 0f) {
            val sd = resources.displayMetrics.scaledDensity
            clockBaseTimeSp = v.findViewById<TextView>(R.id.minusBigTime)?.textSize?.div(sd) ?: 0f
            clockBaseDateSp = v.findViewById<TextView>(R.id.minusBigDate)?.textSize?.div(sd) ?: 0f
            clockBaseLunarSp = v.findViewById<TextView>(R.id.minusLunar)?.textSize?.div(sd) ?: 0f
            clockBaseWeatherSp = v.findViewById<TextView>(R.id.minusBigWeather)?.textSize?.div(sd) ?: 0f
        }
        // 音乐控制按钮
        v.findViewById<View>(R.id.btnMinusPrev).setOnClickListener {
            if (::musicHost.isInitialized) musicHost.prev()
        }
        v.findViewById<View>(R.id.btnMinusNext).setOnClickListener {
            if (::musicHost.isInitialized) musicHost.next()
        }
        minusBtnPlay?.setOnClickListener {
            // 与桌面音乐卡一致：没会话时先弹通知使用权，已授权则拉起绑定的音乐 App
            if (::musicHost.isInitialized) musicHost.onPlayPressed()
        }
        // 音乐卡（封面/歌名/卡片非按钮区）点击 → 打开绑定的音乐 App（停留在 App 内）
        v.findViewById<View>(R.id.minusMusicArea).setOnClickListener {
            if (::musicHost.isInitialized) musicHost.openApp()
        }
        // 快捷入口：回家/公司/收藏，复用桌面导航按钮逻辑
        v.findViewById<View>(R.id.shortcutNavHome).setOnClickListener {
            desktopBtnNavHome?.performClick()
        }
        v.findViewById<View>(R.id.shortcutNavCompany).setOnClickListener {
            desktopBtnNavCompany?.performClick()
        }
        v.findViewById<View>(R.id.shortcutNavFavorite).setOnClickListener {
            desktopBtnNavFavorite?.performClick()
        }
        // 内外循环：显示当前状态（内=闭合环形箭头 / 外=车外进气箭头），点击切换
        minusRecirc = v.findViewById(R.id.minusRecirc)
        minusRecircIcon = v.findViewById(R.id.minusRecircIcon)
        minusFanSpeed = v.findViewById(R.id.minusFanSpeed)
        minusRecirc?.setOnClickListener { toggleRecirc() }
        applyRecircIcon()
        applyFanUi()
        refreshRecircAsync()
        // 空调状态按钮：显示 A/C 开关 + 当前设定温度，点击打开系统空调面板
        minusAcBox = v.findViewById(R.id.minusAcBox)
        minusAcState = v.findViewById(R.id.minusAcState)
        minusAcTemp = v.findViewById(R.id.minusAcTemp)
        minusAcBox?.setOnClickListener { openClimatePanel() }
        applyAcUi()
        refreshAcAsync()
        // 底部 6 个按钮放大选择：按住放大、滑动切换、松手执行；快速单击仍直行
        setupMinusMagnifySelect(listOf(
            v.findViewById(R.id.btnMinusPrev),
            v.findViewById(R.id.btnMinusPlay),
            v.findViewById(R.id.btnMinusNext),
            v.findViewById(R.id.shortcutNavHome),
            v.findViewById(R.id.shortcutNavCompany),
            v.findViewById(R.id.shortcutNavFavorite),
        ), v.findViewById(R.id.minusMagnifyLabel))
        // 应用负一屏壁纸（静态图或视频）
        applyMinusWallpaper()
        applyMinusTheme()
        // 巡航红绿灯条：负一屏底栏内、三个快捷圆右侧。ViewHolder 重建后必须重挂，
        // 否则 NavInfoHost 继续往旧 View 渲染，负一屏上看到的是已脱离窗口树的空容器。
        minusLightBar = v.findViewById(R.id.cruiseLight)
        if (navInfoHost != null) navInfoHost?.attachMinusLightBar(minusLightBar)
        // 若 musicHost 已就绪，立即同步一次当前音乐到负一屏横条
        if (::musicHost.isInitialized) musicHost.refresh()
        // 大号时钟等负一屏偏好
        applyMinusPrefs()
        // 大时钟手势：点按开日历、长按拖动移动、长按松手调大小
        setupClockGestures()
        // 调整大小时的提示外框（叠在页面上层，跟随时钟位置/尺寸）
        setupClockEditFrame(v)
        // 横条播放进度：进入负一屏立即刷新一次，之后每秒轮询
        lastLunarKey = ""
        updateMinusLunar()
        startMinusProgressTick()
        updateMinusProgress()
        // 进度条支持拖动/点按跳转
        minusRoot?.findViewById<android.widget.SeekBar>(R.id.minusProgress)?.apply {
            // 按住进度条时禁止 ViewPager2 横向拦截，否则拖动会被翻页手势抢走
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
            setOnSeekBarChangeListener(
                object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        sb: android.widget.SeekBar?,
                        value: Int,
                        fromUser: Boolean,
                    ) {
                        if (!fromUser) return
                        minusSeeking = true
                        minusRoot?.findViewById<TextView>(R.id.minusPosTime)?.text =
                            formatPlayTime(minusDurationMs * value / 1000L)
                    }

                    override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {
                        minusSeeking = true
                    }

                    override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                        val dur = minusDurationMs
                        if (dur > 0L && ::musicHost.isInitialized) {
                            musicHost.seekTo(dur * (sb?.progress ?: 0) / 1000L)
                        }
                        minusSeeking = false
                    }
                }
            )
        }
    }

    // ---------------- 负一屏底栏：空调内外循环 ----------------

    /**
     * 不再画底圆，颜色直接填进车身内部（图标取自原车面板的车身剪影）：
     *   内循环 = 蓝色(#0A84FF)车身
     *   外循环 = 灰色(#5A5D63)车身
     *   读不到车机 = 与自身外观一致，也是灰色车身
     * 每帧重设 tint，所以点击切换可以立刻变色（乐观更新在 toggleRecirc 里）。
     */
    private fun applyRecircIcon() {
        val icon = minusRecircIcon ?: return
        // 两套成品图（车身已染好色、箭头白色内置），直接换图，不做运行时 tint
        icon.setImageResource(
            if (recircInner == true) R.drawable.ic_recirc_car_inner else R.drawable.ic_recirc_car_outer
        )
        icon.imageTintList = null
        icon.alpha = 1f
        minusRecirc?.background = null
        applyFanUi()
    }

    /** 后台回读真实状态（车机 binder 调用会阻塞，不能在主线程做） */
    private fun refreshRecircAsync() {
        if (recircBusy) return
        recircBusy = true
        val app = applicationContext
        thread {
            val inner = CarProps.getBool(app, RECIRC_SERVICE, PROP_RECIRC_ON, RECIRC_AREA)
            val fanRaw = CarProps.getInt(app, RECIRC_SERVICE, PROP_FAN_SPEED_RX, RECIRC_AREA)
            val fan = fanRaw?.let { raw ->
                when {
                    raw <= 1 -> 0      // 回读 1（或 0）= 空调关闭
                    raw > 9 -> 0       // 有效回读 2~9，超过 9 视为无有效数据
                    else -> raw - 1    // 原车面板口径：1~8 档 = 回读 - 1
                }
            }
            runOnUiThread {
                recircBusy = false
                recircInner = inner
                // 刚通过手势/语音写过风速：短时间内不拿旧回读覆盖乐观值，避免数字闪回
                if (android.os.SystemClock.elapsedRealtime() - lastFanWriteAt > 1500L) {
                    fanLevel = fan
                }
                applyRecircIcon()
                applyFanUi()
            }
        }
    }

    /** 内外循环按钮下方的风速数字：0=关或读不到（次级色），有风=主文字色 */
    private fun applyFanUi() {
        val tv = minusFanSpeed ?: return
        val level = fanLevel ?: 0
        tv.text = level.toString()
        // 白底黑边由 StrokeTextView + 图标 vector 自带，不跟主题变色
        tv.setTextColor(0xFFFFFFFF.toInt())
        val rec = when (recircInner) {
            true -> "内循环（点击切换为外循环）"
            false -> "外循环（点击切换为内循环）"
            null -> "内外循环"
        }
        minusRecirc?.contentDescription = "$rec，风速 $level"
    }

    /**
     * 点击切换：只写 vendor 属性（1=内循环 / 0=外循环），写完不回读。
     * 图标先乐观切换给手感，真实状态交给负一屏那套 3 秒轮询去纠正；写失败才回退并提示。
     */
    private fun toggleRecirc() {
        val iv = minusRecirc ?: return
        if (recircBusy) return
        val cur = recircInner
        if (cur == null) {
            Toast.makeText(this, "读不到空调状态：" + (CarProps.lastError ?: "车机未连接"), Toast.LENGTH_SHORT).show()
            refreshRecircAsync()
            return
        }
        val target = if (cur) 0 else 1
        recircBusy = true
        // 先乐观更新让手一碰就有反馈；不回读，等 3 秒轮询拿车机真实值
        recircInner = !cur
        applyRecircIcon()
        iv.animate().scaleX(0.86f).scaleY(0.86f).setDuration(90L).withEndAction {
            iv.animate().scaleX(1f).scaleY(1f).setDuration(90L).start()
        }.start()
        val app = applicationContext
        thread {
            val ok = CarProps.setInt(app, RECIRC_SERVICE, PROP_RECIRC_SET, 0, target)
            runOnUiThread {
                recircBusy = false
                if (!ok) {
                    recircInner = cur   // 写失败：退回原状态
                    applyRecircIcon()
                    Toast.makeText(
                        this,
                        "切换" + (if (target == 1) "内循环" else "外循环") + "失败：" +
                            (CarProps.lastError ?: "未知原因"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    // ---------------- 负一屏底栏：空调状态 + 温度 ----------------

    /** 按当前回读状态刷新空调按钮文字与颜色（A/C 开=蓝，关=主文字色，未知=--） */
    private fun applyAcUi() {
        val state = minusAcState ?: return
        val temp = minusAcTemp ?: return
        val pal = UiTheme.palette(this)
        val on = acOn
        state.text = when (on) {
            true -> "A/C 开"
            false -> "A/C 关"
            null -> "A/C"
        }
        val tempText = acTempExtreme ?: acTempC?.let { c ->
            if (c % 1f == 0f) "${c.toInt()}°" else "%.1f°".format(c)
        } ?: "--"
        temp.text = tempText
        val color = if (on == true) 0xFF0A84FF.toInt() else pal.textPrimary
        state.setTextColor(color)
        temp.setTextColor(color)
        state.setShadowLayer(4f, 0f, 2f, 0x66000000.toInt())
        temp.setShadowLayer(4f, 0f, 2f, 0x66000000.toInt())
        minusAcBox?.contentDescription = "空调 $tempText ${state.text}，点击打开空调面板"
    }

    /** 后台回读空调状态与温度（binder 阻塞，不能放主线程） */
    private fun refreshAcAsync() {
        if (acBusy) return
        acBusy = true
        val app = applicationContext
        thread {
            val on = CarProps.getBool(app, RECIRC_SERVICE, PROP_AC_ON, RECIRC_AREA)
            val raw = CarProps.getInt(app, RECIRC_SERVICE, PROP_AC_TEMP_RX, AC_TEMP_AREA)
                ?: CarProps.getInt(app, RECIRC_SERVICE, PROP_AC_TEMP_SET, AC_TEMP_AREA)
            runOnUiThread {
                acBusy = false
                acOn = on
                if (raw != null &&
                    android.os.SystemClock.elapsedRealtime() - lastTempWriteAt > 1500L
                ) {
                    when (raw) {
                        1 -> { acTempExtreme = "LO"; acTempC = null }
                        254 -> { acTempExtreme = "HI"; acTempC = null }
                        else -> {
                            acTempExtreme = null
                            // 面板编码：℃ = raw/2 + 14（raw 6→17.0，26→27.0）
                            acTempC = (raw / 2f + 14f).coerceIn(17f, 27f)
                        }
                    }
                }
                applyAcUi()
            }
        }
    }

    /** 点击空调按钮：打开系统空调面板（同应用网格里的「空调」入口） */
    private fun openClimatePanel() {
        if (!ClimateHost.open(this)) {
            Toast.makeText(this, getString(R.string.climate_open_failed), Toast.LENGTH_SHORT).show()
        }
    }

    /** 启动负一屏进度轮询（幂等：Activity 重建时复用同一个 runnable） */
    private fun startMinusProgressTick() {
        if (minusProgressTick != null) return
        val r = object : Runnable {
            override fun run() {
                updateMinusProgress()
                minusProgressHandler.postDelayed(this, 1000L)
            }
        }
        minusProgressTick = r
        minusProgressHandler.post(r)
    }

    /** 刷新负一屏横条进度条与已播/总时长（负一屏不可见时不做事，避免无谓刷新） */
    private fun updateMinusProgress() {
        val root = minusRoot ?: return
        if (!root.isShown) return
        // 内外循环状态：每 3 秒回读一次，跟随车机面板/语音对内外循环的改动（后台线程，避免 binder 阻塞 UI）
        if (++recircTick % 3 == 0) {
            refreshRecircAsync()
            refreshAcAsync()
        }
        val bar = root.findViewById<android.widget.SeekBar>(R.id.minusProgress) ?: return
        // 农历/节日/节气按天刷新（每秒 tick 里做日期比较，跨天才真正重算）
        updateMinusLunar()
        val posTv = root.findViewById<TextView>(R.id.minusPosTime) ?: return
        val durTv = root.findViewById<TextView>(R.id.minusDurTime) ?: return
        val progress = if (::musicHost.isInitialized) musicHost.playbackProgress() else null
        // 会话判定：有歌名或能拿到播放进度（车机 32 位下 playbackProgress 可能暂不可用，
        // 只靠它判断会误隐藏控件，故带上歌名一起判断）
        val hasSession = (minusSong?.text?.isNotEmpty() == true) || progress != null
        // 没有会话时不显示时间+进度条：用 INVISIBLE 而不是 GONE，保留它占的宽度，
        // 右边三个播放控件才会一直贴在最右侧（GONE 会让它们跟着内容左移）
        minusProgressArea?.visibility = if (hasSession) View.VISIBLE else View.INVISIBLE
        // 播放控件常驻且在横条最右侧（布局本来就贴右），没歌时也要能点播放拉起绑定的音乐 App
        minusMusicArea?.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        if (progress == null) {
            minusDurationMs = 0L
            if (!minusSeeking) {
                bar.progress = 0
                posTv.text = "00:00"
            }
            durTv.text = "00:00"
        } else {
            val (pos, dur) = progress
            minusDurationMs = dur
            durTv.text = formatPlayTime(dur)
            // 用户正在拖动时不要覆盖其预览位置
            if (!minusSeeking) {
                bar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                posTv.text = formatPlayTime(pos)
            }
        }
    }

    /** 毫秒 → mm:ss（超过 1 小时用 h:mm:ss） */
    private fun formatPlayTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }

    /** 负一屏底部 6 个按钮（回家/公司/收藏/上一首/播放/下一首）的放大选择：
     *  按住不放（约 250ms）→ 进入放大态，仿 macOS Dock 效果：离手指越近的图标放大越多、渐远平滑回落，
     *  放大以按钮底部为锚点只向上凸起（超出 dock 栏，不向下溢出屏幕被裁）；
     *  手指滑动时整排图标「一个接一个」跟随放大，松手执行离手指最近的按钮；
     *  快速单击（未触发长按）仍走原 onClick 直行，不改变原有响应。 */
    /** 负一屏底部 6 个按钮（回家/公司/收藏/上一首/播放/下一首）的放大选择：
     *  按住不放（约 250ms）→ 进入放大态，仿 macOS Dock 效果：离手指越近的图标放大越多、渐远平滑回落，
     *  放大以按钮底部为锚点只向上凸起（超出 dock 栏）；同时按放大后的实际宽度横向推开相邻按钮，
     *  保持图标之间的空隙不重叠（macOS Dock 的核心：放大不只是缩放，还把旁边图标向外挤）。
     *  手指滑动时整排图标「一个接一个」跟随放大并推开，松手执行离手指最近的按钮；
     *  快速单击（未触发长按）仍走原 onClick 直行，不改变原有响应。 */
    private fun setupMinusMagnifySelect(buttons: List<View>, label: TextView) {
        if (buttons.size < 2) return
        val density = resources.displayMetrics.density
        val maxScale = 2.5f
        val longPressMs = 250L
        val radius = 90f * density  // 放大影响半径：手指距按钮中心在此范围内按距离渐变放大
        val groupGap = 120f * density  // 超过此横向间距视为另一组（左侧 3 个 vs 右侧 3 个，中间隔着歌名/进度条）
        var downBtn: View? = null
        var active = false
        var downRawX = 0f
        var downRawY = 0f

        fun centerOf(v: View, loc: IntArray): Pair<Float, Float> {
            v.getLocationOnScreen(loc)
            return Pair(loc[0] + v.width / 2f, loc[1] + v.height / 2f)
        }
        // 底部锚点：放大只向上凸起（超过 dock 栏），不向下溢出屏幕
        fun ensurePivot(v: View) {
            val px = v.width / 2f
            val py = v.height.toFloat()
            if (v.pivotX != px || v.pivotY != py) { v.pivotX = px; v.pivotY = py }
        }
        // macOS Dock 式放大 + 推开：按手指距离平滑缩放，并按放大后宽度重排，保持空隙不重叠
        fun applyMagnify(fx: Float, fy: Float) {
            val loc = IntArray(2)
            // 计算每个按钮屏幕中心 + 目标 scale，按屏幕 x 排序
            val items = buttons.map { b ->
                val (cx, cy) = centerOf(b, loc)
                val dx = fx - cx; val dy = fy - cy
                val d = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                val s = if (d < radius) (1f + (maxScale - 1f) * (1f - d / radius)).coerceIn(1f, maxScale) else 1f
                arrayOf(b, cx, cy, s)
            }.sortedBy { it[1] as Float }

            // 分组：横向间距超过 groupGap 的按钮属于不同 Dock 段
            val groups = mutableListOf<MutableList<Array<Any>>>()
            for (it in items) {
                val last = groups.lastOrNull()?.lastOrNull()
                if (last != null && (it[1] as Float) - (last[1] as Float) < groupGap) groups.last().add(it)
                else groups.add(mutableListOf(it))
            }

            // 每组内：先定 scale，再按放大后宽度从左到右重排（推开），保持原始空隙
            var maxS = 0f
            var maxItem: Array<Any>? = null
            for (g in groups) {
                for (it in g) {
                    val b = it[0] as View; val s = it[3] as Float
                    ensurePivot(b); b.scaleX = s; b.scaleY = s
                    if (s > maxS) { maxS = s; maxItem = it }
                }
                // 原始空隙：相邻两按钮「下一左边界 - 当前右边界」
                val gaps = FloatArray(g.size)
                for (i in 0 until g.size - 1) {
                    gaps[i] = ((g[i + 1][1] as Float) - (g[i + 1][0] as View).width / 2f) - ((g[i][1] as Float) + (g[i][0] as View).width / 2f)
                }
                var cursor = (g[0][1] as Float) - (g[0][0] as View).width / 2f  // 组左边界
                for (i in g.indices) {
                    val b = g[i][0] as View; val cx = g[i][1] as Float; val s = g[i][3] as Float
                    val newW = b.width * s
                    val targetCx = cursor + newW / 2f
                    b.translationX = targetCx - cx
                    cursor += newW + gaps[i]
                }
            }

            // 在当前放大最多的图标头顶显示功能文字
            val top = maxItem
            if (top != null && maxS > 1.05f) {
                val b = top[0] as View; val cx = top[1] as Float; val cy = top[2] as Float; val s = top[3] as Float
                val txt = b.contentDescription?.toString() ?: ""
                if (label.text?.toString() != txt) label.text = txt
                label.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                val lw = label.measuredWidth; val lh = label.measuredHeight
                val gap = 10f * density
                // 放大以底部为锚点：放大后顶部 = 底部 - 高*s = (cy + h/2) - h*s
                val topY = (cy + b.height / 2f) - b.height * s
                label.translationX = cx - lw / 2f
                label.translationY = topY - lh - gap
                label.visibility = View.VISIBLE
            } else {
                label.visibility = View.GONE
            }
        }
        fun resetMagnify() {
            for (b in buttons) { b.scaleX = 1f; b.scaleY = 1f; b.translationX = 0f }
            label.visibility = View.GONE
        }
        fun nearest(fx: Float, fy: Float): View? {
            val loc = IntArray(2)
            var best: View? = null
            var bestD = Float.MAX_VALUE
            for (b in buttons) {
                val (cx, cy) = centerOf(b, loc)
                val dx = fx - cx; val dy = fy - cy
                val d = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                if (d < bestD) { bestD = d; best = b }
            }
            return if (bestD <= radius) best else null
        }
        val longPress = Runnable {
            if (downBtn != null) {
                active = true
                // 长按生效后接管手势，阻止 ViewPager2 把横向滑动当成翻页
                downBtn!!.parent?.requestDisallowInterceptTouchEvent(true)
                applyMagnify(downRawX, downRawY)
            }
        }
        val listener = View.OnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downBtn = v
                    active = false
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    ensurePivot(v)
                    v.postDelayed(longPress, longPressMs)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (active) { applyMagnify(ev.rawX, ev.rawY); true } else false
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPress)
                    val wasActive = active
                    val target = if (wasActive) nearest(ev.rawX, ev.rawY) else downBtn
                    active = false
                    downBtn = null
                    resetMagnify()
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (wasActive) { target?.performClick(); true } else false
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPress)
                    active = false
                    downBtn = null
                    resetMagnify()
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    false
                }
                else -> false
            }
        }
        buttons.forEach { it.setOnTouchListener(listener) }
    }

    /** 负一屏壁纸：follow=跟随桌面（root 壁纸透出，根背景透明）/ image=独立静态图 / video=独立视频。
     *  未设置时默认跟随桌面（root 壁纸透过负一屏显示）。 */
    private fun applyMinusWallpaper() {
        val root = minusRoot ?: run { android.util.Log.w("NUI.Main", "applyMinusWallpaper: minusRoot=null"); return }
        val video = minusVideo
        // onBindViewHolder 可能在 wallpaper 初始化前就绑定负一屏（ViewPager2 预加载），做保护
        if (!::wallpaper.isInitialized) { root.background = null; video?.visibility = View.GONE; return }
        // 按当前槽位文件类型自动判断：视频 → 播放；图片 → 显示；无文件 → 跟随桌面
        val path = wallpaper.minusWallpaperPath()
        val uri = wallpaper.minusWallpaperVideoUri()
        if ((!path.isNullOrBlank() || uri != null) && video != null) {
            root.background = null
            ivMinusWallpaper?.visibility = View.GONE
            video.visibility = View.VISIBLE
            video.onError = { what, extra ->
                android.widget.Toast.makeText(
                    this@MainActivity,
                    "视频壁纸播放失败（code=$what/$extra），已回退桌面壁纸",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                video.visibility = View.GONE
                root.background = null
            }
            // 随机壁纸抽到视频：直接播放 SAF content:// 源，不复制大文件
            if (uri != null) video.setVideo(uri) else video.setVideo(path!!)   // centerCrop 铺满、静音循环
        } else {
            val bmp = wallpaper.minusWallpaperBitmap()
            video?.release()
            video?.visibility = View.GONE
            if (bmp != null) {
                ivMinusWallpaper?.visibility = View.VISIBLE
                root.background = null
                ivMinusWallpaper?.setImageBitmap(bmp)   // centerCrop 铺满
            } else {
                // 跟随桌面
                ivMinusWallpaper?.setImageDrawable(null)
                ivMinusWallpaper?.visibility = View.GONE
                root.background = null       // 透明，透出 root 壁纸
            }
        }
    }

    /** 负一屏底部横条：背景与字体颜色随外观（与 dock 一致）。扁横条内导航只显彩色圆。
     *  玻璃质感：顶部稍亮（高光）向底部渐暗的半透明底 + 细描边，壁纸透出，接近 iOS 毛玻璃。 */
    private fun applyMinusTheme() {
        val pal = UiTheme.palette(this)
        val dark = UiTheme.isDark(this)
        val dp = resources.displayMetrics.density
        // 顶部高光 32% → 底部 25% 的半透明渐变；深色带冷灰白描边，浅色带淡灰描边
        minusBar?.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                if (dark) 0x521F242C.toInt() else 0x52E8E8ED.toInt(),
                if (dark) 0x401F242C.toInt() else 0x40E8E8ED.toInt(),
            )
        ).apply {
            setStroke((1 * dp).toInt(), if (dark) 0x33FFFFFF.toInt() else 0x1F000000.toInt())
        }
        // 低栏变透明后文字加淡阴影，保证亮壁纸上可读
        val shadow = if (dark) 0x66000000.toInt() else 0x40000000.toInt()
        val posTv = minusRoot?.findViewById<TextView>(R.id.minusPosTime)
        val durTv = minusRoot?.findViewById<TextView>(R.id.minusDurTime)
        for (tv in listOfNotNull(
            minusSong, minusArtist, posTv, durTv,
        )) {
            tv.setShadowLayer(4f, 0f, 2f, shadow)
        }
        minusSong?.setTextColor(pal.textPrimary)
        // 歌手同用主文字色：次级灰在半透横条+亮壁纸上对比不足（与日期同处理）
        minusArtist?.setTextColor(pal.textPrimary)
        posTv?.setTextColor(pal.textPrimary)
        durTv?.setTextColor(pal.textPrimary)
        // 播放进度：绿色进度 + 半透明轨道（轨道要够明显，否则透亮壁纸上几乎看不见）
        minusRoot?.findViewById<android.widget.ProgressBar>(R.id.minusProgress)?.apply {
            progressTintList = ColorStateList.valueOf(0xFF34C759.toInt())
            progressBackgroundTintList =
                ColorStateList.valueOf(if (dark) 0x77FFFFFF.toInt() else 0x55000000.toInt())
        }
        // 三颗导航彩色圆内的图标：与 page0 运行时一致染 dockIconTint
        val tint = ColorStateList.valueOf(pal.dockIconTint)
        for (id in intArrayOf(R.id.shortcutNavHome, R.id.shortcutNavCompany, R.id.shortcutNavFavorite)) {
            minusRoot?.findViewById<ImageView>(id)?.imageTintList = tint
        }
        // 音乐控制键：播放键为绿色实心圆、上下曲为深色半透圆，图标固定白色（与桌面音乐卡一致），不随 dock 染色
        val whiteTint = ColorStateList.valueOf(0xFFFFFFFF.toInt())
        minusRoot?.findViewById<ImageView>(R.id.btnMinusPrev)?.imageTintList = whiteTint
        minusRoot?.findViewById<ImageView>(R.id.btnMinusPlay)?.imageTintList = whiteTint
        minusRoot?.findViewById<ImageView>(R.id.btnMinusNext)?.imageTintList = whiteTint
        // 空调按钮颜色也随深浅色主题重算
        applyAcUi()
        applyFanUi()
    }

    /** 应用负一屏偏好：大号时钟玻璃效果 + 恢复位置/字号 + 重置闲置自动进入计时 */
    private fun applyMinusPrefs() {
        minusBigClock?.visibility = View.VISIBLE
        applyBigClockGlass()
        // 恢复上次拖动的位置与字号
        val (txDp, tyDp, scale) = UiTheme.minusClockTransform(this)
        val d = resources.displayMetrics.density
        minusBigClock?.translationX = txDp * d
        minusBigClock?.translationY = tyDp * d
        applyClockScale(scale)
        minusBigClock?.let { c -> c.post { clampClockInsideParent(c) } }
        setupAutoMinusTimer()
    }

    /**
     * 大时钟手势：
     * - 点按（未长按）→ 打开日历 App；
     * - 长按不松手后拖动 → 移动位置，松手保存；
     * - 长按后原地松手 → 进入"调整大小"模式：时钟外出现提示框，拖动框的边缘缩放，点按完成。
     * 长按触发前移动（如想翻页）不拦截，交给 ViewPager2。
     */
    private fun setupClockGestures() {
        val clock = minusBigClock ?: return
        clock.isClickable = true
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        clock.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    clockDownRawX = e.rawX
                    clockDownRawY = e.rawY
                    clockStartTx = v.translationX
                    clockStartTy = v.translationY
                    clockMoved = false
                    clockLongPressed = false
                    if (!clockResizing) {
                        val r = Runnable {
                            clockLongPressed = true
                            // 长按触发即亮出编辑外框（明确告诉用户"现在可以拖了"）
                            showClockEditFrame()
                            // 长按后自己接管手势，避免 ViewPager2 把拖动当成翻页
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        }
                        clockLongPress = r
                        clockHandler.postDelayed(r, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (clockResizing) {
                        // 调整模式：只有右下角圆点会缩放，点在时钟上不算拖动
                        true
                    } else if (clockLongPressed) {
                        val dx = e.rawX - clockDownRawX
                        val dy = e.rawY - clockDownRawY
                        if (!clockMoved && (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop)) {
                            clockMoved = true
                        }
                        v.translationX = clockStartTx + dx
                        v.translationY = clockStartTy + dy
                        clampClockInsideParent(v)
                        syncClockEditFrame()
                        true
                    } else {
                        // 长按触发前就移动了（例如想翻页）：撤销长按并把滑动还给 ViewPager2
                        if (kotlin.math.abs(e.rawX - clockDownRawX) > slop ||
                            kotlin.math.abs(e.rawY - clockDownRawY) > slop
                        ) {
                            cancelClockLongPress()
                        }
                        false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    cancelClockLongPress()
                    if (clockResizing) {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        saveClockTransform()
                        // 调整模式里点按（没拖动）= 完成
                        if (!clockMoved) exitClockResizeMode(true)
                    } else if (clockLongPressed) {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        if (clockMoved) {
                            saveClockTransform()
                            hideClockEditFrame()
                            NuiToast.show(this@MainActivity, "时钟位置已保存")
                        } else {
                            // 长按后原地松手 → 出现外框，进入调整大小模式
                            enterClockResizeMode()
                        }
                    } else {
                        openCalendarApp()
                    }
                    clockLongPressed = false
                    clockMoved = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelClockLongPress()
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (clockResizing) {
                        saveClockTransform()
                        exitClockResizeMode(false)
                    } else {
                        if (clockMoved) saveClockTransform()
                        // 长按后手势被系统打断：收起编辑外框，避免留在界面上
                        hideClockEditFrame()
                    }
                    clockLongPressed = false
                    clockMoved = false
                    true
                }
                else -> false
            }
        }
    }

    /** 右下角圆点的拖拽：以时钟左上角为锚点，往右下拉变大、往左上收变小 */
    private fun setupClockResizeHandle(handle: View) {
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 圆点拖动时禁止 ViewPager2 拦截，避免被当成翻页
                    handle.parent?.requestDisallowInterceptTouchEvent(true)
                    clockHandleDownX = e.rawX
                    clockHandleDownY = e.rawY
                    clockHandleStartScale = clockScale
                    clockHandleStartW = minusBigClock?.width ?: 0
                    clockHandleStartH = minusBigClock?.height ?: 0
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (clockHandleStartW > 0 && clockHandleStartH > 0) {
                        val dx = e.rawX - clockHandleDownX
                        val dy = e.rawY - clockHandleDownY
                        // 横/纵位移按宽高比例取平均，再乘到起始倍率
                        val ratio = 1f + (dx / clockHandleStartW + dy / clockHandleStartH) / 2f
                        applyClockScale(clockHandleStartScale * ratio)
                        syncClockEditFrame()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handle.parent?.requestDisallowInterceptTouchEvent(false)
                    saveClockTransform()
                    true
                }
                else -> false
            }
        }
    }

    private fun enterClockResizeMode() {
        clockResizing = true
        showClockEditFrame()
        NuiToast.show(this@MainActivity, "拖动右下角把手调整大小，点按完成")
    }

    private fun exitClockResizeMode(saved: Boolean) {
        clockResizing = false
        hideClockEditFrame()
        if (saved) NuiToast.show(this@MainActivity, "时钟大小已保存")
    }

    /** 创建全屏遮罩 + 调整外框 + 右下角拖拽把手（叠在页面最上层） */
    private fun setupClockEditFrame(root: View) {
        val page = root as? ViewGroup ?: return
        clockEditScrim?.let { (it.parent as? ViewGroup)?.removeView(it) }
        clockEditFrame?.let { (it.parent as? ViewGroup)?.removeView(it) }
        clockEditHandle?.let { (it.parent as? ViewGroup)?.removeView(it) }
        // 遮罩：点按时钟以外的任何位置即保存并退出调整模式（符合直觉）
        val scrim = View(this).apply {
            background = android.graphics.drawable.ColorDrawable(0x22000000)
            visibility = View.GONE
            setOnTouchListener { sv, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    // 调整模式下遮罩独占手势，避免横向滑动被 ViewPager2 当成翻页
                    sv.parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    sv.parent?.requestDisallowInterceptTouchEvent(false)
                    saveClockTransform()
                    exitClockResizeMode(true)
                }
                true
            }
        }
        page.addView(
            scrim,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        clockEditScrim = scrim
        val f = View(this).apply {
            background = getDrawable(R.drawable.bg_clock_edit_frame)
            visibility = View.GONE
        }
        page.addView(
            f,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            )
        )
        clockEditFrame = f
        // 把手尺寸（iOS 风格灰色 L 形，比外框线粗、颜色明显不同，一眼看出这里能拖）
        val handleSize = (56 * resources.displayMetrics.density).toInt()
        val h = View(this).apply {
            background = getDrawable(R.drawable.bg_clock_resize_handle)
            visibility = View.GONE
        }
        page.addView(
            h,
            FrameLayout.LayoutParams(handleSize, handleSize, Gravity.TOP or Gravity.START)
        )
        clockEditHandle = h
        setupClockResizeHandle(h)
        // 字号缩放会改变时钟尺寸，布局变化后外框跟随
        minusBigClock?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (clockResizing) syncClockEditFrame()
        }
    }

    private fun showClockEditFrame() {
        val f = clockEditFrame ?: return
        syncClockEditFrame()
        clockEditScrim?.visibility = View.VISIBLE
        f.visibility = View.VISIBLE
        clockEditHandle?.visibility = View.VISIBLE
    }

    private fun hideClockEditFrame() {
        clockEditScrim?.visibility = View.GONE
        clockEditFrame?.visibility = View.GONE
        clockEditHandle?.visibility = View.GONE
    }

    /** 外框与右下角把手跟随时钟（外框向外扩 8dp，把手贴在外框右下角、向外偏 4dp） */
    private fun syncClockEditFrame() {
        val clock = minusBigClock ?: return
        val f = clockEditFrame ?: return
        val parent = clock.parent as? View ?: return
        if (parent.width <= 0) return
        val inset = (8 * resources.displayMetrics.density).toInt()
        val left = (clock.left + clock.translationX - inset).toInt()
        val top = (clock.top + clock.translationY - inset).toInt()
        val w = clock.width + inset * 2
        val h = clock.height + inset * 2
        val lp = f.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && (lp.leftMargin != left || lp.topMargin != top ||
                lp.width != w || lp.height != h)
        ) {
            lp.leftMargin = left
            lp.topMargin = top
            lp.width = w
            lp.height = h
            f.layoutParams = lp
        }
        val hp = clockEditHandle?.layoutParams as? FrameLayout.LayoutParams ?: return
        // L 形两臂中线（图内 47/56 处）压在白框线上，外拐角略突出于白框右下角（iOS 编辑界面样式）
        val armCenter = hp.width * 47f / 56f
        val hx = (left + w - armCenter).toInt()
        val hy = (top + h - armCenter).toInt()
        if (hp.leftMargin != hx || hp.topMargin != hy) {
            hp.leftMargin = hx
            hp.topMargin = hy
            clockEditHandle?.layoutParams = hp
        }
    }

    private fun cancelClockLongPress() {
        clockLongPress?.let { clockHandler.removeCallbacks(it) }
        clockLongPress = null
    }

    /** 按基准字号 × 系数设置大时钟三行文字（0.55~2.0 倍） */
    private fun applyClockScale(scale: Float) {
        val clock = minusBigClock ?: return
        if (clockBaseTimeSp <= 0f) return
        val s = scale.coerceIn(0.55f, 2f)
        clock.findViewById<TextView>(R.id.minusBigTime)
            ?.setTextSize(TypedValue.COMPLEX_UNIT_SP, clockBaseTimeSp * s)
        clock.findViewById<TextView>(R.id.minusBigDate)
            ?.setTextSize(TypedValue.COMPLEX_UNIT_SP, clockBaseDateSp * s)
        clock.findViewById<TextView>(R.id.minusLunar)
            ?.setTextSize(TypedValue.COMPLEX_UNIT_SP, clockBaseLunarSp * s)
        if (clockBaseWeatherSp > 0f) {
            clock.findViewById<TextView>(R.id.minusBigWeather)
                ?.setTextSize(TypedValue.COMPLEX_UNIT_SP, clockBaseWeatherSp * s)
        }
        clockScale = s
    }

    /** 拖动/缩放后限制在负一屏页面内，避免时钟被拖出屏幕 */
    private fun clampClockInsideParent(v: View?) {
        val clock = v ?: minusBigClock ?: return
        val parent = clock.parent as? View ?: return
        if (parent.width <= 0 || parent.height <= 0) return
        val baseLeft = clock.left - clock.translationX
        val baseTop = clock.top - clock.translationY
        val minTx = -baseLeft
        val maxTx = (parent.width - clock.width - baseLeft).coerceAtLeast(minTx)
        val minTy = -baseTop
        val maxTy = (parent.height - clock.height - baseTop).coerceAtLeast(minTy)
        clock.translationX = clock.translationX.coerceIn(minTx, maxTx)
        clock.translationY = clock.translationY.coerceIn(minTy, maxTy)
    }

    /** 保存大时钟相对默认位置的偏移（dp）与字号缩放 */
    private fun saveClockTransform() {
        val clock = minusBigClock ?: return
        val d = resources.displayMetrics.density
        UiTheme.setMinusClockTransform(this, clock.translationX / d, clock.translationY / d, clockScale)
    }

    /** 点按大时钟 → 打开日历 App（找不到任何日历时右上角提示） */
    private fun openCalendarApp() {
        val candidates = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR),
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(android.net.Uri.parse("content://com.android.calendar/time"), "time/epoch"),
            Intent(Intent.ACTION_MAIN).setPackage("com.android.calendar"),
            Intent(Intent.ACTION_MAIN).setPackage("com.google.android.calendar"),
        )
        for (i in candidates) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = try {
                packageManager.resolveActivity(i, 0)
            } catch (_: Exception) {
                null
            }
            if (resolved != null) {
                try {
                    startActivity(i)
                    return
                } catch (_: Exception) {
                }
            }
        }
        NuiToast.show(this, "未找到日历应用")
    }

    /** 大号时钟 iOS 26 式玻璃效果：fill 极淡（像透明玻璃）、只有描边不透明（边缘清晰）、弱阴影保证可读。 */
    private fun applyBigClockGlass() {
        val timeTv = minusBigClock?.findViewById<TextView>(R.id.minusBigTime)
        val dateTv = minusBigClock?.findViewById<TextView>(R.id.minusBigDate)
        val lunarTv = minusBigClock?.findViewById<TextView>(R.id.minusLunar)
        val weatherTv = minusBigClock?.findViewById<TextView>(R.id.minusBigWeather)
        for (tv in listOfNotNull(timeTv, dateTv, lunarTv, weatherTv)) {
            val p: android.graphics.Paint = tv.paint
            p.strokeWidth = if (tv === timeTv) 3f else 2f
            p.style = android.graphics.Paint.Style.FILL_AND_STROKE
            p.color = if (tv === timeTv) 0x2EFFFFFF.toInt() else 0x40FFFFFF.toInt()  // fill 18%/25%，透明玻璃
            // 描边颜色单独设（stroke 用 setStrokeColor）：只有边缘不透明
            try {
                val m = android.graphics.Paint::class.java.getMethod("setStrokeColor", Int::class.javaPrimitiveType)
                m.invoke(p, if (tv === timeTv) 0xE6FFFFFF else 0xD9FFFFFF)
            } catch (_: Exception) {}
            // 弱阴影：iOS 26 玻璃字几乎无阴影，仅保留一点保证壁纸上可读
            tv.setShadowLayer(6f, 0f, 2f, 0x26000000.toInt())
            tv.invalidate()
        }
    }

    /** NUI 原有白色矢量天气图标（按天气码映射） */
    private fun weatherIconRes(code: Int): Int = when (code) {
        0 -> R.drawable.ic_weather_sunny
        1, 2 -> R.drawable.ic_weather_partly
        3 -> R.drawable.ic_weather_cloudy
        45, 48 -> R.drawable.ic_weather_fog
        51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82 -> R.drawable.ic_weather_rain
        71, 73, 75, 77, 85, 86 -> R.drawable.ic_weather_snow
        95, 96, 99 -> R.drawable.ic_weather_thunder
        else -> R.drawable.ic_weather_default
    }

    /** 设置页切换天气源后：清掉旧展示并立即按新源重新拉取 */
    fun onWeatherSourceChanged() {
        updateDesktopWeather(null)
        updateMinusWeather(null)
        if (::weatherFetcher.isInitialized) weatherFetcher.onSourceChanged()
    }

    /** 原厂天气背景图映射（原车 HumaxClimate 天气小组件的 7 张背景） */
    private fun weatherBgRes(info: WeatherFetcher.WeatherInfo): Int = when (info.weatherCode) {
        0 -> R.drawable.weather_bg_sunny
        1, 2, 3 -> R.drawable.weather_bg_cloudy
        45, 48 -> R.drawable.weather_bg_fog
        in 51..67, in 80..82 -> R.drawable.weather_bg_rainy
        in 71..77, 85, 86 -> R.drawable.weather_bg_snow
        in 95..99 -> R.drawable.weather_bg_rainy
        else -> when {
            info.description.contains("风") -> R.drawable.weather_bg_wind
            else -> R.drawable.weather_bg_haze
        }
    }

    /** 首页与负一屏共用同一套天气图标样式（原白色矢量、无额外着色、0.92 透明度） */
    private fun applyWeatherIcon(iv: ImageView, code: Int) {
        iv.setImageResource(weatherIconRes(code))
        iv.colorFilter = null
        iv.alpha = 0.92f
    }

    /** 桌面右侧面板时间下方的天气行：NUI 矢量天气图标（与负一屏一致）+ 城市/温度/描述；同时刷新音乐卡无封面时的原厂天气背景。 */
    private fun updateDesktopWeather(info: WeatherFetcher.WeatherInfo?) {
        val row = weatherRow ?: return
        if (info == null) {
            row.visibility = View.GONE
            rightPanelWeatherBg?.visibility = View.GONE
            rightPanelWeatherBg?.setImageDrawable(null)
            updateRightPanelBackground()
            return
        }
        val parts = mutableListOf<String>()
        if (info.city.isNotBlank()) parts.add(info.city)
        parts.add("${info.temperature.toInt()}°")
        if (info.description.isNotBlank()) parts.add(info.description)
        weatherText?.text = parts.joinToString("  ")
        weatherIcon?.let { applyWeatherIcon(it, info.weatherCode) }
        if (navInfoHost?.isNavActive() != true) row.visibility = View.VISIBLE
        // 右侧面板整块铺原厂天气图（无音乐封面时可见；有封面时 rightPanelCover 在上层遮挡）
        // 原厂图自带约 58% 透明，先垫一层同主题底色避免直接被壁纸穿透“看不见”
        rightPanelWeatherBg?.let { bg ->
            bg.setImageResource(weatherBgRes(info))
            bg.setBackgroundColor(if (UiTheme.isDark(this)) 0xFF1A1F26.toInt() else 0xFFF2F3F5.toInt())
            bg.alpha = 1f
            bg.visibility = View.VISIBLE
        }
        updateRightPanelBackground()
    }

    /**
     * 刷新负一屏大时钟里的天气行：NUI 矢量天气图标 + `珠海 15° 大雨 14°~18°`。
     * 无天气数据时整行 GONE（不占位、不影响时钟布局）。
     */
    private fun updateMinusWeather(info: WeatherFetcher.WeatherInfo?) {
        val tv = minusRoot?.findViewById<TextView>(R.id.minusBigWeather) ?: return
        val row = minusRoot?.findViewById<View>(R.id.minusBigWeatherRow) ?: tv
        if (info == null) {
            row.visibility = View.GONE
            return
        }
        val lo = info.minTemp.toInt()
        val hi = info.maxTemp.toInt()
        val parts = mutableListOf<String>()
        if (info.city.isNotBlank()) parts.add(info.city)
        parts.add("${info.temperature.toInt()}°")
        if (info.description.isNotBlank()) parts.add(info.description)
        if (hi > lo) parts.add("$lo°~$hi°")
        tv.text = parts.joinToString("  ")
        minusRoot?.findViewById<ImageView>(R.id.minusWeatherIcon)?.let {
            applyWeatherIcon(it, info.weatherCode)
        }
        row.visibility = View.VISIBLE
    }

    /** 刷新大时钟农历/节日/节气行（按天变化，跨天时才重算） */
    private fun updateMinusLunar() {
        val tv = minusRoot?.findViewById<TextView>(R.id.minusLunar) ?: return
        val c = java.util.Calendar.getInstance()
        val y = c.get(java.util.Calendar.YEAR)
        val m = c.get(java.util.Calendar.MONTH) + 1
        val d = c.get(java.util.Calendar.DAY_OF_MONTH)
        val key = "$y-$m-$d"
        if (key == lastLunarKey) return
        lastLunarKey = key
        tv.text = LunarCalendar.describe(y, m, d)
    }

    /** （重新）安排闲置自动进入负一屏；开关关、已在负一屏、导航中、或视频播放窗口
     *  激活时不安排。导航中不自动进负一屏，避免打断驾驶；巡航不受影响（巡航卡可在
     *  负一屏显示）。视频窗口激活（播放或暂停挂在桌面）期间同样不自动翻页，避免把
     *  用户正在看的视频切走；退出导航由 onNavInactive、关闭视频由 VideoHost.onClose
     *  重新调度。 */
    private fun setupAutoMinusTimer() {
        autoMinusHandler.removeCallbacksAndMessages(null)
        autoMinusRunnable = null
        if (!UiTheme.autoMinus(this)) return
        if (binding.viewPager.currentItem == 0) return
        if (navInfoHost?.isNavigating() == true) return   // 仅导航中不调度，巡航正常
        if (::videoHost.isInitialized && videoHost.isActive()) return  // 视频窗口激活中不调度
        if (isCriticalSceneActive()) return                 // 倒车 R / 转向摄像头期间不自动翻页
        val delayMs = UiTheme.autoMinusSeconds(this) * 1_000L
        val r = Runnable {
            if (!isFinishing && !isDestroyed && UiTheme.autoMinus(this) &&
                binding.viewPager.currentItem != 0 &&
                navInfoHost?.isNavigating() != true &&     // 触发时再次确认未在导航
                !(::videoHost.isInitialized && videoHost.isActive()) &&  // 且视频已关闭
                !isCriticalSceneActive()                   // 倒车 R / 转向摄像头期间不自动翻页
            ) {
                binding.viewPager.setCurrentItem(0, true)
            }
        }
        autoMinusRunnable = r
        autoMinusHandler.postDelayed(r, delayMs)
    }

    /** 用户产生操作（触摸/翻页）：重置闲置计时 */
    private fun onUserActive() {
        if (UiTheme.autoMinus(this)) setupAutoMinusTimer()
    }

    // 右侧音乐面板的子 View 会消费触摸事件，ViewPager2 收不到向右的横向滑动。
    // 在 Activity 级别检测：桌面页右缘区域向右滑 → 平滑进入负一屏（page0 在左边）。
    private var edgeDownX = 0f
    private var edgeDownY = 0f
    private var edgeTriggered = false
    /** 上次重置闲置计时的时间戳（ACTION_MOVE 限流用，避免每帧都调 setupAutoMinusTimer） */
    private var lastActiveResetMs = 0L
    /** ViewPager2 是否处于静止（无翻页动画）。动画期间页面被平移，
     *  mapPanel 的屏幕坐标是过渡值，浮窗采样必须等静止。 */
    private var pagerIdle = true
    /** Home 键从负一屏(0)切桌面(1)时置位：onResume 紧跟 onNewIntent 执行，
     *  此刻动画刚开始，不能在里面恢复浮窗（否则按过渡坐标发 showmap，浮窗错位+多建窗口卡顿），
     *  统一交给 SCROLL_STATE_IDLE 的延迟恢复。 */
    private var pendingDesktopFloatRestore = false
    /** 本次手势起始于视频悬浮窗（如拖动进度条）：期间禁止 ViewPager2 翻页与边缘进负一屏，
     *  抬手即恢复。视频窗口很小且贴着右边缘，不拦的话横向拖动进度条会误触发翻页。 */
    private var videoTouchDown = false

    /** 左右边缘上下滑调空调：候选方向（DOWN 在边缘中间区域）与已触发状态 */
    private enum class ClimateSwipeSide { FAN, TEMP }
    private var climateCandidate: ClimateSwipeSide? = null
    private var climateActive = false
    @Volatile private var climatePrefetch: ClimatePrefetch? = null

    /** 手势按下时后台预读的当前空调值，避免用过期缓存作为滑动基准 */
    private class ClimatePrefetch {
        val latch = java.util.concurrent.CountDownLatch(1)
        var fanBase: Int? = null
        var tempBase: Float? = null
    }
    private var climateSide: ClimateSwipeSide? = null
    private var climateDownX = 0f
    private var climateDownY = 0f
    private var climateFanBase = 0
    private var climateFanTarget = 0
    private var climateTempBase = 24f
    private var climateTempTarget = 24f
    private var climateRestoreMapFloat = false
    private var climateRestoreMapDivider = false

    /** 双指水平滑动互换（地图/音乐栏）：桌面页两指一起水平滑超过阈值触发，与底部横条等效 */
    private var swapTwoFingerActive = false
    private var swapTwoFingerTriggered = false
    private var swapTwoFingerStartX = 0f

    /** 触摸点是否落在可见的视频悬浮窗内。 */
    private fun inVideoOverlayTouch(x: Float, y: Float): Boolean {
        if (!(::videoHost.isInitialized && videoHost.isActive())) return false
        val ov = desktopVideoOverlay ?: return false
        if (ov.visibility != View.VISIBLE || !ov.isShown) return false
        val r = android.graphics.Rect()
        if (!ov.getGlobalVisibleRect(r)) return false
        return r.contains(x.toInt(), y.toInt())
    }

    /** 触摸点是否落在可见的音乐面板（右栏）内。
     *  双指互换只在音乐区域触发：地图本身支持双指缩放，若放行地图区域的双指横滑，
     *  会与地图缩放手势冲突（用户捏合缩放地图时被误判成左右互换）。 */
    private fun inMusicPanelTouch(x: Float, y: Float): Boolean {
        val rp = desktopRightPanel ?: return false
        if (rp.visibility != View.VISIBLE) return false
        val r = android.graphics.Rect()
        if (!rp.getGlobalVisibleRect(r)) return false
        return r.contains(x.toInt(), y.toInt())
    }

    // ---------------- 左右边缘上下滑：调风速 / 温度 ----------------

    /** 触摸坐标转为根内容区坐标（扣除系统栏 padding） */
    private fun rootPoint(rawX: Float, rawY: Float): FloatArray {
        val loc = IntArray(2)
        binding.root.getLocationOnScreen(loc)
        return floatArrayOf(
            rawX - loc[0] - binding.root.paddingLeft,
            rawY - loc[1] - binding.root.paddingTop,
        )
    }

    /** 左右边缘中间区域按下时记为候选；只有竖向滑动超过阈值才真正触发 */
    private fun startClimateCandidate(ev: MotionEvent) {
        climateCandidate = null
        val p = rootPoint(ev.rawX, ev.rawY)
        val lx = p[0]
        val ly = p[1]
        val vw = binding.root.width - binding.root.paddingLeft - binding.root.paddingRight
        val vh = binding.root.height - binding.root.paddingTop - binding.root.paddingBottom
        if (vw <= 0 || vh <= 0) return
        if (ly < vh * 0.18f || ly > vh * 0.82f) return
        val edge = 56f * resources.displayMetrics.density
        climateCandidate = when {
            lx <= edge -> ClimateSwipeSide.FAN          // 左侧：风速
            lx >= vw - edge -> ClimateSwipeSide.TEMP    // 右侧：温度
            else -> null
        }
        if (climateCandidate != null) {
            climateDownX = ev.rawX
            climateDownY = ev.rawY
            prefetchClimateFor(climateCandidate!!)
        }
    }

    /** 按下候选后立刻后台回读当前风速/温度，手势真正开始时优先用这个值作为基准 */
    private fun prefetchClimateFor(side: ClimateSwipeSide) {
        val pf = ClimatePrefetch()
        climatePrefetch = pf
        val app = applicationContext
        thread {
            if (side == ClimateSwipeSide.FAN) {
                val raw = CarProps.getInt(app, RECIRC_SERVICE, PROP_FAN_SPEED_RX, RECIRC_AREA)
                pf.fanBase = raw?.let { r ->
                    when {
                        r <= 1 -> 0
                        r > 9 -> 0
                        else -> r - 1
                    }
                }
            } else {
                val raw = CarProps.getInt(app, RECIRC_SERVICE, PROP_AC_TEMP_RX, AC_TEMP_AREA)
                    ?: CarProps.getInt(app, RECIRC_SERVICE, PROP_AC_TEMP_SET, AC_TEMP_AREA)
                pf.tempBase = raw?.let { r ->
                    when (r) {
                        1 -> 17f
                        254 -> 27f
                        else -> (r / 2f + 14f).coerceIn(17f, 27f)
                    }
                }
            }
            pf.latch.countDown()
        }
    }

    private fun freshClimateBase(side: ClimateSwipeSide): Any? {
        val pf = climatePrefetch ?: return null
        return try {
            if (!pf.latch.await(25, java.util.concurrent.TimeUnit.MILLISECONDS)) return null
            if (side == ClimateSwipeSide.FAN) pf.fanBase else pf.tempBase
        } catch (_: InterruptedException) {
            null
        }
    }

    private fun beginClimateGesture(ev: MotionEvent) {
        val side = climateCandidate ?: return
        climateCandidate = null
        climateSide = side
        climateActive = true
        when (side) {
            ClimateSwipeSide.FAN -> {
                val fresh = if (android.os.SystemClock.elapsedRealtime() - lastFanWriteAt > 1500L) {
                    freshClimateBase(ClimateSwipeSide.FAN) as? Int
                } else null
                val base = (fresh ?: fanLevel ?: 0).coerceIn(0, 8)
                climateFanBase = base
                climateFanTarget = base
                // 桌面页（ViewPager 索引 1）左侧调整风速前先临时隐藏高德悬浮地图，避免盖住浮层
                if (binding.viewPager.currentItem == 1 && ::mapHost.isInitialized) {
                    climateRestoreMapFloat = mapHost.isFloatEnabled()
                    climateRestoreMapDivider = mapHost.isDividerShown()
                    mapHost.closeFloat()
                    mapHost.setDividerVisible(false)
                }
                binding.climateOverlay.show(
                    left = true,
                    title = "风速",
                    minValue = 0f,
                    maxValue = 8f,
                    suffix = "",
                    majorTicks = 8,
                    minorPerMajor = 2,
                    value = climateFanTarget.toString(),
                    progress = climateFanTarget / 8f,
                )
            }
            ClimateSwipeSide.TEMP -> {
                val fresh = if (android.os.SystemClock.elapsedRealtime() - lastTempWriteAt > 1500L) {
                    freshClimateBase(ClimateSwipeSide.TEMP) as? Float
                } else null
                val base = (fresh ?: acTempC ?: when (acTempExtreme) {
                    "LO" -> 17f
                    "HI" -> 27f
                    else -> 24f
                }).coerceIn(17f, 27f)
                climateTempBase = (base * 2f).roundToInt() / 2f
                climateTempTarget = climateTempBase
                binding.climateOverlay.show(
                    left = false,
                    title = "温度",
                    minValue = 17f,
                    maxValue = 27f,
                    suffix = "°",
                    majorTicks = 10,
                    minorPerMajor = 2,
                    value = formatClimateTemp(climateTempTarget),
                    progress = (climateTempTarget - 17f) / 10f,
                )
            }
        }
        binding.root.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun updateClimateGesture(ev: MotionEvent) {
        val side = climateSide ?: return
        val dy = ev.rawY - climateDownY
        val h = binding.root.height.toFloat().coerceAtLeast(1f)
        when (side) {
            ClimateSwipeSide.FAN -> {
                // 全量程约半个屏幕高度，上滑增大、下滑减小
                val step = h * 0.055f
                val target = (climateFanBase + (-dy / step).roundToInt()).coerceIn(0, 8)
                if (target != climateFanTarget) {
                    climateFanTarget = target
                    binding.root.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            ClimateSwipeSide.TEMP -> {
                // 每移动约 0.028 屏高变化 0.5℃
                val step = h * 0.028f
                val steps = (-dy / step).roundToInt()
                val target = (climateTempBase + steps * 0.5f).coerceIn(17f, 27f)
                if (abs(target - climateTempTarget) > 0.01f) {
                    climateTempTarget = target
                    binding.root.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                }
            }
        }
        val text = when (side) {
            ClimateSwipeSide.FAN -> climateFanTarget.toString()
            ClimateSwipeSide.TEMP -> formatClimateTemp(climateTempTarget)
        }
        val progress = when (side) {
            ClimateSwipeSide.FAN -> climateFanTarget / 8f
            ClimateSwipeSide.TEMP -> (climateTempTarget - 17f) / 10f
        }
        binding.climateOverlay.update(text, progress)
    }

    /** 手指抬起才提交最终值；ACTION_CANCEL 时取消不写 */
    private fun finishClimateGesture(commit: Boolean) {
        val side = climateSide
        climateActive = false
        climateSide = null
        climateCandidate = null
        binding.climateOverlay.hide()
        if (::mapHost.isInitialized && (climateRestoreMapFloat || climateRestoreMapDivider)) {
            val restore = binding.viewPager.currentItem == 1 && !isFinishing && !isDestroyed
            if (restore) {
                if (climateRestoreMapDivider) mapHost.setDividerVisible(true)
                if (climateRestoreMapFloat) mapHost.showFloat(force = true)
            }
            climateRestoreMapFloat = false
            climateRestoreMapDivider = false
        }
        if (!commit || side == null) return
        when (side) {
            ClimateSwipeSide.FAN -> {
                if (climateFanTarget != climateFanBase) setFanTarget(climateFanTarget, fromOff = climateFanBase == 0)
            }
            ClimateSwipeSide.TEMP -> {
                if (abs(climateTempTarget - climateTempBase) > 0.01f) setTempTarget(climateTempTarget)
            }
        }
    }

    private fun formatClimateTemp(c: Float): String =
        if (abs(c - c.roundToInt()) < 0.01f) "${c.roundToInt()}°"
        else String.format(java.util.Locale.US, "%.1f°", c)

    /** 风速乐观更新 + 后台写车机（写请求排队，连续操作以最后一次为准） */
    private fun setFanTarget(level: Int, fromOff: Boolean = false) {
        val target = level.coerceIn(0, 8)
        fanLevel = target
        applyFanUi()
        lastFanWriteAt = android.os.SystemClock.elapsedRealtime()
        synchronized(climateWriteLock) {
            pendingFanTarget = target
            if (fanWriteBusy) return
            fanWriteBusy = true
        }
        val app = applicationContext
        thread {
            var lastSuccess: Int? = null
            // 原车写鼓风机时可能联动打开 A/C；A/C 原本没开（含空调关闭）时，写完成后再延时关掉 A/C
            val acBefore = CarProps.getBool(app, RECIRC_SERVICE, PROP_AC_ON, RECIRC_AREA)
            val acOffPendingBefore = synchronized(climateWriteLock) { acOffPending }
            val forceAcOff = fromOff || acBefore == false || acOffPendingBefore
            while (true) {
                var exit = false
                val writeValue: Int
                synchronized(climateWriteLock) {
                    val t = pendingFanTarget
                    if (t == null) {
                        fanWriteBusy = false
                        exit = true
                        writeValue = 0
                    } else {
                        pendingFanTarget = null
                        writeValue = t
                    }
                }
                if (exit) {
                    val done = lastSuccess ?: return@thread
                    runOnUiThread {
                        // 队列已清空且当前显示值仍是本次成功值：说明这是最终设置结果
                        if (fanLevel == done) {
                            val msg = when {
                                done == 0 -> "空调已关闭"
                                fromOff -> "已开启送风，风速${done}档"
                                else -> "风速设置到${done}档"
                            }
                            NuiTts(applicationContext).speak(msg)
                        }
                    }
                    return@thread
                }
                // 写 area 0：0=彻底关闭空调；1~8 档写面板原始值 2~9
                var ok = true
                var err: String? = null
                val raw = if (writeValue == 0) 0 else (writeValue + 1).coerceIn(2, 9)
                ok = CarProps.setInt(app, RECIRC_SERVICE, PROP_FAN_SPEED_SET, 0, raw)
                if (!ok) err = "风速设置失败：" + (CarProps.lastError ?: "未知原因")
                // 写鼓风机生效后车机会自动打开 A/C；若原本 A/C 没开，延时 3 秒再写 0 关掉，只保留送风
                if (ok) {
                    if (writeValue == 0) {
                        cancelPendingAcOff()
                    } else if (forceAcOff) {
                        scheduleAcOff(app)
                    }
                }
                if (!ok) {
                    lastSuccess = null
                    val msg = err ?: "风速设置失败：未知原因"
                    runOnUiThread {
                        lastFanWriteAt = 0L
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        refreshRecircAsync()
                    }
                } else {
                    lastSuccess = writeValue
                }
            }
        }
    }

    /** 原车写风速会自动打开 A/C：原本没开 A/C 时，延时 3 秒后再写 0 关闭 A/C。 */
    private fun scheduleAcOff(app: Context) {
        val r = object : Runnable {
            override fun run() {
                synchronized(climateWriteLock) {
                    if (pendingAcOffRunnable !== this) return
                    pendingAcOffRunnable = null
                    acOffPending = false
                }
                thread {
                    val ok = CarProps.setInt(app, RECIRC_SERVICE, PROP_AC_SET, 0, 0)
                    if (ok) {
                        runOnUiThread { refreshAcAsync() }
                    } else {
                        val msg = "风速已调整，但关闭 A/C 失败：" + (CarProps.lastError ?: "未知原因")
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                            refreshRecircAsync()
                        }
                    }
                }
            }
        }
        synchronized(climateWriteLock) {
            pendingAcOffRunnable?.let { acOffHandler.removeCallbacks(it) }
            pendingAcOffRunnable = r
            acOffPending = true
            acOffHandler.postDelayed(r, AC_OFF_DELAY_MS)
        }
    }

    private fun cancelPendingAcOff() {
        synchronized(climateWriteLock) {
            pendingAcOffRunnable?.let { acOffHandler.removeCallbacks(it) }
            pendingAcOffRunnable = null
            acOffPending = false
        }
    }

    /** 温度乐观更新 + 后台写车机（0.5℃ 步进，写 area 1） */
    private fun setTempTarget(c: Float) {
        val target = c.coerceIn(17f, 27f)
        acTempExtreme = null
        acTempC = target
        applyAcUi()
        lastTempWriteAt = android.os.SystemClock.elapsedRealtime()
        synchronized(climateWriteLock) {
            pendingTempTarget = target
            if (tempWriteBusy) return
            tempWriteBusy = true
        }
        val app = applicationContext
        thread {
            var lastSuccess: Float? = null
            while (true) {
                var exit = false
                val writeTemp: Float
                synchronized(climateWriteLock) {
                    val t = pendingTempTarget
                    if (t == null) {
                        tempWriteBusy = false
                        exit = true
                        writeTemp = 0f
                    } else {
                        pendingTempTarget = null
                        writeTemp = t
                    }
                }
                if (exit) {
                    val done = lastSuccess ?: return@thread
                    runOnUiThread {
                        // 队列已清空且当前显示值仍是本次成功值：说明这是最终设置结果
                        val current = acTempC
                        if (current != null && abs(current - done) < 0.01f) {
                            val spoken = if (abs(done - done.roundToInt()) < 0.01f) {
                                done.roundToInt().toString()
                            } else {
                                String.format(java.util.Locale.US, "%.1f", done)
                            }
                            NuiTts(applicationContext).speak("温度设置到${spoken}度")
                        }
                    }
                    return@thread
                }
                val raw = ((writeTemp - 14f) * 2f).roundToInt().coerceIn(6, 26)
                val ok = CarProps.setInt(app, RECIRC_SERVICE, PROP_AC_TEMP_SET, AC_TEMP_AREA, raw)
                if (!ok) {
                    lastSuccess = null
                    runOnUiThread {
                        lastTempWriteAt = 0L
                        Toast.makeText(this, "温度设置失败：" + (CarProps.lastError ?: "未知原因"), Toast.LENGTH_SHORT).show()
                        refreshAcAsync()
                    }
                } else {
                    lastSuccess = writeTemp
                }
            }
        }
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val action = ev.actionMasked
        val sw = resources.displayMetrics.widthPixels
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val rightEdgePx = (280 * resources.displayMetrics.density).toInt()
        when (action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                onUserActive()
                edgeDownX = ev.rawX; edgeDownY = ev.rawY
                edgeTriggered = false
                // 视频窗口内的手势（拖进度条/点按钮）不允许翻页
                videoTouchDown = inVideoOverlayTouch(ev.rawX, ev.rawY)
                if (videoTouchDown) binding.viewPager.isUserInputEnabled = false
                swapTwoFingerActive = false
                swapTwoFingerTriggered = false
                // 左右边缘中间区域候选（竖向滑动才触发调空调）
                climateActive = false
                climateSide = null
                binding.climateOverlay.hide()
                if (!videoTouchDown && binding.multiBar.visibility != View.VISIBLE &&
                    clockEditScrim?.visibility != View.VISIBLE &&
                    !inVideoOverlayTouch(ev.rawX, ev.rawY)
                ) {
                    startClimateCandidate(ev)
                } else {
                    climateCandidate = null
                }
            }
            android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                climateCandidate = null
                // 第二指按下：桌面页、非视频窗口、非边缘手势，且两指中心落在音乐面板（右栏）内
                // 才进入双指互换检测。地图区域的双指留给地图自身缩放，不在这里接管。
                if (ev.pointerCount >= 2 && binding.viewPager.currentItem == 1 &&
                    !videoTouchDown && !edgeTriggered && ::mapHost.isInitialized) {
                    val centerX = (ev.getX(0) + ev.getX(1)) / 2f
                    val centerY = (ev.getY(0) + ev.getY(1)) / 2f
                    if (inMusicPanelTouch(centerX, centerY)) {
                        swapTwoFingerActive = true
                        swapTwoFingerTriggered = false
                        swapTwoFingerStartX = centerX
                    }
                }
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                // 用户持续滑动（浏览应用列表/拖动等）也属活动，限流重置闲置计时
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastActiveResetMs > 2_000L) {
                    lastActiveResetMs = now
                    onUserActive()
                }
                // 左右边缘上下滑：已触发则更新数值；候选状态超过阈值后接管本手势
                if (climateActive) {
                    updateClimateGesture(ev)
                    return true
                }
                if (climateCandidate != null && ev.pointerCount == 1) {
                    val dx = ev.rawX - climateDownX
                    val dy = ev.rawY - climateDownY
                    if (abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.5f) {
                        val cancel = android.view.MotionEvent.obtain(ev)
                        cancel.action = android.view.MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        beginClimateGesture(ev)
                        updateClimateGesture(ev)
                        return true
                    } else if (abs(dx) > touchSlop) {
                        // 横向滑动交给翻页/原有边缘手势
                        climateCandidate = null
                    }
                }
                // 双指水平滑动：两指中心位移超过阈值 → 地图与音乐栏左右互换（与底部横条等效）
                if (swapTwoFingerActive && ev.pointerCount >= 2) {
                    if (!swapTwoFingerTriggered) {
                        val centerX = (ev.getX(0) + ev.getX(1)) / 2f
                        if (Math.abs(centerX - swapTwoFingerStartX) > dpSwap(SWAP_HANDLE_TRIGGER_DP)) {
                            swapTwoFingerTriggered = true
                            mapHost.swapped = !mapHost.swapped
                        }
                    }
                    // 双指手势由本层接管，不再下发给子 View / ViewPager
                    return true
                }
                if (!edgeTriggered && !videoTouchDown && binding.viewPager.currentItem == 1) {
                    val dx = ev.rawX - edgeDownX
                    val dy = ev.rawY - edgeDownY
                    // 负一屏在 page0（左边），右侧音乐区域向右滑 → 露出左边的负一屏
                    if (edgeDownX > sw - rightEdgePx && dx > touchSlop &&
                        Math.abs(dx) > Math.abs(dy) * 1.5f) {
                        edgeTriggered = true
                        // 触发即向 DOWN 时的触摸目标（音乐卡等）补发 CANCEL：后续 MOVE/UP
                        // 被本层吞掉，子 View 收不到 CANCEL 会保留 500ms 长按计时，
                        // 切到负一屏后误弹"选择音乐 App"对话框。
                        val cancel = android.view.MotionEvent.obtain(ev)
                        cancel.action = android.view.MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        binding.viewPager.setCurrentItem(0, true)
                    }
                }
                if (edgeTriggered) return true
            }
            android.view.MotionEvent.ACTION_POINTER_UP -> {
                climateCandidate = null
                // 一根手指抬起：结束双指互换手势
                if (swapTwoFingerActive) {
                    swapTwoFingerActive = false
                    swapTwoFingerTriggered = false
                }
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                if (climateActive) {
                    finishClimateGesture(action == android.view.MotionEvent.ACTION_UP)
                    return true
                }
                climateCandidate = null
                if (videoTouchDown) {
                    videoTouchDown = false
                    binding.viewPager.isUserInputEnabled = true
                }
                if (edgeTriggered) { edgeTriggered = false; return true }
                swapTwoFingerActive = false
                swapTwoFingerTriggered = false
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 启动当前绑定的地图应用（负一屏导航快捷入口） */
    private fun launchAmap() {
        val pkg = MapBinding.navigationPackage(this) ?: return
        runCatching {
            MapApps.resolveLaunchIntent(this, pkg)?.let { startActivity(it) }
        }
    }

    private fun bindDesktop(v: View) {
        desktopMapPanel = v.findViewById(R.id.mapPanel)
        desktopMapPanel?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            syncRightPanel()
            // 布局变化时若在桌面页，确保分割条可见并定位（防止时序问题导致卡在 -10000）
            if (binding.viewPager.currentItem == 1 && ::mapHost.isInitialized) {
                mapHost.setDividerVisible(true)
            }
            mapHostRefreshDivider()
        }
        desktopMapContainer = v.findViewById(R.id.mapContainer)
        desktopRightPanel = v.findViewById(R.id.rightPanel)
        desktopRightPanelContent = v.findViewById(R.id.rightPanelContent)
        desktopRightPanelCover = v.findViewById(R.id.rightPanelCover)
        desktopClockArea = v.findViewById(R.id.clockArea)
        desktopClockTime = v.findViewById(R.id.clockTime)
        desktopClockDate = v.findViewById(R.id.clockDate)
        desktopMusicPanel = v.findViewById(R.id.musicPanel)
        desktopVideoOverlay = v.findViewById(R.id.videoOverlay)
        bindRightPanelAdaptive(v)
        // page0 的 ViewHolder 可能被回收重建：视频播放中把播放器 UI 迁到新容器，保持悬浮播放。
        // 画中画模式下（视频在小窗）不迁回桌面，等真正回到桌面页由 exitVideoPip 处理。
        if (::videoHost.isInitialized && videoHost.isActive() && !videoPipActive) {
            val overlay = desktopVideoOverlay
            if (overlay != null) {
                videoHost.attach(overlay)
                overlay.visibility = View.VISIBLE
                desktopRightPanelContent?.visibility = View.GONE
                overlay.post { applyVideoWindowRadius() }
            }
        }
        desktopBtnSwitchMap = v.findViewById(R.id.btnSwitchMap)
        desktopCarPlayPlaceholder = v.findViewById(R.id.carPlayPlaceholder)
        desktopCarPlayPlaceholder?.setOnClickListener { launchCarPlayFromPlaceholder() }
        desktopCarPlayPlaceholder?.post {
            if (!isDestroyed && !isFinishing && carPlayStateInitialized) {
                applyCarPlayLinkedState(carPlayLinkedState)
            }
        }
        desktopMusicContainer = v.findViewById(R.id.musicContainer)
        desktopNavRow = v.findViewById(R.id.navRow)
        desktopBtnNavHome = v.findViewById(R.id.btnNavHome)
        desktopBtnNavCompany = v.findViewById(R.id.btnNavCompany)
        desktopBtnNavFavorite = v.findViewById(R.id.btnNavFavorite)
        desktopNavInfoOverlay = v.findViewById(R.id.navInfoOverlay)
        desktopLightBar = v.findViewById(R.id.lightBar)
        // page0 的 ViewHolder 可能被回收重建：每次 bindDesktop 都把导航卡/红绿灯条
        // 重新挂到当前 View 上，否则 NavInfoHost 继续往旧 View 渲染，页面上看不到灯条。
        if (navInfoHost != null) {
            navInfoHost?.rebind(desktopNavInfoOverlay!!, desktopLightBar)
        }
        weatherRow = v.findViewById(R.id.weatherRow)
        weatherIcon = v.findViewById(R.id.weatherIcon)
        weatherText = v.findViewById(R.id.weatherText)
        rightPanelWeatherBg = v.findViewById(R.id.rightPanelWeatherBg)
        weatherRow?.setOnClickListener { startActivity(Intent(this, WeatherActivity::class.java)) }
        // 页面晚于天气回调建立时（如重建）直接用缓存天气补一次
        if (::weatherFetcher.isInitialized) updateDesktopWeather(weatherFetcher.current)
        bindNavFavoriteClick()
        if (!page0Ready) {
            page0Ready = true
            v.post {
                setupMap(); setupNav(); setupMusic(); setupVideo(); setupWallpaper(); syncRightPanel()
                syncAutoLaunchPause()
                applyDockStyle()
                applyTheme()
                scheduleRightPanelLayout()
                // mapHost 就绪后按当前开关重算悬浮地图上下边界（onCreate/onResume 时
                // mapHost 尚未初始化，applySystemDock 会跳过 setVerticalInsets）
                applySystemDock()
                // 加载应用分页并挂到外层 PagerAdapter（页面 1..N 为应用各页）
                loadAppGrid()
                // 首次安装：界面初始化完成后再弹权限/地图/音乐引导，避免被地图浮窗或初始化打断
                binding.root.postDelayed({ maybeShowOnboarding() }, 350L)
            }
        }
    }

    /** 桌面页应用列表按钮（dock 底部）：切到应用第 1 页 */

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemDock()

        // 初始化本实例已应用的地图昼夜状态（FOLLOW_MAP 下即当前外观），作为广播去重基准
        appliedMapDark = UiTheme.isDark(this)
        // 监听高德昼夜模式广播
        registerReceiver(amapDayNightReceiver, android.content.IntentFilter("AUTONAVI_STANDARD_BROADCAST_SEND"))
        // 高德隧道播报（定向广播）；targetSdk 34 注册非系统广播必须显式声明导出标记
        val tunnelFilter = com.nui.launcher.nav.AmapTunnelSignal.filter()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(amapTunnelReceiver, tunnelFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(amapTunnelReceiver, tunnelFilter)
        }
        // 高德续航不足提示（定向广播）
        val rangeFilter = com.nui.launcher.nav.AmapRangeAlert.filter()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(amapRangeReceiver, rangeFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(amapRangeReceiver, rangeFilter)
        }
        // 监听应用安装/卸载：从系统设置卸载、商店装新 App 后，应用列表要跟着刷新
        val packageFilter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(packageChangeReceiver, packageFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(packageChangeReceiver, packageFilter)
        }
        // 手机插入检测：CarPlay 自动 USB 断电重连（每个 NUI 进程最多执行一次）
        com.nui.launcher.car.UsbPhoneAutoPower.start(applicationContext)

        // 油耗统计：每次启动/挂 P 档读取续航，自动检测加油并按续航差值估算里程
        com.nui.launcher.fuel.FuelTracker.onLauncherStart(applicationContext)

        // CarPlay 界面进出检测：每次进入 CarPlay 都停导航/暂停媒体/挂起巡航广播，退出只恢复广播
        CarPlaySession.addListener(carPlaySessionListener)
        if (CarPlaySession.isForeground) binding.root.post { onCarPlayForegroundChanged(true) }

        // 档位联动：复用挂档语音现有档位监听回调（不新增检测）；P 档回桌面暂停媒体，R 档暂停自动启动倒计时
        com.nui.launcher.car.CarStateVoice.setGearChangeListener(this) { gear ->
            when (gear) {
                "P" -> runOnUiThread { onGearParked(); syncAutoLaunchPause(); syncCriticalScenePause() }
                "R" -> runOnUiThread { syncAutoLaunchPause(); syncCriticalScenePause() }
                else -> runOnUiThread { syncAutoLaunchPause(); syncCriticalScenePause() }
            }
        }

        // 原厂摄像头事件：左右转向盲区时把高德悬浮地图临时挪到右侧 1/3
        com.nui.launcher.car.CarTurnCamera.setListener(this) { signal ->
            runOnUiThread { onCameraOverlaySignal(signal) }
        }
        // 预热 NUI 语音引擎，保证转向盲区等语音提示能及时出声
        NuiTts(applicationContext).warmUp()

        // 车机昼夜属性监听：跟随系统模式不依赖可能不更新的 Configuration.uiMode
        com.nui.launcher.car.CarNightMode.setListener(this) { _ ->
            if (UiTheme.mode(this) == UiTheme.Mode.SYSTEM) refreshForThemeChange()
        }

        // 车控后台：锁车自动关窗 + 档位/车门语音监听（车机服务未就绪时重试）
        Thread {
            var autoCloseOk = false
            var voiceOk = false
            var nightOk = false
            var turnCameraOk = false
            repeat(10) {
                if (!autoCloseOk) autoCloseOk = CarProps.startAutoCloseWatcher(applicationContext)
                if (!voiceOk) voiceOk = com.nui.launcher.car.CarStateVoice.start(applicationContext)
                if (!nightOk) nightOk = com.nui.launcher.car.CarNightMode.start(applicationContext)
                if (!turnCameraOk) turnCameraOk = com.nui.launcher.car.CarTurnCamera.start(applicationContext)
                if (autoCloseOk && voiceOk && nightOk && turnCameraOk) return@Thread
                try { Thread.sleep(3000) } catch (_: InterruptedException) { return@Thread }
            }
        }.start()

        // 红绿灯监控已并入 NavInfoHost（巡航 ICON=0 数据驱动，比 10019 STATE=24 更可靠），
        // 旧 TrafficLightMonitor 停用以避免重复语音提醒
        // trafficLightMonitor = com.nui.launcher.nav.TrafficLightMonitor(this)
        // trafficLightMonitor.start()

        binding.viewPager.adapter = PagerAdapter()
        binding.viewPager.isUserInputEnabled = true
        // 允许负一屏底部按钮放大时向上凸出页面（macOS Dock 式放大）：
        // ViewPager2 及其内部 RecyclerView 默认 clipChildren=true，会把凸出 dock 栏顶部的图标裁掉
        binding.viewPager.clipChildren = false
        binding.viewPager.clipToPadding = false
        (binding.viewPager.getChildAt(0) as? ViewGroup)?.let {
            it.clipChildren = false
            it.clipToPadding = false
        }
        // 等首帧 layout 后再跳到桌面(position 1)：初始同步 setCurrentItem 会让负一屏(0)
        // 的不透明近黑背景错位盖住全屏、dock 被误判为负一屏而隐藏
        binding.viewPager.postDelayed({
            binding.viewPager.setCurrentItem(1, false)
            // setCurrentItem(false) 不触发 onPageSelected，兜底确保桌面页分割条显示
            if (::mapHost.isInitialized && !isCameraOverlayActive()) mapHost.setDividerVisible(true)
        }, 300)
        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
                // 【性能】动画期间不刷竖条：refreshDivider/updateViewLayout 是跨进程 IPC，
                // 动画中每帧调用会阻塞主线程导致掉帧尖峰；动画结束由 SCROLL_STATE_IDLE
                // 的 refreshDivider 一次性落位（用户感知不到延迟）。
                // 【翻页耗时测量】从应用列表切回桌面时，桌面页 position=1 且 offset=0 的瞬间，
                // 右侧音乐面板右边缘刚好到达屏幕右边缘，以此作为动画终点。
                if (pageLatencyMeasuring && position == 1 && positionOffset == 0f) {
                    val cost = android.os.SystemClock.elapsedRealtime() - pageLatencyStartMs
                    pageLatencyMeasuring = false
                    Log.i("NUI.PageLatency", "page1->page0 cost=${cost}ms (offset=0 settled)")
                }
            }
            override fun onPageSelected(position: Int) {
                // 指示器：点索引 = 外层页索引（0=负一屏，1=桌面，2..N=应用各页）
                updatePageIndicator(position)
                // 翻页属于用户活动，重置闲置自动进入计时
                onUserActive()
                // 负一屏无 dock 栏；其它页（桌面/应用列表）恢复 dock
                binding.dockBar.visibility = if (position == 0) View.GONE else View.VISIBLE
                // 进入负一屏时关闭桌面设置弹窗，避免弹窗悬浮在负一屏之上。
                // 使用无动画关闭，防止浅色背景淡出动画透过负一屏透明根布局形成白雾。
                if (position == 0) settingsDialog?.dismissImmediate()
                // 负一屏强制隐藏系统 Dock（不管用户设置）；切回其它页按用户设置恢复
                applySystemDock()
                // 负一屏底栏红绿灯：进入本页时确保灯条挂到当前页面（首次绑定早于 setupNav 的兜底）
                if (position == 0 && navInfoHost != null) {
                    navInfoHost?.attachMinusLightBar(minusLightBar)
                }
                // 切到应用列表页（position>=2）时强制重算网格：
                // 从 page0 滑过来时 padding 没变（都是显示 Dock），不会触发 applySystemDock 里的重算，
                // 但应用列表 RecyclerView 可能刚创建、高度需按当前 ViewPager2 尺寸重新计算
                if (position >= 2) {
                    binding.viewPager.post {
                        if (!isDestroyed && !isFinishing) {
                            appGridLoaded = false
                            loadAppGrid()
                        }
                    }
                }
                // 离开桌面时关闭高德浮窗（发 closemap，高德必定响应）；
                // 回到桌面时浮窗几何由 SCROLL_STATE_IDLE 的 resumeFloat 刷新。
                if (::mapHost.isInitialized && position != 1) mapHost.closeFloat()
                // CarPlay 占位只在桌面页显示；切页时同步显隐
                if (carPlayStateInitialized) applyCarPlayLinkedState(carPlayLinkedState)
                // 悬浮分割条：仅桌面页(1)显示。
                // 【性能】显示(setDividerVisible true)延迟到 IDLE：setCornerMaskVisible 刷新角窗
                // 位图 + updateDividerPosition 的 updateViewLayout 是 IPC，动画期执行会掉帧；
                // 隐藏走 alpha 切换（无 IPC），离开桌面时立即执行不影响动画。
                if (position != 1 && ::mapHost.isInitialized) {
                    mapHost.setDividerVisible(false)
                }
                // 离开桌面页时隐藏导航/巡航信息卡（负一屏/应用列表不显示悬浮信息）
                navInfoHost?.onPageChanged(position)
                // 圆角遮罩：离开桌面立即隐藏；回桌面先按当前几何显示，浮窗恢复后 onFloatShown 再校准。
                // 地图浮窗恢复是异步的（且几何未变时 showmap 会被幂等去重、不再回调 onFloatShown），
                // 所以回桌面后再补两次延迟同步，保证遮罩不会因为时序错过浮窗而整页缺失。
                syncCornerMask()
                if (position == 1) {
                    binding.root.postDelayed({ if (!isDestroyed && !isFinishing) syncCornerMask() }, 700)
                    binding.root.postDelayed({ if (!isDestroyed && !isFinishing) syncCornerMask() }, 1800)
                }
                syncWeatherLayer(position)
                // 悬浮歌词（全局窗）：负一屏(0)与桌面(1)显示，应用列表(2+)隐藏。
                // 【性能】显示延迟到 IDLE（updateLyricFloat 可能 addView IPC）；隐藏立即执行。
                if (::musicHost.isInitialized && position >= 2) {
                    musicHost.setFloatAreaVisible(false)
                }
                // 音乐浮窗：仅桌面页(1)请求绑定的音乐 App 在该窗口悬浮显示，其它页关闭
                if (position == 1) {
                    binding.viewPager.postDelayed({
                        if (!isDestroyed && !isFinishing && binding.viewPager.currentItem == 1) {
                            syncMusicFloat()
                        }
                    }, 300)
                } else {
                    syncMusicFloat()
                }
                // 负一屏动态壁纸：滑到本页才确保起播（离屏预加载时 TextureView 可能拿不到 surface），
                // 离开本页暂停解码省电。post 一帧等页面 layout 到位、view 有尺寸。
                if (position == 0) {
                    binding.viewPager.post {
                        if (!isDestroyed && !isFinishing && binding.viewPager.currentItem == 0) {
                            // 转向盲区画面期间保持暂停，避免恢复动态壁纸抢占解码/影响摄像头画面
                            if (com.nui.launcher.car.CarTurnCamera.currentSignal() != com.nui.launcher.car.CarTurnCamera.NONE) {
                                minusVideo?.pause()
                            } else {
                                // VIDEO 分支 setVideo→ensurePlaying 已确定性起播，无需再 resume（避免重复建播放器）
                                if (::wallpaper.isInitialized) applyMinusWallpaper()
                            }
                        }
                    }
                } else {
                    minusVideo?.pause()
                }
                // 视频播放器：离开桌面页(1)以小窗继续播放（画中画），回桌面恢复大窗
                if (::videoHost.isInitialized && videoHost.isActive()) {
                    if (position == 1) exitVideoPip() else enterVideoPip()
                }
            }

            override fun onPageScrollStateChanged(state: Int) {
                // 页面是否静止：翻页动画期间页面整体平移，浮窗几何取到的是过渡值，
                // 必须等 IDLE 后才能采样（否则 Home 键切页会把浮窗发到屏幕中部）
                pagerIdle = state == ViewPager2.SCROLL_STATE_IDLE
                // 【翻页耗时测量】兜底：若 onPageScrolled 未捕获到 offset=0（极端帧丢失），
                // 在 IDLE+currentItem=1 时结算，保证每次测量都有结果。
                if (pageLatencyMeasuring && state == ViewPager2.SCROLL_STATE_IDLE &&
                    binding.viewPager.currentItem == 1
                ) {
                    val cost = android.os.SystemClock.elapsedRealtime() - pageLatencyStartMs
                    pageLatencyMeasuring = false
                    Log.i("NUI.PageLatency", "page1->page0 cost=${cost}ms (IDLE fallback)")
                }
                // 页面完全静止后再刷新浮窗几何：HOME/应用列表按钮/滑动回桌面统一走这里。
                // 【性能】动画结束瞬间若立即执行窗口落位（浮窗/分割条/手柄），这些跨进程 IPC
                // （relayoutWindow/pauseSurface/bringDivider/hideSwap）在车机上会集中阻塞主线程，
                // 造成动画末尾掉帧尖峰。延迟 ~100ms 到动画后的空闲帧执行，动画末尾不再被阻塞，
                // 窗口在动画结束后 100ms 内自然落位（用户感知不到）。
                if (state == ViewPager2.SCROLL_STATE_IDLE &&
                    binding.viewPager.currentItem == 1 && ::mapHost.isInitialized
                ) {
                    binding.viewPager.postDelayed({
                        if (!isDestroyed && !isFinishing && binding.viewPager.currentItem == 1) {
                            restoreDesktopFloatAndDivider()
                        }
                    }, 100)
                }
                // 悬浮歌词：负一屏(0)与桌面(1)显示，延迟到动画结束避免 addView IPC 掉帧
                if (state == ViewPager2.SCROLL_STATE_IDLE &&
                    (binding.viewPager.currentItem == 0 || binding.viewPager.currentItem == 1) &&
                    ::musicHost.isInitialized
                ) {
                    val targetPage = binding.viewPager.currentItem
                    binding.viewPager.postDelayed({
                        if (!isDestroyed && !isFinishing &&
                            (binding.viewPager.currentItem == 0 || binding.viewPager.currentItem == 1) &&
                            binding.viewPager.currentItem == targetPage
                        ) {
                            musicHost.setFloatAreaVisible(true)
                            musicHost.refreshLyricFloatPosition()
                        }
                    }, 100)
                }
                if (state == ViewPager2.SCROLL_STATE_IDLE && binding.viewPager.currentItem == 1) {
                    // 页面静止后再请求音乐浮窗：布局已稳定，几何取数才准确；同样延迟到动画后执行
                    binding.viewPager.postDelayed({
                        if (!isDestroyed && !isFinishing && binding.viewPager.currentItem == 1) syncMusicFloat()
                    }, 100)
                }
            }
        })

        setupDock()
        applyDockStyle()
        setupPageIndicator(2)
        updatePageIndicator(1)
        setupMultiSelectBar()

        // 桌面全屏透明天气动画层 + 语音播报
        setupWeatherLayer()
        weatherVoice = WeatherVoice(this)

        // 天气：初始化并设置回调，获取到天气后更新桌面天气文字/动画层/语音播报
        weatherFetcher = WeatherFetcher(this)
        weatherFetcher.onWeatherReady = { info ->
            // 右侧面板时间下方的天气行（透明底矢量图标 + 文本，不再用 emoji）
            updateDesktopWeather(info)
            // 负一屏大时钟里的天气行（城市/温度/描述/今日温度区间）
            updateMinusWeather(info)
            if (::weatherLayer.isInitialized) {
                weatherLayer.effect = WeatherSurfaceView.effectFor(info.weatherCode)
                weatherLayer.isDay = info.isDay == 1
                // 显示全屏动画的条件：首次获取天气 或 有新出现的重大天气预警
                val currentAlertKeys = info.alerts.map { it.key }.toSet()
                val hasNewAlert = currentAlertKeys.any { it !in lastAlertKeys }
                if (!weatherLayerShown || hasNewAlert) {
                    weatherLayerShown = true
                    lastAlertKeys = currentAlertKeys
                    if (hasNewAlert) {
                        android.util.Log.d("NUI.Weather", "新重大天气预警 ${currentAlertKeys}，显示全屏动画")
                    } else {
                        android.util.Log.d("NUI.Weather", "首次获取天气，显示全屏动画")
                    }
                    showWeatherLayerBriefly()
                } else {
                    android.util.Log.d("NUI.Weather", "无新预警，跳过全屏动画")
                }
            }
            // 首播统一由 scheduleFirstWeatherVoice 的 30s 检查处理（有天气播完整版/无天气播问候版）；
            // 30s 检查执行后的每次刷新，交给 WeatherVoice 内部去重（仅新预警播报，不重复首播）
            if (::weatherVoice.isInitialized && firstWeatherCheckDone) {
                weatherVoice.onWeather(info)
            }
        }
        // 尝试获取当前位置，获取到后更新天气查询位置
        tryLoadLocation()
        // 首次启动天气播报统一调度：30 秒后检查是否有天气，有则播完整版（含天气），无则播问候版
        scheduleFirstWeatherVoice()
        if (intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true) {
            intent.removeExtra(EXTRA_OPEN_SETTINGS)
            if (binding.viewPager.currentItem != 1) binding.viewPager.setCurrentItem(1, false)
            pendingOpenSettings = true
        }
    }

    /** 挂 P 档一次性动作：仅在负一屏时切回桌面首页，并暂停当前音乐/视频；不设置持续拦截 */
    private fun onGearParked() {
        if (isFinishing || isDestroyed) return
        Log.i("NUI.Main", "挂 P 档：退出负一屏并暂停媒体")
        if (binding.viewPager.currentItem == 0) {
            binding.viewPager.setCurrentItem(1, true)
        }
        if (::musicHost.isInitialized) musicHost.pauseForGearP()
        if (::videoHost.isInitialized) videoHost.pauseForGearP()
        // 驻车时采样油耗：在可能加油前记录本段行程的续航终点，避免区间里程丢失
        com.nui.launcher.fuel.FuelTracker.onGearParked(applicationContext)
    }

    /** 关键驾驶场景：倒档 R 或转向辅助摄像头显示期间，NUI 不做自动启动/自动返回/自动翻页等打扰 */
    private fun isCriticalSceneActive(): Boolean =
        com.nui.launcher.car.CarStateVoice.isReverseGear() || isCameraOverlayActive()

    /** 自动启动倒计时是否需要暂停：倒档 R、转向盲区摄像头、语音助手唤醒、语音导航候选列表显示期间 */
    private fun shouldPauseAutoLaunch(): Boolean {
        if (isCriticalSceneActive()) return true
        if (VoiceAssistBus.active) return true
        return ::navHost.isInitialized && navHost.isDestinationPickerActive()
    }

    /** R 档 / 转向摄像头进出时同步所有关键场景保护（自动返回桌面、闲置自动翻页、悬浮层） */
    private fun syncCriticalScenePause() {
        if (isFinishing || isDestroyed) return
        val critical = isCriticalSceneActive()
        if (critical == criticalSceneActive) return
        criticalSceneActive = critical
        AutoReturn.syncSensitiveState()
        if (::musicHost.isInitialized) musicHost.setCameraLyricHidden(critical)
        if (critical) {
            autoMinusHandler.removeCallbacksAndMessages(null)
            autoMinusRunnable = null
            // 关键场景出现时收起可能盖住画面的 NUI 自动浮层
            com.nui.launcher.nav.AmapRangeAlert.dismiss()
            if (::weatherLayer.isInitialized) {
                weatherLayer.removeCallbacks(weatherLayerFadeRunnable)
                weatherLayer.animate().cancel()
                weatherLayer.visibility = View.GONE
                weatherLayer.pauseAnimation()
            }
            // 倒车 R 档（未处于转向摄像头右侧 1/3 布局时）：关闭所有 NUI 悬浮窗和分割条，避免盖住倒车画面
            if (!isCameraOverlayActive()) {
                if (::mapHost.isInitialized) {
                    mapHost.closeFloat()
                    mapHost.setDividerVisible(false)
                }
                if (::musicHost.isInitialized) musicHost.setMusicFloatVisible(false)
            }
            android.util.Log.i("NUI.Main", "关键场景生效（R档/转向摄像头）：暂停自动返回桌面和闲置自动翻页")
        } else {
            setupAutoMinusTimer()
            // 转向摄像头/倒车场景结束：恢复桌面悬浮地图、分割条与音乐悬浮窗
            if (activityResumed && binding.viewPager.currentItem == 1 &&
                ::mapHost.isInitialized && !mapHost.isSuppressed()
            ) {
                val pickerShowing = ::navHost.isInitialized && navHost.isDestinationPickerActive()
                if (!pickerShowing && !mapHost.isSuspendedForVoice()) {
                    mapHost.resumeFloat()
                    mapHost.refreshFloat()
                    mapHost.setDividerVisible(true)
                    syncMusicFloat()
                }
            }
            android.util.Log.i("NUI.Main", "关键场景结束（R档/转向摄像头）：恢复自动返回桌面和闲置翻页调度")
            binding.root.post { maybeShowOnboarding() }
        }
    }

    /** 暂停条件变化时，同步地图/音乐自动启动倒计时（暂停保留剩余时间，条件解除后继续） */
    private fun syncAutoLaunchPause() {
        if (isFinishing || isDestroyed) return
        val paused = shouldPauseAutoLaunch()
        if (::mapHost.isInitialized) mapHost.syncAutoLaunchPause(paused)
        if (::musicHost.isInitialized) musicHost.syncAutoLaunchPause(paused)
    }

    /** 首次启动天气播报延迟（ms）：等高德自动启动返回桌面（约10s）并留出操作时间，30 秒后再播 */
    private val FIRST_WEATHER_VOICE_DELAY_MS = 30_000L

    /** 首次启动的高德自动启动返回完成前，先暂存天气播报，返回桌面后再播（避免与高德前台重叠） */
    private var pendingFirstWeather: WeatherFetcher.WeatherInfo? = null

    /** 30 秒首播检查是否已执行（true 后每次天气刷新交给 WeatherVoice 播新预警） */
    private var firstWeatherScheduled = false

    /** 30 秒首播检查已执行标记（区别于 firstWeatherScheduled 的"已调度"） */
    private var firstWeatherCheckDone = false

    /** 天气查询不到时，30s 检查若遇高德返回中，暂存"播问候版"标记，返回后 flush */
    private var pendingGreetingOnly = false

    /** 首次启动天气播报统一入口：30 秒后检查是否有天气数据。
     *  - 有天气：播完整版（问候+日期+天气，走 WeatherVoice.onWeather 首播逻辑）
     *  - 无天气（查询失败/未返回）：播问候+日期（speakGreetingOnly），天气部分跳过
     *  期间高德返回中则暂存，返回完成后 flush 播放（正常 10s 内返回，30s 后基本直接播）。 */
    private fun scheduleFirstWeatherVoice() {
        if (firstWeatherScheduled) return
        if (firstWeatherVoiceScheduled) return
        firstWeatherScheduled = true
        firstWeatherVoiceScheduled = true
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            firstWeatherCheckDone = true
            val info = weatherFetcher.current
            if (info != null) {
                if (::mapHost.isInitialized && mapHost.isAutoReturnPending) {
                    android.util.Log.d("WeatherVoice", "高德返回中，暂存天气播报 ${info.city}")
                    pendingFirstWeather = info
                } else {
                    android.util.Log.d("WeatherVoice", "延迟${FIRST_WEATHER_VOICE_DELAY_MS / 1000}s播报天气 ${info.city}")
                    weatherVoice.onWeather(info)
                }
            } else {
                if (::mapHost.isInitialized && mapHost.isAutoReturnPending) {
                    android.util.Log.d("WeatherVoice", "高德返回中，暂存问候播报")
                    pendingGreetingOnly = true
                } else {
                    android.util.Log.d("WeatherVoice", "延迟${FIRST_WEATHER_VOICE_DELAY_MS / 1000}s播报（无天气数据，仅问候）")
                    weatherVoice.speakGreetingOnly()
                }
            }
        }, FIRST_WEATHER_VOICE_DELAY_MS)
    }

    /** 高德自动返回桌面完成：播报暂存的天气 / 问候 */
    private fun flushPendingWeatherVoice() {
        // 高德已启动并返回：此时主动查询昼夜/导航状态必然有响应。
        // 修复 FOLLOW_MAP 无法跟随外观：启动时（第2s）的查询早于高德启动（第5s）失败后
        // 没有重试，被动广播又只在高德昼夜切换时才发 → 卡在初始外观；直到下次 onResume（如打开设置）才恢复。
        navInfoHost?.queryDayNight()
        navInfoHost?.queryNavState()
        syncAmapDayNightForSystem(force = true)
        android.util.Log.d("WeatherVoice", "高德已返回桌面，flush 暂存播报")
        pendingFirstWeather?.let {
            pendingFirstWeather = null
            if (::weatherVoice.isInitialized) {
                android.util.Log.d("WeatherVoice", "开始播报暂存天气 ${it.city}")
                weatherVoice.onWeather(it)
            }
        }
        if (pendingGreetingOnly) {
            pendingGreetingOnly = false
            if (::weatherVoice.isInitialized) {
                android.util.Log.d("WeatherVoice", "开始播报暂存问候")
                weatherVoice.speakGreetingOnly()
            }
        }
    }

    /** 桌面天气动画层：透明叠加在最上层，触摸穿透不挡操作；默认隐藏，仅在天气刷新时短暂展示后淡出 */
    private fun setupWeatherLayer() {
        weatherLayer = WeatherSurfaceView(this).apply {
            transparent = true
            effect = "clear"
            val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            isDay = h in 6..18
            visibility = View.GONE
        }
        binding.root.addView(weatherLayer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun syncWeatherLayer(position: Int) {
        if (!::weatherLayer.isInitialized) return
        if (position != 1) {
            // 切到应用列表页：取消展示任务并隐藏动画
            weatherLayer.removeCallbacks(weatherLayerFadeRunnable)
            weatherLayer.animate().cancel()
            weatherLayer.visibility = View.GONE
            weatherLayer.pauseAnimation()
        }
        // 切回桌面页保持当前状态（由 showWeatherLayerBriefly 统一管理）
    }

    /** 天气动画短暂展示：显示一段时间后淡出隐藏，不常驻 */
    private fun showWeatherLayerBriefly() {
        if (!::weatherLayer.isInitialized) return
        if (isCriticalSceneActive()) {
            android.util.Log.i("NUI.Weather", "关键场景（R档/转向摄像头）期间跳过天气全屏动画")
            return
        }
        if (binding.viewPager.currentItem != 1) return
        weatherLayer.removeCallbacks(weatherLayerFadeRunnable)
        weatherLayer.animate().cancel()
        weatherLayer.alpha = 1f
        weatherLayer.visibility = View.VISIBLE
        weatherLayer.postDelayed(weatherLayerFadeRunnable, weatherLayerShowMs)
    }

    private val weatherLayerFadeRunnable = Runnable {
        if (!::weatherLayer.isInitialized) return@Runnable
        weatherLayer.animate().alpha(0f).setDuration(1500).withEndAction {
            if (::weatherLayer.isInitialized) {
                weatherLayer.visibility = View.GONE
                weatherLayer.pauseAnimation()
            }
        }.start()
    }

    /** 检查定位权限；已授权则立即按当前位置刷新一次天气，后续由 30 分钟定时刷新顺带取定位 */
    private fun tryLoadLocation() {
        if (!WeatherFetcher.hasLocationPermission(this)) {
            WeatherFetcher.markLocationPermissionRequested(this)
            requestPermissions(WeatherFetcher.LOCATION_PERMISSIONS, 1001)
            return
        }
        if (WeatherFetcher.shouldRequestPreciseLocation(this)) {
            WeatherFetcher.markLocationPermissionRequested(this)
            requestPermissions(WeatherFetcher.LOCATION_PERMISSIONS, 1001)
            return
        }
        weatherFetcher.fetch(force = true)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && WeatherFetcher.hasLocationPermission(this)) {
            tryLoadLocation()
        }
        if (requestCode == OnboardingDialog.REQ_VIDEO_PERMISSION) {
            onboardingDialog?.refresh()
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            android.util.Log.d("NUI.Key", "桌面收到按键 keyCode=${event.keyCode} repeat=${event.repeatCount}")
        }
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (com.nui.launcher.settings.KeyMapExecutor.handle(
                    this, event.keyCode,
                    if (::musicHost.isInitialized) musicHost else null,
                    if (::navHost.isInitialized) navHost else null,
                    if (::videoHost.isInitialized) videoHost else null,
                    onSystemDockToggle = { refreshForThemeChange() },
                    onClimateToggle = {
                        com.nui.launcher.climate.ClimateHost.toggleWithFeedback(this)
                    },
                )) return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** 打开系统文件浏览器选择音频文件（供桌面设置车控播报使用） */
    fun pickVoiceAudioFile(onResult: (android.net.Uri?, String) -> Unit) {
        pendingVoiceAudioPick = onResult
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQ_VOICE_AUDIO_PICK)
        } catch (e: Exception) {
            Log.w("NUI.Main", "无法打开音频文件选择器: ${e.message}")
            pendingVoiceAudioPick = null
            Toast.makeText(this, "未找到可用的文件浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun queryAudioDisplayName(uri: android.net.Uri): String {
        var name: String? = null
        runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) name = c.getString(idx)
                    }
                }
        }
        return name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "自定义音频"
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VOICE_AUDIO_PICK) {
            val cb = pendingVoiceAudioPick
            pendingVoiceAudioPick = null
            val uri = if (resultCode == RESULT_OK) data?.data else null
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }.onFailure { Log.w("NUI.Main", "takePersistableUriPermission failed: ${it.message}") }
                cb?.invoke(uri, queryAudioDisplayName(uri))
            } else {
                cb?.invoke(null, "")
            }
            return
        }
        wallpaper.onActivityResult(requestCode, resultCode, data)
        wallpaper.onMinusActivityResult(requestCode, resultCode, data)
        wallpaper.onMinusDirActivityResult(requestCode, resultCode, data)
        // 从图库/文件夹选择器返回后，刷新设置面板中壁纸的状态文字
        val wc = com.nui.launcher.WallpaperController
        if (requestCode == wc.REQ_PICK ||
            requestCode == wc.REQ_PICK_MINUS_DAY ||
            requestCode == wc.REQ_PICK_MINUS_NIGHT ||
            requestCode == wc.REQ_PICK_MINUS_DIR) {
            settingsDialog?.refreshWallpaper()
        }
        // 全屏视频返回：带回播放位置与状态，在音乐窗口续播
        if (requestCode == com.nui.launcher.video.VideoHost.REQ_FULLSCREEN &&
            resultCode == RESULT_OK && data != null && ::videoHost.isInitialized
        ) {
            val path = data.getStringExtra(com.nui.launcher.video.VideoFullscreenActivity.EXTRA_PATH)
            val pos = data.getIntExtra(com.nui.launcher.video.VideoFullscreenActivity.EXTRA_POSITION, 0)
            val playing = data.getBooleanExtra(com.nui.launcher.video.VideoFullscreenActivity.EXTRA_PLAYING, true)
            videoHost.onFullscreenResult(path, pos.toLong(), playing)
        }
    }

    /** 是否是启动到别的 App（显式组件或 setPackage 指向别的包；隐式 intent 视为外部） */
    private fun isExternalLaunchIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        return intent.component?.packageName != packageName && intent.`package` != packageName
    }

    private fun externalTargetPackage(intent: Intent?): String? =
        intent?.component?.packageName ?: intent?.`package`

    override fun startActivity(intent: Intent?, options: android.os.Bundle?) {
        val launchingExternal = isExternalLaunchIntent(intent)
        if (launchingExternal) AutoReturn.onUserLaunchedExternal()
        lastExternalLaunchAt = android.os.SystemClock.elapsedRealtime()
        if (launchingExternal && ::cornerMaskLayer.isInitialized) cornerMaskLayer.detach()
        super.startActivity(intent, options)
    }

    override fun startActivity(intent: Intent?) {
        // 启动别的 App 时，在真正 startActivity 之前就摘掉圆角遮罩：
        // onPause 要等系统调度，启动动画的头几帧会把四角壁纸块带到对方界面上。
        val launchingExternal = isExternalLaunchIntent(intent)
        if (launchingExternal) AutoReturn.onUserLaunchedExternal()
        lastExternalLaunchAt = android.os.SystemClock.elapsedRealtime()
        if (launchingExternal && ::cornerMaskLayer.isInitialized) cornerMaskLayer.detach()
        super.startActivity(intent)
        // 启动的不是自己（外部 app），记录标志位和当前 page，按 home 回来时恢复
        if (launchingExternal) {
            launchedExternalApp = true
            pageBeforeLaunch = binding.viewPager.currentItem
            externalTargetPackage(intent)?.let { RecentApps.noteLaunch(this, it) }
            android.util.Log.d("NUI.Main", "startActivity external: ${externalTargetPackage(intent)} page=$pageBeforeLaunch")
        }
    }

    override fun onBackPressed() {
        // 多选模式下返回先退出多选，不离开当前页；否则走默认行为
        if (multiState.mode) exitMultiSelect() else super.onBackPressed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 按 Home 键回到桌面：先关闭桌面设置弹窗，再走常规返回逻辑。
        // 否则弹窗窗口会一直压在最上层（系统只管回到 Home Activity，不会关应用内 Dialog），
        // 悬浮地图重新拉起后用户既回不到桌面、音乐窗口也被弹窗遮住。
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)) {
            settingsDialog?.let {
                it.dismissImmediate()
                settingsDialog = null
                android.util.Log.d("NUI.Main", "onNewIntent: HOME -> dismiss settings")
            }
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) {
            intent.removeExtra(EXTRA_OPEN_SETTINGS)
            launchedExternalApp = false
            if (binding.viewPager.currentItem != 1) binding.viewPager.setCurrentItem(1, false)
            pendingOpenSettings = true
            return
        }
        // 地图（高德）自动返回：只保持当前 page，不切 page0/page1，也不做外部返回恢复
        if (intent.getBooleanExtra(com.nui.launcher.map.MapHost.EXTRA_AUTO_BACK, false)) {
            launchedExternalApp = false
            android.util.Log.d("NUI.Main", "onNewIntent: EXTRA_AUTO_BACK, keep page ${binding.viewPager.currentItem}")
            return
        }
        // 导航发起后返回：强制切到桌面页——导航卡/悬浮地图都在桌面页，
        // 从负一屏发起导航时不能恢复回负一屏（否则看不到导航状态）
        if (intent.getBooleanExtra(com.nui.launcher.nav.NavHost.EXTRA_BACK_DESKTOP, false)) {
            launchedExternalApp = false
            if (binding.viewPager.currentItem != 1) binding.viewPager.setCurrentItem(1, false)
            android.util.Log.d("NUI.Main", "onNewIntent: EXTRA_BACK_DESKTOP -> page 1")
            return
        }
        if (launchedExternalApp) {
            // 从外部 app 按 home 回来：恢复到启动前的 page
            binding.viewPager.currentItem = pageBeforeLaunch
            launchedExternalApp = false
            android.util.Log.d("NUI.Main", "onNewIntent: back from external -> page $pageBeforeLaunch")
        } else {
            // 在桌面内按 home：桌面(1) <-> 应用第一页(2)；负一屏(0)按 home 回桌面(1)
            if (binding.viewPager.currentItem == 1) {
                binding.viewPager.currentItem = 2
            } else {
                // 负一屏→桌面是平滑滚动，onResume 紧随其后：此时页面仍在左侧过渡位置，
                // 浮窗恢复交给 IDLE（否则会把浮窗定位到屏幕中部）
                if (binding.viewPager.currentItem == 0) pendingDesktopFloatRestore = true
                binding.viewPager.currentItem = 1
            }
            android.util.Log.d("NUI.Main", "onNewIntent: home-in-desktop -> page ${binding.viewPager.currentItem}")
        }
    }

    /** onResume 中的视图/系统栏刷新。
     *  从负一屏按 Home 回桌面时延后执行：这些调用含窗口 flags、图标重设、整树 requestLayout
     *  与跨进程广播查询，在翻页动画启动帧上集中执行会造成明显卡顿。 */
    private fun onResumeRefreshViews() {
        // 设置页可能改了显示状态栏/系统Dock开关，返回时重新应用系统栏 flags 与悬浮地图底部边界
        applySystemDock()
        if (::weatherFetcher.isInitialized) weatherFetcher.start()
        applyTheme()
        // 回到前台时主动向高德查询导航状态，校准导航卡显示（防止被动广播错过）
        navInfoHost?.queryNavState()
        navInfoHost?.queryDayNight()
        // SYSTEM 模式下重新校准高德外观（高德可能在 NUI 后台期间冷启动/重置外观）
        syncAmapDayNightForSystem(force = true)
        // 回前台重启闲置自动进入负一屏计时
        setupAutoMinusTimer()
        // 回前台刷新空调状态/风速，保证任意页边缘手势用的是当前值
        refreshRecircAsync()
        refreshAcAsync()
        // 设置页可能改了 Dock 形态/图标比例，返回时刷新
        applyDockStyle()
        renderDock()
        // 强制窗口重排+重绘（后台期间 View 属性可能变更，恢复前台时补一次）
        binding.root.requestLayout()
        binding.root.invalidate()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        primaryInstance = this
        AutoReturn.onHostResumed()
        syncAutoLaunchPause()
        syncCriticalScenePause()
        // 车机 ACC 熄火再上电不一定杀 NUI 进程：回桌面超过 5 分钟补采一次油量
        com.nui.launcher.fuel.FuelTracker.onLauncherResume(applicationContext)
        if (!com.nui.launcher.car.CarTurnCamera.isStarted()) {
            Thread { com.nui.launcher.car.CarTurnCamera.start(applicationContext) }.start()
        } else {
            com.nui.launcher.car.CarTurnCamera.syncWithSettings(applicationContext)
        }
        android.util.Log.d("NUI.Main", "onResume page=${binding.viewPager.currentItem} launchedExternal=$launchedExternalApp")
        startCarPlayPlaceholderWatch()
        maskHandler.removeCallbacks(cornerMaskWatchdog)
        maskHandler.postDelayed(cornerMaskWatchdog, 700L)
        // 负一屏按 Home 回桌面：onResume 紧随 onNewIntent 执行，此刻 ViewPager 刚开始平滑滚动。
        // 下面这些重活（改窗口 flags、重设图标、整棵树 requestLayout、跨进程查导航状态）
        // 全在主线程，会把翻页动画的启动帧卡住 1s 以上——手动滑动不经过 onResume 所以不卡。
        // 这类场景整体延后到动画结束：先让动画跑起来，再做刷新。
        if (pendingDesktopFloatRestore) {
            binding.root.postDelayed({ if (!isDestroyed && !isFinishing) onResumeRefreshViews() }, 450)
        } else {
            onResumeRefreshViews()
        }
        if (::mapHost.isInitialized) {
            mapHost.onResume()
            // 根据当前 page 决定悬浮地图显示状态（仅桌面显示浮窗）
            // 语音助手还开着（例如指令已经执行、NUI 被拉回前台）或语音导航候选界面
            // 正在显示时，不要把浮窗又放回来盖住界面。
            val pickerShowing = ::navHost.isInitialized && navHost.isDestinationPickerActive()
            if (isCameraOverlayActive()) {
                // 转向盲区仍在显示：保持右侧 1/3 地图，不按桌面布局恢复分割条/浮窗
            } else if (binding.viewPager.currentItem == 1 && !mapHost.isSuspendedForVoice() && !pickerShowing && onboardingDialog?.isShowing != true) {
                // 负一屏→桌面的平滑滚动刚开始（onResume 紧跟 onNewIntent）：不在此恢复浮窗，
                // 交给 IDLE 后的统一落位；否则会用过渡坐标 showmap（浮窗漂到屏幕中部 + 卡顿）
                if (!pendingDesktopFloatRestore) {
                    mapHost.resumeFloat()
                    // 兜底：启动/回前台时确保桌面页分割条已显示
                    mapHost.setDividerVisible(true)
                }
            } else {
                mapHost.closeFloat()
            }
            // 兜底：IDLE 回调若因时序没执行（页面已静止但没收到 IDLE），800ms 后补一次恢复
            binding.root.postDelayed({
                if (!isDestroyed && !isFinishing && ::mapHost.isInitialized &&
                    binding.viewPager.currentItem == 1 && pagerIdle && pendingDesktopFloatRestore &&
                    !isCameraOverlayActive() && onboardingDialog?.isShowing != true) {
                    pendingDesktopFloatRestore = false
                    mapHost.setDividerVisible(true)
                    mapHost.resumeFloat()
                    mapHost.refreshFloat()
                    mapHost.refreshDivider()
                }
            }, 800)
            // 延迟兜底：setCurrentItem(1,false) 和布局稳定后再确认一次分割条状态，
            // 防止 onPageSelected 时序问题导致分割条卡在 -10000（移出屏幕）
            binding.root.postDelayed({
                if (!isDestroyed && !isFinishing && ::mapHost.isInitialized &&
                    binding.viewPager.currentItem == 1 && !isCameraOverlayActive() &&
                    onboardingDialog?.isShowing != true) {
                    mapHost.setDividerVisible(true)
                }
            }, 1000)
        }
        if (::musicHost.isInitialized) {
            musicHost.refresh()
            // 悬浮歌词：负一屏(0)/桌面(1)显示，应用列表/语音导航候选界面期间隐藏
            val pickerActive = ::navHost.isInitialized && navHost.isDestinationPickerActive()
            musicHost.setFloatAreaVisible(
                !pickerActive && (binding.viewPager.currentItem == 0 || binding.viewPager.currentItem == 1)
            )
            // 音乐浮窗：回前台后按当前 page 恢复（设置里改了开关也能在此生效）
            binding.root.postDelayed({ syncMusicFloat() }, 300)
        }
        // 文件浏览器选完视频回到桌面：在音乐窗口启动播放（视频与音乐二选一）
        com.nui.launcher.video.VideoHost.consumePendingOpen()?.let { path ->
            if (::videoHost.isInitialized) openVideo(path)
        }
        // 设置页可能改了应用列表图标比例，返回时刷新：仅重绑应用页（桌面页 ViewHolder 复用）
        // 延后一帧执行：返回时 ViewPager2 正在 relayout，立即 notify 会在页面宽度未就绪时
        // 重建网格 → 应用图标瞬时靠右、左边留白（先等布局稳定再重绑）
        (binding.viewPager.adapter as? PagerAdapter)?.let { pa ->
            if (pa.appPages.isNotEmpty()) {
                binding.viewPager.post {
                    if (isDestroyed || isFinishing) return@post
                    (binding.viewPager.adapter as? PagerAdapter)?.let { p ->
                        if (p.appPages.isNotEmpty()) p.notifyItemRangeChanged(2, p.appPages.size)
                    }
                }
            }
        }
        // 从系统卸载页返回：重载应用网格（被卸载的应用消失）
        if (pendingReloadOnResume) {
            pendingReloadOnResume = false
            // 必须 force：loadAppGrid 有「高度未变直接跳过」的缓存，普通重载不会真正重扫
            loadAppGrid(force = true)
        }
        // 从系统文件选择器/其它 App 遮挡返回负一屏：遮挡期间 TextureView 的 surface 可能失效，
        // 播放器仍在解码但画面不合成（透出桌面壁纸，表现为"动态壁纸设置无效"）。强制重绑 surface 重启。
        if (::wallpaper.isInitialized &&
            binding.viewPager.currentItem == 0 &&
            wallpaper.hasMinusVideo() &&
            !isCameraOverlayActive()
        ) {
            binding.viewPager.post {
                if (!isDestroyed && !isFinishing && binding.viewPager.currentItem == 0 &&
                    !isCameraOverlayActive()) {
                    minusVideo?.forceRestart()
                }
            }
        }
        if (pendingOpenSettings) {
            pendingOpenSettings = false
            openDesktopSettings()
        }
        // 从系统授权页返回：刷新首次引导内的权限状态，并确保地图浮窗不盖住引导
        onboardingDialog?.let { dlg ->
            if (dlg.isShowing) {
                dlg.refresh()
                if (::mapHost.isInitialized) mapHost.setGuideMode(true)
            }
        }
    }

    /** 系统深浅模式切换（跟随系统模式）时同步重刷桌面配色 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val mode = UiTheme.mode(this)
        if (mode == UiTheme.Mode.SYSTEM) {
            // CarNightMode 可用时直接跟车机昼夜属性；否则回退 Configuration
            refreshForThemeChange(newConfig)
        }
        // FOLLOW_MAP 模式下不响应系统深浅变化，只响应高德昼夜模式广播
    }

    override fun onPause() {
        super.onPause()
        activityResumed = false
        android.util.Log.d("NUI.Main", "onPause")
        stopCarPlayPlaceholderWatch()
        if (::weatherFetcher.isInitialized) weatherFetcher.stop()
        // 注意：这里不能停语音。退后台常由"一键导航"等操作引起，此时导航播报正在说，
        // 停掉会掐断播报，进而让"播报期间暂停音乐"提前恢复（音乐刚暂停就跳回来）。
        // 天气播报由 WeatherActivity 自己在页面关闭时停止；进程结束时 onDestroy 兜底 shutdown。
        AutoReturn.onHostPaused(launchedExternalApp)
        if (::mapHost.isInitialized) {
            mapHost.onPause()
            mapHost.cancelPendingShow()
        }
        // 遮罩是 TYPE_APPLICATION_OVERLAY，会盖在其他 App 之上：退前台直接摘除窗口，
        // 否则全屏 App / 系统界面四角会残留壁纸块（GONE 在某些机型上仍留 surface，所以用 detach）。
        maskHandler.removeCallbacks(cornerMaskWatchdog)
        if (::cornerMaskLayer.isInitialized) cornerMaskLayer.detach()
        if (::musicHost.isInitialized) {
            musicHost.setFloatAreaVisible(false)
            // 退后台关闭音乐浮窗，避免悬浮在其他 App / 系统弹窗之上
            musicHost.setMusicFloatVisible(false)
        }
        // 退到后台暂停闲置计时（回前台 onResume 重启）
        autoMinusHandler.removeCallbacksAndMessages(null)
    }

    override fun onDestroy() {
        if (primaryInstance === this) primaryInstance = null
        stopCarPlayPlaceholderWatch()
        carPlayLinkExecutor.shutdownNow()
        cancelPendingAcOff()
        CarPlaySession.removeListener(carPlaySessionListener)
        com.nui.launcher.car.CarStateVoice.setGearChangeListener(this, null)
        com.nui.launcher.car.CarNightMode.setListener(this, null)
        com.nui.launcher.car.CarTurnCamera.setListener(this, null)
        VoiceAssistBus.removeListener(voiceAssistListener)
        VoiceAssistBus.removeCommandListener(voiceCommandListener)
        unregisterReceiver(amapDayNightReceiver)
        runCatching { unregisterReceiver(amapTunnelReceiver) }
        runCatching { unregisterReceiver(amapRangeReceiver) }
        com.nui.launcher.nav.AmapRangeAlert.dismiss()
        runCatching { unregisterReceiver(packageChangeReceiver) }
        // if (::trafficLightMonitor.isInitialized) trafficLightMonitor.stop()
        navInfoHost?.stop()
        if (::navHost.isInitialized) navHost.stop()
        if (::weatherVoice.isInitialized) weatherVoice.shutdown()
        if (::weatherLayer.isInitialized) weatherLayer.removeCallbacks(weatherLayerFadeRunnable)
        if (::mapHost.isInitialized) { mapHost.hideDivider(); mapHost.onDestroy() }
        maskHandler.removeCallbacks(cornerMaskWatchdog)
        runCatching { maskCheckExecutor.shutdownNow() }
        if (::cornerMaskLayer.isInitialized) cornerMaskLayer.release()
        if (::musicHost.isInitialized) musicHost.onDestroy()
        if (::videoHost.isInitialized) videoHost.release()
        minusProgressTick?.let { minusProgressHandler.removeCallbacks(it) }
        minusProgressTick = null
        super.onDestroy()
    }

    // ===== 翻页耗时测量（page1 应用列表 -> page0 桌面）=====
    // 触发：应用列表按钮（dockApps）从应用列表页切回桌面。
    // 终点：onPageScrolled 中桌面页 position=1 且 offset=0（此时右侧音乐面板右边缘到达屏幕右边缘）。
    // 仅在主线程读写，无需同步。
    private var pageLatencyStartMs = 0L
    private var pageLatencyMeasuring = false

    private fun setupDock() {
        binding.dockApps.setOnClickListener {
            // 桌面(1) -> 应用第一页(2)；其它页（含负一屏）-> 回桌面(1)
            val cur = binding.viewPager.currentItem
            if (cur == 1) {
                binding.viewPager.currentItem = 2
            } else {
                // 从应用列表/负一屏回桌面：开始计时，onPageScrolled(offset=0) 时结算
                pageLatencyStartMs = android.os.SystemClock.elapsedRealtime()
                pageLatencyMeasuring = true
                binding.viewPager.currentItem = 1
            }
        }
        binding.dockBar.isClickable = true
        renderDock()
        // Dock 可用高度变化（DPI 切换、分辨率/系统栏变化）时按新高度重新计算图标尺寸，
        // 保证任意 DPI 下 4 个图标都完整显示在 dock 栏内（不溢出、不被裁切）。
        binding.dockItems.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top > 0 && bottom - top != oldBottom - oldTop) {
                val cur = (binding.dockItems.getChildAt(0)?.layoutParams?.width) ?: 0
                if (cur != dockIconSizePx()) {
                    binding.dockItems.post { if (!isDestroyed && !isFinishing) renderDock() }
                }
            }
        }
    }

    /** 计算 Dock 图标实际边长（px）：以设置里的图标比例为上限，再按 dock 栏当前可用高度
     *  和可用宽度自适应收缩，保证所有图标 + 间距始终能完整放进 dock 栏。
     *  —— DPI 调大后每 dp 折算的像素变多、可用 dp 变少，若仍用固定 90dp*scale 就会溢出被裁。 */
    private fun dockIconSizePx(): Int {
        val dm = resources.displayMetrics
        val dp = dm.density
        val scale = UiTheme.dockIconScale(this)
        val preferred = (UiTheme.DEFAULT_DOCK_ICON_DP * dp * scale).toInt()
        // 高度预算：dockItems 由 weight=1 占满 dock 栏剩余高度（时钟、应用按钮之外的部分）
        val availH = binding.dockItems.height
        if (availH <= 0) return preferred
        val n = (DockSlots.FIXED_COUNT + DockConfig.SLOT_COUNT).coerceAtLeast(1)
        val gap = (2 * dp).toInt()
        val fitH = (availH - gap * (n - 1)) / n
        // 宽度预算：dock 栏宽度减去左右 padding（防止图标比例 140% 时横向超出）
        val availW = binding.dockBar.width - binding.dockBar.paddingStart - binding.dockBar.paddingEnd
        val fit = if (availW > 0) minOf(fitH, availW) else fitH
        return if (fit in 1 until preferred) fit else preferred
    }

    /** 按深浅模式应用桌面配色（Dock / 右侧面板 / 地图卡片） */
    private fun applyTheme() = applyTheme(UiTheme.isDark(this))

    /** 跟随系统模式：把系统当前深浅主动下发给高德（10048，1=白天 / 2=夜间）。
     *  其他外观模式（深色/浅色/跟随高德）不干预高德；同一状态去重，避免重复广播。
     *  [config] 用于 onConfigurationChanged 时按新配置判断（resources 可能尚未同步）。 */
    private fun syncAmapDayNightForSystem(force: Boolean = false, config: Configuration? = null) {
        if (UiTheme.mode(this) != UiTheme.Mode.SYSTEM) return
        val dark = if (config != null) UiTheme.isDark(this, config) else UiTheme.isDark(this)
        val target = if (dark) 2 else 1
        if (!force && appliedAmapDayNightMode == target) return
        val host = navInfoHost ?: return
        appliedAmapDayNightMode = target
        host.setAmapDayNightMode(target)
    }

    /** 设置面板切换外观时调用：立即刷新桌面主题/dock/音乐栏 */
    fun refreshForThemeChange(config: Configuration? = null) {
        applySystemDock()
        applyTheme()
        applyDockStyle()
        renderDock()
        if (::wallpaper.isInitialized) wallpaper.applyForAppearance(UiTheme.isDark(this))
        // 壁纸切换后圆角遮罩要重绘（四角楔形是用壁纸像素填充的）
        if (::mapHost.isInitialized) mapHost.refreshCornerMask()
        if (::musicHost.isInitialized) musicHost.refresh()
        // 天气背景底垫色跟随外观（原厂图自带透明，避免直接透出壁纸）
        rightPanelWeatherBg?.let { bg ->
            bg.alpha = 1f
            bg.setBackgroundColor(if (UiTheme.isDark(this)) 0xFF1A1F26.toInt() else 0xFFF2F3F5.toInt())
        }
        navInfoHost?.applyTheme()
        syncAmapDayNightForSystem(config = config)
        settingsDialog?.refreshThemeFromSystem()
        // 强制整个窗口重排+重绘：高德外观广播期间窗口未 relayout 时，
        // 仅改 View 属性（background/color）不会触发屏幕更新（此现象已复现）。
        binding.root.requestLayout()
        binding.root.invalidate()
    }

    private fun applyTheme(dark: Boolean) {
        val p = UiTheme.palette(dark)
        val density = resources.displayMetrics.density

        // Dock 栏：半透明背景 + 时钟/图标色（圆角随 Dock 形态：贴边矩形 / 悬浮圆角）
        applyDockVisual(dark)
        applyMinusTheme()
        // 外观切换时负一屏壁纸也按深浅重新解析（白天/晚上图自动切换）
        applyMinusWallpaper()
        binding.dockClock.setTextColor(p.textPrimary)
        // dockApps 用现代N标彩色图标，不做 tint 染色
        val itemBg = RippleDrawable(
            ColorStateList.valueOf(if (dark) 0x33FFFFFF.toInt() else 0x33000000.toInt()),
            null,
            GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = 16 * density },
        )
        for (i in 0 until binding.dockItems.childCount) {
            val c = binding.dockItems.getChildAt(i)
            c.background = itemBg
            // 空槽加号：跟随深浅模式换色
            if (c.tag == "add") {
                (c as ImageButton).imageTintList = ColorStateList.valueOf(p.dockIconTint)
            }
        }

        // 地图卡片
        // 地图卡片背景全透明：高德浮窗可能比卡片窄，边缘透出壁纸而非黑色背景
        desktopMapPanel?.setCardBackgroundColor(android.graphics.Color.TRANSPARENT)
        desktopBtnSwitchMap?.imageTintList = ColorStateList.valueOf(p.textPrimary)

        // 右侧面板：背景 + 导航图标/文字 + 时钟。
        // dock 贴边形态时面板也改为矩形（与贴边 dock 的贯穿式风格一致），悬浮形态保留 24dp 圆角。
        val panelEdge = UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE
        desktopRightPanel?.let { rp ->
            desktopRightPanelContent?.background = GradientDrawable().apply {
                setColor(p.panelBg)
                cornerRadius = if (panelEdge) 0f else 24 * density
                setStroke(1, p.divider)
            }
            rp.findViewById<ImageView>(R.id.navIconHome)?.setColorFilter(p.dockIconTint)
            rp.findViewById<ImageView>(R.id.navIconCompany)?.setColorFilter(p.dockIconTint)
            rp.findViewById<ImageView>(R.id.navIconFavorite)?.setColorFilter(p.dockIconTint)
            // 右侧面板文字：浅外观黑色、深外观白色；统一加粗 + 加大
            val panelText = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            rp.findViewById<TextView>(R.id.navLabelHome)?.let { it.setTextColor(panelText); it.setTypeface(null, Typeface.BOLD); it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }
            rp.findViewById<TextView>(R.id.navLabelCompany)?.let { it.setTextColor(panelText); it.setTypeface(null, Typeface.BOLD); it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }
            rp.findViewById<TextView>(R.id.navLabelFavorite)?.let { it.setTextColor(panelText); it.setTypeface(null, Typeface.BOLD); it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }
            rp.findViewById<TextView>(R.id.weatherText)?.let { it.setTextColor(panelText); it.setTypeface(null, Typeface.BOLD); it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }
            rp.findViewById<TextView>(R.id.clockTime)?.let { it.setTextColor(panelText); it.setTypeface(null, Typeface.BOLD); it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 56f) }
            rp.findViewById<TextView>(R.id.clockDate)?.let { it.setTextColor(panelText); it.setTypeface(null, Typeface.BOLD); it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }
            rp.findViewById<MaterialCardView>(R.id.musicPanel)?.let { mp ->
                // 音乐区完全融入右侧面板：透明、无阴影、无圆角卡片边界
                mp.setCardBackgroundColor(android.graphics.Color.TRANSPARENT)
                mp.cardElevation = 0f
                mp.radius = 0f
                mp.strokeWidth = 0
            }
            // 右侧面板自适应态背景（压缩时半透明 + 音乐卡透明）统一由 helper 覆盖
            updateRightPanelBackground()
            // 视频悬浮窗（若正在显示）同样跟随形态
            applyVideoWindowRadius()
        }
    }

    /** Dock 栏背景：颜色随深浅，圆角随形态（贴边矩形 / 悬浮圆角） */
    private fun applyDockVisual(dark: Boolean = UiTheme.isDark(this)) {
        val p = UiTheme.palette(dark)
        val dp = resources.displayMetrics.density
        val edge = UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE
        binding.dockBar.background = GradientDrawable().apply {
            setColor(p.dockBg)
            cornerRadius = if (edge) 0f else 28 * dp
            setStroke(1, p.divider)
        }
        // 右侧音乐面板圆角同步 dock 形态：贴边时矩形，悬浮时 24dp 圆角
        desktopRightPanel?.let { rp ->
            (desktopRightPanelContent?.background as? android.graphics.drawable.GradientDrawable)?.let { bg ->
                bg.cornerRadius = if (edge) 0f else 24 * dp
                desktopRightPanelContent?.background = bg
            }
            // 音乐区本身始终透明无边框，不随形态绘制独立卡片
            rp.findViewById<MaterialCardView>(R.id.musicPanel)?.radius = 0f
            // 视频悬浮窗（若正在显示）同样跟随形态
            applyVideoWindowRadius()
            // 导航标签文字样式同步（dock 形态切换时重新应用）
            val panelText = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            rp.findViewById<TextView>(R.id.navLabelHome)?.let { it.setTextColor(panelText); it.setTypeface(null, Typeface.BOLD); it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }
            rp.findViewById<TextView>(R.id.navLabelCompany)?.let { it.setTextColor(panelText); it.setTypeface(null, Typeface.BOLD); it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }
            rp.findViewById<TextView>(R.id.navLabelFavorite)?.let { it.setTextColor(panelText); it.setTypeface(null, Typeface.BOLD); it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }
            updateRightPanelBackground()
        }
    }

    /** 按 Dock 形态（贴边矩形 / 圆角悬浮）调整 dock 位置边距 + 宽度 + 地图/应用网格让位 */
    private fun applyDockStyle() {
        val dp = resources.displayMetrics.density
        val edge = UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE
        // Dock 宽度固定为 96dp，不随图标比例变化；图标大小调整时只改变图标尺寸，在栏内居中显示
        val dockW = 96f
        val barLp = binding.dockBar.layoutParams as FrameLayout.LayoutParams
        barLp.width = (dockW * dp).toInt()
        if (edge) {
            // 贴边：上下+左边都贴边，矩形贯穿全高（CarPlay 风格）
            barLp.height = FrameLayout.LayoutParams.MATCH_PARENT
            barLp.leftMargin = 0
            barLp.topMargin = 0
            barLp.bottomMargin = 0
            barLp.gravity = android.view.Gravity.START
        } else {
            // 悬浮：圆角竖条，上下留 8dp，高度铺满父容器（根布局已按系统栏做 padding）。
            // 注意：不能用 displayMetrics.heightPixels 算高度——窗口高度与根布局高度在系统栏
            // 显隐切换（尤其 FLAG_LAYOUT_NO_LIMITS 下）并不一致，车机上会出现 dock 变短、
            // 上下空隙过大的现象。match_parent 由父容器决定高度，两种形态都准确。
            // 也不能用 WRAP_CONTENT，因为 dockItems 是 0dp+weight=1，会与父容器 WRAP_CONTENT
            // 形成循环依赖，导致 dockItems.height 永远为 0，renderDock 无法渲染图标。
            barLp.height = FrameLayout.LayoutParams.MATCH_PARENT
            barLp.leftMargin = (8 * dp).toInt()
            barLp.topMargin = (8 * dp).toInt()
            barLp.bottomMargin = (8 * dp).toInt()
            barLp.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        }
        binding.dockBar.layoutParams = barLp
        applyDockVisual()

        // 地图窗口圆角：外部地图浮窗无法直接裁剪，悬浮形态下用四角壁纸遮罩补齐圆角
        if (::mapHost.isInitialized) {
            val mapRadius = (24 * dp).toInt()
            desktopMapPanel?.radius = if (edge) 0f else mapRadius.toFloat()
            // 浮窗圆角改由统一的 CornerMaskLayer 处理（单窗口、地图+音乐共用），旧四角遮罩停用
            mapHost.setCornerMask(false, 0)
            if (::cornerMaskLayer.isInitialized) syncCornerMask()
        }

        // 地图卡片：dock 右侧留出 12dp 统一间距（参考氢桌面比例）
        // 互换模式下地图锚定在右侧，左边界由互换几何决定，不能被 dock 形态覆盖
        // （否则会把"地图在右、音乐栏在左"的几何改回"贴 dock"，导致音乐栏宽度算成负值被隐藏）。
        val swapMode = ::mapHost.isInitialized && mapHost.swapped
        desktopMapPanel?.let { mp ->
            if (swapMode) return@let
            val lp = mp.layoutParams as FrameLayout.LayoutParams
            val left = if (edge) dockW + 12 else 8 + dockW + 12
            if (lp.leftMargin != (left * dp).toInt()) {
                lp.leftMargin = (left * dp).toInt()
                mp.layoutParams = lp
                // dock 形态切换导致地图位置变化，刷新高德浮窗几何（否则边缘露出卡片背景）
                mp.post { mapHost?.refreshFloat() }
            }
        }
        // 应用网格：dock 右侧留出 12dp 统一间距（参考氢桌面比例），各应用页同步
        val leftPad = appGridLeftPadDp()
        val bottomPad = (appGridBottomPadDp() * dp.toFloat()).toInt()
        for (rv in appPageViews.values) {
            rv.setPadding((leftPad * dp.toFloat()).toInt(), rv.paddingTop, rv.paddingEnd, bottomPad)
        }
    }

    /** 渲染 dock 槽位：3 个固定槽位（地图/音乐/最近）+ 用户可自定义槽位，在 dockItems 内垂直居中。
     *  空槽显示加号，已填显示应用图标（图标大小随 [UiTheme.dockIconScale]）。 */
    private fun renderDock() {
        binding.dockItems.removeAllViews()
        val dp = resources.displayMetrics.density
        // 图标尺寸自适应：按设置比例为上限，再受 dock 栏可用高/宽约束（DPI 变化也不会溢出被裁）
        val size = dockIconSizePx()
        val gap = (2 * dp).toInt()   // 图标间距 2dp
        // 固定 3 个槽位：地图/音乐/最近 + 用户可自定义槽位
        val slotCount = DockSlots.FIXED_COUNT + DockConfig.SLOT_COUNT
        val dark = UiTheme.isDark(this)
        val p = UiTheme.palette(this)
        // 注意：每个按钮必须使用独立的 RippleDrawable 实例，共享同一实例会导致点击动画跑到错误的按钮上
        val rippleColor = if (dark) 0x33FFFFFF.toInt() else 0x33000000.toInt()
        val addIcon = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_dock_add)
        // 绑定的地图/音乐包名（从 prefs 直接读取，首次渲染即可用，不需要等应用启动）
        val mapPkg = com.nui.launcher.map.MapHost.currentMapPackage(this)
        val musicPkg = getSharedPreferences("nui_music", MODE_PRIVATE).getString("music_app", null)
        val apps = DockSlots.load(this, mapPkg, musicPkg)
        for (i in 0 until slotCount) {
            val app = apps.getOrNull(i)
            val isFixed = i < DockSlots.FIXED_COUNT
            // 每个按钮独立的 RippleDrawable 实例（共享会导致点击动画错位）
            val itemBg = RippleDrawable(
                ColorStateList.valueOf(rippleColor),
                null,
                GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = 16 * dp },
            )
            val btn = android.widget.ImageButton(this).apply {
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                background = itemBg
                if (app != null) {
                    setImageDrawable(app.icon)
                    // 原车桌面图标跟随深浅模式 tint（浅色背景下可见）
                    if (app.packageName == StockHome.PKG_STOCK_HOME) {
                        imageTintList = ColorStateList.valueOf(p.dockIconTint)
                    }
                    setOnClickListener {
                        RecentApps.noteLaunch(this@MainActivity, app.packageName)
                        if (app.packageName == StockHome.PKG_STOCK_HOME) {
                            val ok = StockHome.launch(this@MainActivity)
                            if (!ok) NuiToast.show(this@MainActivity, "未找到其他桌面", Toast.LENGTH_SHORT)
                        } else {
                            runCatching { startActivity(app.launchIntent) }
                        }
                    }
                    // 固定槽位不可移除；用户配置槽位长按移除
                    if (!isFixed) {
                        setOnLongClickListener { confirmRemove(i - DockSlots.FIXED_COUNT, app); true }
                    }
                } else {
                    if (isFixed) {
                        // 固定槽位无应用时显示空（不显示加号，因为不可用户添加）
                        imageTintList = null
                        setImageDrawable(null)
                    } else {
                        setImageDrawable(addIcon)
                        // 加号颜色跟随深浅模式：深色下浅色 +，浅色下深色 +
                        imageTintList = ColorStateList.valueOf(p.dockIconTint)
                        tag = "add"
                        setOnClickListener { openPicker(i - DockSlots.FIXED_COUNT) }
                    }
                }
            }
            binding.dockItems.addView(
                btn,
                LinearLayout.LayoutParams(size, size).apply { topMargin = if (i == 0) 0 else gap },
            )
        }
        // dockApps 底部按钮固定大小 80x48dp（不跟随图标比例，给 dockItems 腾出更多空间）
        val appsLp = binding.dockApps.layoutParams
        val appBtnW = (80 * dp).toInt()
        val appBtnH = (48 * dp).toInt()
        if (appsLp.width != appBtnW || appsLp.height != appBtnH) {
            appsLp.width = appBtnW
            appsLp.height = appBtnH
            binding.dockApps.layoutParams = appsLp
        }
    }

    /** 点空槽加号：弹应用选择器填入指定槽位 */
    private fun openPicker(slot: Int) {
        if (::mapHost.isInitialized) mapHost.closeFloat()
        DockPickerDialog.show(
            context = this,
            exclude = DockConfig.filledPackages(this),
            onPick = { app ->
                DockConfig.setSlot(this, slot, app.packageName)
                renderDock()
                NuiToast.show(this, "已添加 ${app.label}", Toast.LENGTH_SHORT)
            },
            onDismiss = { if (::mapHost.isInitialized && binding.viewPager.currentItem == 1) mapHost.showFloat() },
        )
    }

    /** 长按已填槽：确认移除（变回加号即可重新添加） */
    private fun confirmRemove(slot: Int, app: AppModel): Boolean {
        if (::mapHost.isInitialized) mapHost.closeFloat()
        val d = android.app.AlertDialog.Builder(this)
            .setTitle("从 Dock 移除")
            .setMessage("移除 ${app.label}?")
            .setPositiveButton("移除") { _, _ ->
                DockConfig.setSlot(this, slot, null)
                renderDock()
                NuiToast.show(this, "已移除", Toast.LENGTH_SHORT)
            }
            .setNegativeButton("取消", null)
            .create()
        d.setOnDismissListener { if (::mapHost.isInitialized && binding.viewPager.currentItem == 1) mapHost.showFloat() }
        d.show()
        return true
    }

    private fun setupPageIndicator(count: Int) {
        binding.pageIndicator.removeAllViews()
        val dots = arrayOfNulls<View>(count)
        for (i in 0 until count) {
            val dot = View(this)
            val size = (8 * resources.displayMetrics.density).toInt()
            val lp = LinearLayout.LayoutParams(size, size).apply {
                setMargins(if (i == 0) 0 else (12 * resources.displayMetrics.density).toInt(), 0, 0, 0)
            }
            dot.layoutParams = lp
            dot.background = getDrawable(R.drawable.bg_dot_indicator)
            dot.alpha = if (i == 0) 1f else 0.35f
            dots[i] = dot
            binding.pageIndicator.addView(dot)
        }
        binding.pageIndicator.tag = dots
    }

    @Suppress("UNCHECKED_CAST")
    private fun updatePageIndicator(position: Int) {
        val dots = binding.pageIndicator.tag as? Array<View> ?: return
        if (dots.isEmpty()) return
        // 负一屏（position 0）不显示页面指示器白点
        binding.pageIndicator.visibility = if (position == 0) View.GONE else View.VISIBLE
        val safe = position.coerceIn(0, dots.size - 1)
        for (i in dots.indices) dots[i].alpha = if (i == safe) 1f else 0.35f
    }

    private fun setupMap() {
        val mapPanel = desktopMapPanel ?: return
        val mapContainer = desktopMapContainer ?: return
        val rightPanel = desktopRightPanel ?: return
        val btnSwitchMap = desktopBtnSwitchMap ?: return

        cornerMaskLayer = com.nui.launcher.map.CornerMaskLayer(this, (24 * resources.displayMetrics.density).toInt())
        cornerMaskLayer.wallpaperProvider = { binding.root.background }

        mapHost = MapHost(this, mapContainer, mapPanel)
        mapHost.autoLaunchPauseChecker = { shouldPauseAutoLaunch() }
        // 浮窗几何只在页面静止时采样：翻页动画中 mapPanel 屏幕坐标是过渡值
        mapHost.pageSettledProvider = { pagerIdle }
        // 圆角遮罩需要壁纸像素：直接取根布局背景（WallpaperController 设置的即为铺满全屏的壁纸）
        mapHost.wallpaperProvider = { binding.root.background }
        mapHost.onGeometryChanged = { binding.root.post { syncRightPanel(); mapHostRefreshDivider(); positionSwapHandles(); syncMusicFloat(); if (::musicHost.isInitialized) musicHost.requestFloatRefresh(); mapHost.refreshCornerMask(); syncCornerMask() } }
        mapHost.onFloatShown = {
            if (::musicHost.isInitialized) musicHost.bringLyricFloatToFront()
            bringSwapHandlesToFront()
            // 浮窗刚被它自己 addView 到栈顶，把圆角遮罩重新提到最上，避免"先露一帧方角"
            if (::cornerMaskLayer.isInitialized) cornerMaskLayer.bringToFront()
            syncCornerMask()
        }
        mapHost.onAutoReturnDone = { flushPendingWeatherVoice() }
        mapHost.onPickMap = {
            mapHost.closeFloat()
            if (::musicHost.isInitialized) musicHost.setMusicFloatVisible(false)
            MapPickerDialog.show(
                context = this,
                sources = refreshMapSources(),
                currentId = mapHost.currentId,
                onPick = { source ->
                    // 自动启动地图由“启动桌面后自动启动地图”开关控制；关闭时只切换绑定不拉走前台
                    mapHost.select(source, autoLaunch = UiTheme.mapAutoLaunchEnabled(this))
                    NuiToast.show(this, "已切换为 ${source.label}", Toast.LENGTH_SHORT)
                },
                onDismiss = { mapHost.showFloat(); syncMusicFloat() },
            )
        }
        // CarPlay 已连接时先抑制地图浮窗/自动启动，桌面由 CarPlay 占位接管
        refreshCarPlayDesktopPlaceholder()
        // 桌面启动后是否自动启动地图由设置开关控制，默认关闭；首次引导期间不抢前台
        mapHost.start(mapSources, autoLaunch = UiTheme.mapAutoLaunchEnabled(this))
        // 初始化时原厂摄像头已经开着（如 NUI 进程在摄像头画面期间重启）：直接按当前状态应用右侧 1/3
        val initCamSignal = com.nui.launcher.car.CarTurnCamera.currentSignal()
        if (initCamSignal != com.nui.launcher.car.CarTurnCamera.NONE) {
            onCameraOverlaySignal(initCamSignal)
        }
        // 触摸分割条（独立悬浮窗，不走 Activity.dispatchTouchEvent）也要重置闲置计时
        mapHost.onDividerInteract = { onUserActive() }
        // 底部互换横条常驻，跟随分割条显隐（分割条在非桌面页/对话框/失焦时隐藏，横条同步隐藏）
        mapHost.onDividerVisibilityChanged = { visible -> if (visible) showSwapHandles() else hideSwapHandles() }
        // 创建分割条 overlay（只创建一次，之后非 page0 时移出屏幕、page0 时定位）
        mapHost.showDivider()
        applyCarPlayLinkedState(carPlayLinkedState)

        btnSwitchMap.setOnClickListener { showMapPicker() }

        // 语音唤醒感知：无障碍服务在同一进程，通过总线路由到这里
        VoiceAssistBus.addListener(voiceAssistListener)
        VoiceAssistBus.addCommandListener(voiceCommandListener)
    }

    /** 当前是否正在显示原厂左右转向盲区画面（期间桌面浮窗/分割条/音乐浮窗保持相机布局，不按普通桌面恢复） */
    private fun isCameraOverlayActive(): Boolean =
        com.nui.launcher.car.CarTurnCamera.currentSignal() != com.nui.launcher.car.CarTurnCamera.NONE

    /**
     * 原厂左右转向盲区信号（0=关闭，1=左转，2=右转）：
     * 显示期间把高德悬浮地图挪到屏幕右侧 1/3，让出左侧 2/3 给原厂摄像头；
     * 不暂停音乐，仅隐藏桌面歌词浮窗；若在负一屏则暂停动态视频壁纸；
     * 语音提示按桌面设置“汽车控制 → 转向语音文字”配置播报（默认关闭；默认文字请看左边/右边）。
     * 盲区画面结束后恢复地图、桌面歌词（若仍在播放且开关开启）和壁纸。
     */
    private fun onCameraOverlaySignal(signal: Int) {
        val active = signal != com.nui.launcher.car.CarTurnCamera.NONE
        Log.i("NUI.Main", "camera overlay signal=$signal active=$active")
        if (::mapHost.isInitialized) mapHost.setCameraOverlay(active)
        if (active) {
            if (::mapHost.isInitialized) mapHost.setDividerVisible(false)
            if (::musicHost.isInitialized) {
                musicHost.setMusicFloatVisible(false)
                musicHost.setCameraLyricHidden(true)
            }
            if (binding.viewPager.currentItem == 0) {
                minusVideo?.pause()
                minusWallpaperPausedForCamera = true
            }
            val turnId = when (signal) {
                com.nui.launcher.car.CarTurnCamera.LEFT -> "left"
                com.nui.launcher.car.CarTurnCamera.RIGHT -> "right"
                else -> null
            }
            if (turnId != null) {
                val cfg = com.nui.launcher.car.CarStateVoice.turnVoiceText(applicationContext, turnId)
                Log.i("NUI.Main", "camera overlay turn voice id=$turnId text=${cfg.ifEmpty { "（空）" }}")
                com.nui.launcher.car.CarStateVoice.speakTurnVoice(applicationContext, turnId)
            }
        } else {
            if (minusWallpaperPausedForCamera) {
                minusWallpaperPausedForCamera = false
                if (activityResumed && binding.viewPager.currentItem == 0 &&
                    ::wallpaper.isInitialized && wallpaper.hasMinusVideo()
                ) {
                    minusVideo?.ensurePlaying()
                }
            }
            // 若此时仍处于倒车 R 档：保持悬浮层隐藏；否则由 syncCriticalScenePause 统一恢复
            if (com.nui.launcher.car.CarStateVoice.isReverseGear()) {
                if (::mapHost.isInitialized) {
                    mapHost.closeFloat()
                    mapHost.setDividerVisible(false)
                }
                if (::musicHost.isInitialized) musicHost.setMusicFloatVisible(false)
            }
        }
        syncAutoLaunchPause()
        syncCriticalScenePause()
    }

    /**
     * CarPlay 界面进入/退出前台：
     *  - 进入：挂起高德巡航广播接收 → 暂停音乐/视频（仅播放中）→ 停止高德导航 → 收起浮窗 → 切音频源到 CarPlay；
     *    导航/媒体不自动恢复，等同用户自己停止/暂停。
     *  - 退出：恢复巡航广播接收 → 切音频源到我的音乐；导航/音乐保持停止/暂停状态。
     */
    private fun onCarPlayForegroundChanged(foreground: Boolean) {
        if (isDestroyed || isFinishing) return
        // CarPlay 进出时同步一次 USB 连接状态，保证回到桌面时占位/原地图状态正确
        refreshCarPlayDesktopPlaceholder()
        if (foreground) {
            // 先挂起广播，避免停导航和切界面期间还触发巡航 TTS/卡片刷新
            navInfoHost?.setCarPlayActive(true)
            if (::videoHost.isInitialized) videoHost.pauseForCarPlay()
            if (::musicHost.isInitialized) musicHost.pauseForCarPlay()
            com.nui.launcher.nav.NavHost.stopNavigation(this, showToast = false)
            if (::mapHost.isInitialized) {
                mapHost.closeFloat()
                mapHost.setDividerVisible(false)
            }
            CarAudioSourceController.onCarPlayForegroundChanged(this, true)
            Log.i("NUI.Main", "CarPlay 前台：停导航、暂停媒体、挂起巡航广播、切换音频源")
        } else {
            navInfoHost?.setCarPlayActive(false)
            CarAudioSourceController.onCarPlayForegroundChanged(this, false)
            Log.i("NUI.Main", "CarPlay 退出前台：恢复巡航广播接收、切换音频源到我的音乐")
        }
    }

    // ==================== CarPlay 桌面占位（替代悬浮地图） ====================

    private val carPlayLinkPoll = object : Runnable {
        override fun run() {
            if (isDestroyed || isFinishing) return
            pollCarPlayLinkedAsync()
            carPlayLinkHandler.postDelayed(this, CARPLAY_LINK_POLL_MS)
        }
    }

    /** NUI 回到前台才开始低频检查 CarPlay 连接；退后台不轮询 */
    private fun startCarPlayPlaceholderWatch() {
        stopCarPlayPlaceholderWatch()
        refreshCarPlayDesktopPlaceholder()
        carPlayLinkHandler.postDelayed(carPlayLinkPoll, CARPLAY_LINK_POLL_MS)
    }

    private fun stopCarPlayPlaceholderWatch() {
        carPlayLinkHandler.removeCallbacks(carPlayLinkPoll)
    }

    /** 同步读取一次连接状态并刷新桌面占位（用于 onResume / CarPlay 进出） */
    private fun refreshCarPlayDesktopPlaceholder() {
        val linked = runCatching { CarPlaySession.isLinked(applicationContext) }
            .getOrDefault(carPlayLinkedState)
        applyCarPlayLinkedState(linked)
    }

    /** 后台线程读取连接状态，避免 getprop 兜底阻塞主线程 */
    private fun pollCarPlayLinkedAsync() {
        if (carPlayLinkCheckInFlight) return
        carPlayLinkCheckInFlight = true
        runCatching {
            carPlayLinkExecutor.execute {
                val linked = runCatching { CarPlaySession.isLinked(applicationContext) }
                    .getOrDefault(carPlayLinkedState)
                runOnUiThread {
                    carPlayLinkCheckInFlight = false
                    if (!isDestroyed && !isFinishing) applyCarPlayLinkedState(linked)
                }
            }
        }.onFailure { carPlayLinkCheckInFlight = false }
    }

    /**
     * 根据 CarPlay 是否已连接切换桌面右侧地图区域：
     *  - 已连接：隐藏高德悬浮地图/分割条/切换按钮，显示原厂 CarPlay 图标占位，点击整个区域启动 CarPlay；
     *  - 未连接：隐藏占位，恢复原悬浮地图与自动启动逻辑。
     */
    private fun applyCarPlayLinkedState(linked: Boolean) {
        if (isDestroyed || isFinishing) return
        val changed = !carPlayStateInitialized || linked != carPlayLinkedState
        carPlayLinkedState = linked
        carPlayStateInitialized = true
        val onDesktop = binding.viewPager.currentItem == 1
        val showPlaceholder = linked && onDesktop
        // ViewPager 重建页面后会换新的 View 实例（默认 GONE/VISIBLE），所以每次都要同步可见性，
        // 不能只在 linked 状态变化时设置。
        val placeholderVis = if (showPlaceholder) View.VISIBLE else View.GONE
        desktopCarPlayPlaceholder?.let { if (it.visibility != placeholderVis) it.visibility = placeholderVis }
        carPlayPlaceholderShown = showPlaceholder
        val switchVis = if (linked) View.GONE else View.VISIBLE
        desktopBtnSwitchMap?.let { if (it.visibility != switchVis) it.visibility = switchVis }
        // CarPlay 已连接时同步屏蔽/恢复音乐自动启动及自动返回桌面
        if (::musicHost.isInitialized) musicHost.setCarPlaySuppressed(linked)
        if (::mapHost.isInitialized) {
            val wasSuppressed = mapHost.isSuppressed()
            if (linked != wasSuppressed) mapHost.setSuppressed(linked)
            if (linked) {
                if (changed || !wasSuppressed) {
                    mapHost.closeFloat()
                    mapHost.setDividerVisible(false)
                    if (::cornerMaskLayer.isInitialized) cornerMaskLayer.detach()
                    pendingDesktopFloatRestore = false
                    if (::musicHost.isInitialized) musicHost.requestFloatRefresh()
                }
            } else if (changed || wasSuppressed) {
                if (onDesktop && !pendingDesktopFloatRestore &&
                    !mapHost.isSuspendedForVoice() && !VoiceAssistBus.active) {
                    mapHost.resumeFloat()
                    mapHost.setDividerVisible(true)
                    mapHost.refreshFloat()
                    mapHost.refreshDivider()
                }
            }
        }
        if (changed) {
            Log.i("NUI.Main", "CarPlay desktop placeholder linked=$linked onDesktop=$onDesktop")
        }
    }

    private fun launchCarPlayFromPlaceholder() {
        val pkg = CarPlaySession.UI_PACKAGE
        val intent = packageManager.getLaunchIntentForPackage(pkg)
            ?: Intent().setClassName(pkg, "com.humaxdigital.carplay.activity.CarPlayActivity")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { startActivity(intent) }
            .onFailure {
                Log.w("NUI.Main", "launch CarPlay failed: ${it.message}")
                android.widget.Toast.makeText(this, "未找到 CarPlay", android.widget.Toast.LENGTH_SHORT).show()
            }
    }

    /** 语音助手状态变化：唤醒即收起悬浮地图，结束后恢复 */
    private fun onVoiceAssistChanged(active: Boolean) {
        if (!VoiceAssist.enabled(this)) return
        if (!isPrimaryInstance()) return
        if (VoiceAssistBus.active != active) return
        // 语音助手窗口出现/退出时暂停或恢复地图/音乐自动启动倒计时
        syncAutoLaunchPause()
        if (active) {
            if (::mapHost.isInitialized && mapHost.suspendForVoiceAssist()) {
                // 遮罩/互换横条跟随分割条一起收掉
                if (::cornerMaskLayer.isInitialized) cornerMaskLayer.detach()
            }
            // 语音交互需要听清用户说话：音乐有在播放就先暂停（记录状态，结束后恢复）
            if (::musicHost.isInitialized) musicHost.pauseForVoice()
            return
        }
        // 语音结束：只恢复被语音暂停的音乐，用户自己暂停的不动
        if (::musicHost.isInitialized) musicHost.resumeAfterVoice()
        if (!::mapHost.isInitialized) return
        val desktopVisible = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
            binding.viewPager.currentItem == 1
        if (!desktopVisible) {
            // 语音结束后没回到桌面：只清状态，浮窗交给下次 onResume / 切回 page0 恢复
            mapHost.restoreAfterVoiceAssist(allowShow = false)
            return
        }
        // 语音导航候选界面正在显示：浮窗不能盖在候选界面上面，等选完/取消后再恢复
        if (::navHost.isInitialized && navHost.isDestinationPickerActive()) {
            mapHost.restoreAfterVoiceAssist(allowShow = false)
            return
        }
        mapHost.restoreAfterVoiceAssist(allowShow = true)
        syncCornerMask()
    }

    /**
     * 执行语音界面里读到的指令。
     * 导航走 NavHost（回家/公司复用一键导航，其余把地名交给高德搜索）；打开应用按名称匹配已安装应用。
     */
    /** 语音指令去重：同一条指令 1.5s 内只执行一次（无障碍事件可能重复上报） */
    // 进程级去重：MainActivity 可能有多个实例同时存活（各自都挂了命令监听），
    // 实例字段去重挡不住，会重复执行（实测一条语音开两次应用、两条 toast）
    private var lastVoiceCmdSt: String? get() = St.lastCmd; set(v) { St.lastCmd = v }
    private var lastVoiceCmdAtSt: Long get() = St.lastCmdAt; set(v) { St.lastCmdAt = v }

    private fun executeVoiceCommand(command: com.nui.launcher.voice.VoiceCommand) {
        if (isFinishing || isDestroyed) return
        val key = command.toString()
        val now = android.os.SystemClock.elapsedRealtime()
        if (key == lastVoiceCmdSt && now - lastVoiceCmdAtSt < 1500L) {
            android.util.Log.i("NuiVoiceAssist", "skip duplicate: $key")
            return
        }
        lastVoiceCmdSt = key
        lastVoiceCmdAtSt = now
        android.util.Log.i("NuiVoiceAssist", "execute: $command (activity=${Integer.toHexString(System.identityHashCode(this))})")
        // 启动外部应用/导航前，先取消"自动启动地图→回桌面"的定时任务，
        // 否则几秒后那两次 HOME 会把刚打开的应用顶到后台。
        // 关键字导航先弹候选界面：期间先暂停倒计时，选中后才取消（取消选择则恢复剩余时间）。
        val deferMapAutoLaunchCancel = command is com.nui.launcher.voice.VoiceCommand.NaviSearch &&
            ::navHost.isInitialized && navHost.willShowKeywordPicker()
        if (::mapHost.isInitialized && !deferMapAutoLaunchCancel) mapHost.cancelAutoReturnHome()
        when (command) {
            com.nui.launcher.voice.VoiceCommand.NaviHome ->
                if (::navHost.isInitialized) navHost.naviHome()
            com.nui.launcher.voice.VoiceCommand.NaviCompany ->
                if (::navHost.isInitialized) navHost.naviCompany()
            is com.nui.launcher.voice.VoiceCommand.NaviSearch ->
                if (::navHost.isInitialized) navHost.naviKeyword(command.dest)
            com.nui.launcher.voice.VoiceCommand.NaviStop ->
                if (::navHost.isInitialized) navHost.naviStop()
                else com.nui.launcher.nav.NavHost.stopNavigation(this)
            is com.nui.launcher.voice.VoiceCommand.OpenApp -> launchAppByName(command.name)
            com.nui.launcher.voice.VoiceCommand.OpenLauncherSettings -> openDesktopSettingsFromVoice()
            com.nui.launcher.voice.VoiceCommand.SummerMode -> {
                CarProps.armSummerMode(applicationContext)
                NuiToast.show(this, "夏天模式已开启：下次锁车四窗留缝（仅一次）", Toast.LENGTH_LONG)
            }
            is com.nui.launcher.voice.VoiceCommand.MusicSearch ->
                com.nui.launcher.voice.VoiceMusicSearch.search(this, command.query)
            is com.nui.launcher.voice.VoiceCommand.MusicPlay ->
                com.nui.launcher.voice.VoiceMusicSearch.playIfNotPlaying(this)
        }
    }

    /** 首次安装后弹出设置引导：权限逐项授权 + 地图/音乐 App 绑定 + 自动启动开关/时刻 */
    private fun maybeShowOnboarding() {
        if (isDestroyed || isFinishing) return
        if (isCriticalSceneActive()) return
        if (onboardingDialog?.isShowing == true) return
        if (!OnboardingDialog.shouldShow(this)) return
        if (settingsDialog?.isShowing == true) return
        // 引导期间关闭并禁止恢复悬浮地图/分割条，它们是系统 overlay，会盖在弹窗上面
        if (::mapHost.isInitialized) mapHost.setGuideMode(true)
        val dlg = OnboardingDialog(this)
        dlg.mapLabelProvider = {
            if (!::mapHost.isInitialized) null
            else mapSources.firstOrNull { it.id == mapHost.currentId }?.label
        }
        dlg.onPickMap = {
            // 引导里只切换地图绑定，不自动启动地图 App
            if (::mapHost.isInitialized) {
                MapPickerDialog.show(
                    context = this,
                    sources = refreshMapSources(),
                    currentId = mapHost.currentId,
                    onPick = { source ->
                        mapHost.select(source, autoLaunch = false)
                        NuiToast.show(this, "已选择 ${source.label}", Toast.LENGTH_SHORT)
                        dlg.refresh()
                    },
                )
            }
        }
        dlg.onUserTouch = { onUserActive() }
        dlg.setOnDismissListener {
            onboardingDialog = null
            if (!isFinishing && !isDestroyed) {
                if (::mapHost.isInitialized) {
                    mapHost.setGuideMode(false)
                    if (binding.viewPager.currentItem == 1) {
                        mapHost.showFloat()
                        mapHost.setDividerVisible(true)
                    }
                }
                if (::musicHost.isInitialized) musicHost.refresh()
            }
        }
        dlg.refresh()
        onboardingDialog = dlg
        dlg.show()
    }

    /** 打开 NUI 桌面设置弹窗（应用列表入口与语音指令共用） */
    private fun openDesktopSettings() {
        if (isFinishing || isDestroyed) return
        if (settingsDialog?.isShowing == true) return
        // 冷启动语音拉回时 onResume 早于 setupWallpaper，等壁纸/主界面初始化完再弹
        if (!::wallpaper.isInitialized) {
            binding.root.postDelayed({
                if (!isFinishing && !isDestroyed) openDesktopSettings()
            }, 150L)
            return
        }
        val dlg = com.nui.launcher.settings.SettingsDialog(this)
        dlg.wallpaperHasCustom = { slot -> wallpaper.hasCustom(slot) }
        dlg.wallpaperDisplayName = { slot -> wallpaper.wallpaperDisplayName(slot) }
        dlg.onWallpaperPick = { slot -> wallpaper.showMenu(slot) }
        // 地图：绑定应用名称 + 点击更换（原 dock 长按进入地图调整的入口已移除）
        dlg.mapLabelProvider = {
            if (!::mapHost.isInitialized) null
            else mapSources.firstOrNull { it.id == mapHost.currentId }?.label
        }
        dlg.onPickMap = { showMapPickerForSettings(dlg) }
        // 设置弹窗内的触摸也重置闲置计时
        dlg.onUserTouch = { onUserActive() }
        dlg.onMinusWallpaperPick = { day -> wallpaper.showMinusMenu(day) }
        dlg.onMusicFloatChanged = { syncMusicFloat() }
        dlg.minusWallpaperStatus = { day ->
            wallpaper.minusWallpaperDisplayName(day) ?: "跟随桌面"
        }
        dlg.minusRandomStatus = { wallpaper.minusRandomFolderName() ?: "未启用" }
        dlg.onMinusRandomPick = { wallpaper.showMinusRandomMenu() }
        // 负一屏偏好（大号时钟 / 闲置自动进入 / 等待时间）变化即时生效
        dlg.onMinusPrefsChanged = { applyMinusPrefs() }
        // 设置面板关闭时刷新桌面主题/dock/音乐栏/应用列表（Dialog 关闭不触发 onResume）
        dlg.setOnDismissListener {
            settingsDialog = null
            applyTheme()
            applyDockStyle()
            renderDock()
            // 隐藏/恢复应用可能已变化：重载应用网格（而非仅 notifyDataSetChanged，
            // 否则恢复的应用不会重新出现）
            appGridLoaded = false
            // 应用页 ViewHolder 复用，无需 clear（loadAppGrid 增量更新时会重新 bind）
            loadAppGrid()
            if (::musicHost.isInitialized) musicHost.refresh()
        }
        settingsDialog = dlg
        dlg.show()
        // 回调在构造后才赋值，构造内的首次 refreshWallpaper 拿不到负一屏状态，show 后补刷一次
        dlg.refreshWallpaper()
        dlg.refreshMap()
    }

    /** 按名称打开应用（匹配与启动逻辑在 VoiceAppLauncher，服务兜底路径也用它） */
    private fun launchAppByName(name: String) {
        com.nui.launcher.voice.VoiceAppLauncher.launch(this, name)
    }

    /** 语音打开 NUI 桌面设置：当前在前台直接打开，否则带 extra 拉回桌面页再打开 */
    private fun openDesktopSettingsFromVoice() {
        if (activityResumed && !isFinishing && !isDestroyed) {
            if (binding.viewPager.currentItem != 1) binding.viewPager.setCurrentItem(1, false)
            openDesktopSettings()
        } else {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(EXTRA_OPEN_SETTINGS, true)
            }
            startActivity(intent)
        }
    }

    /** 地图几何/布局变化后刷新悬浮分割条位置（mapHost 可能未初始化则跳过） */
    private fun mapHostRefreshDivider() {
        if (::mapHost.isInitialized) mapHost.refreshDivider()
    }

    /** 桌面音乐面板的屏幕边界（x1,y1,x2,y2）；面板隐藏/未布局时返回 null。
     *  直接作为音乐悬浮窗口边界（面板全宽）：悬浮音乐内容会自适应窗口尺寸
     *  （实测正常模式拖动面板变宽时悬浮区域跟着变大、无上限），窗口必须与
     *  面板等大——窗口窄于面板会露出 NUI 自己的音乐卡（此前误加"内容固定宽"
     *  的封顶导致互换模式露出卡片左半边，已撤）。 */
    private fun rightPanelBounds(): IntArray? {
        val rp = desktopRightPanel ?: return null
        if (rp.visibility != View.VISIBLE || rp.width <= 0 || rp.height <= 0) return null
        val loc = IntArray(2)
        rp.getLocationOnScreen(loc)
        if (loc[0] <= 0 || loc[1] <= 0) return null
        return intArrayOf(loc[0], loc[1], loc[0] + rp.width, loc[1] + rp.height)
    }

    /** 同步音乐浮窗显隐：仅桌面页(1)且音乐面板可见时请求绑定的音乐 App 在该窗口悬浮显示。
     *  设置「音乐悬浮显示」未开启、无绑定 App 或 App 无悬浮插件时为幂等空操作。 */
    private fun syncMusicFloat() {
        if (!::musicHost.isInitialized) return
        val onDesktop = binding.viewPager.currentItem == 1
        val panelVisible = desktopRightPanel?.visibility == View.VISIBLE
        val pickerShowing = ::navHost.isInitialized && navHost.isDestinationPickerActive()
        val want = onDesktop && panelVisible && !pickerShowing && !isCameraOverlayActive()
        // 翻页动画中右侧面板还在移动，这时取到的是过渡坐标（实测出现过
        // Rect(556,4-804,716) 这类屏幕中部的值）。此时重发 showmap 会让
        // 音乐浮窗瞬移到中间再跳回来 —— 这正是"切换时位置跳变"的成因。
        // 动画期间只处理"该关闭"，显示一律等 IDLE 后的那次 syncMusicFloat 落位。
        if (!pagerIdle) {
            if (!want) musicHost.setMusicFloatVisible(false)
            syncCornerMask()
            return
        }
        musicHost.setMusicFloatVisible(want)
        syncCornerMask()
    }

    /** 收集当前需要圆角的外部浮窗矩形（地图 / 音乐），交给统一遮罩层 [cornerMaskLayer]。
     *
     *  只有「外观=悬浮」且停在桌面页才需要（贴边形态是直角卡片，负一屏/应用列表没有浮窗）。
     *  地图浮窗矩形由 MapHost 提供（含 4px 外扩），音乐浮窗矩形就是右侧音乐面板（同样外扩 4px），
     *  与 sendMusicFloatBroadcast 里给音乐 App 的 showmap 边界保持完全一致，遮罩才能严丝合缝。 */
    /** 栈顶包名查询走后台线程：getRunningTasks 是跨进程 Binder，车机上可能几毫秒，
     *  放在主线程会压翻页/拖动动画，所以一律异步查、查完回主线程再决定摘不摘窗。 */
    private val maskCheckExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val maskHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var maskCheckPending = false

    private var lastExternalLaunchAt = 0L

    private fun scheduleForegroundCheck() {
        // 只在"刚启动过外部 App"的 10s 窗口内做栈顶校验。
        // 平时桌面静止时查它没有任何收益，而部分车机 ROM 的 getRunningTasks 返回不可靠
        // （把还在前台的 Launcher 判成"不是栈顶"），会把圆角误摘之后再也不恢复。
        if (android.os.SystemClock.elapsedRealtime() - lastExternalLaunchAt > 10_000L) return
        if (maskCheckPending || isDestroyed || isFinishing) return
        maskCheckPending = true
        maskCheckExecutor.execute {
            val top = try {
                val am = getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                am.getRunningTasks(1).firstOrNull()?.topActivity?.packageName
            } catch (e: Exception) {
                null
            }
            maskHandler.post {
                maskCheckPending = false
                if (isDestroyed || isFinishing) return@post
                // top 为 null（权限受限/查询失败）时保守不动，宁可留着也不误摘
                val notMine = top != null && top != packageName
                if (notMine || !hasWindowFocus()) {
                    if (::cornerMaskLayer.isInitialized) cornerMaskLayer.detach()
                }
            }
        }
    }

    private val cornerMaskWatchdog = object : Runnable {
        override fun run() {
            if (isDestroyed || isFinishing) return
            if (!::cornerMaskLayer.isInitialized) return
            // 主线程只做零成本的焦点判断；需要查栈顶时丢给后台线程
            if (!hasWindowFocus()) cornerMaskLayer.detach() else scheduleForegroundCheck()
            maskHandler.postDelayed(this, 1_000L)
        }
    }

    private fun syncCornerMask() {
        if (!::cornerMaskLayer.isInitialized || isDestroyed || isFinishing) return
        // 延迟任务（回桌面 700/1800ms 兜底、焦点回调 300ms）可能在"已经启动别的 App"之后才执行，
        // 这时再把窗口 add 回来就会挂到对方全屏界面上 —— 必须只在前台且有焦点时才允许出现。
        if (!hasWindowFocus()) {
            cornerMaskLayer.detach()
            return
        }
        if (isCameraOverlayActive()) {
            cornerMaskLayer.setVisible(false)
            return
        }
        val onDesktop = binding.viewPager.currentItem == 1
        val floating = UiTheme.dockStyle(this) == UiTheme.DockStyle.FLOAT
        if (!onDesktop || !floating) {
            cornerMaskLayer.setVisible(false)
            return
        }
        // 翻页动画期间右侧面板还在移动，rightPanelBounds() 会返回中间态坐标，
        // 直接画会在屏幕中部闪一块遮罩。动画期先不画，等 idle（含下面 700/1800ms 兜底）再画。
        if (!pagerIdle) {
            cornerMaskLayer.setVisible(false)
            return
        }
        val targets = ArrayList<com.nui.launcher.map.CornerMaskLayer.Target>(2)
        if (::mapHost.isInitialized) {
            mapHost.floatWindowRect()?.let { targets.add(com.nui.launcher.map.CornerMaskLayer.Target(it)) }
        }
        if (::musicHost.isInitialized && musicHost.isMusicFloatShowing()) {
            rightPanelBounds()?.let {
                val inset = 4
                targets.add(
                    com.nui.launcher.map.CornerMaskLayer.Target(
                        android.graphics.Rect(it[0] - inset, it[1] - inset, it[2] + inset, it[3] + inset),
                    ),
                )
            }
        }
        cornerMaskLayer.update(targets, true)
        // 异步复核栈顶：如果 700/1800ms 这类延迟任务执行时目标 App 已经在前台，
        // 这里会在下一帧把它摘掉，而不是把窗口留在对方界面上。
        scheduleForegroundCheck()
    }

    /** 弹出地图选择器更换悬浮地图。[onPicked] 在选择后回调（设置面板用它刷新绑定名称）。
     *  选择器显示期间隐藏悬浮地图与分割条：两者都是 TYPE_APPLICATION_OVERLAY，
     *  会压在对话框之上，用户既看不清选项也点不到（竖条尤其明显）。 */
    private fun showMapPicker(onPicked: () -> Unit = {}) {
        if (!::mapHost.isInitialized) return
        mapHost.closeFloat()
        mapHost.setDividerVisible(false)
        // 音乐浮窗同为外部 overlay，对话框期间必须关闭，否则压在选择器之上
        if (::musicHost.isInitialized) musicHost.setMusicFloatVisible(false)
        MapPickerDialog.show(
            context = this,
            sources = refreshMapSources(),
            currentId = mapHost.currentId,
            onPick = { source ->
                // 自动启动地图由“启动桌面后自动启动地图”开关控制；关闭时只切换绑定不拉走前台
                mapHost.select(source, autoLaunch = UiTheme.mapAutoLaunchEnabled(this))
                NuiToast.show(this, "已切换为 ${source.label}", Toast.LENGTH_SHORT)
                onPicked()
            },
            onDismiss = {
                if (binding.viewPager.currentItem == 1) {
                    mapHost.showFloat()
                    mapHost.setDividerVisible(true)
                }
                syncMusicFloat()
            },
        )
    }

    /** 桌面设置 → 地图 → 绑定地图应用 */
    private fun showMapPickerForSettings(dlg: com.nui.launcher.settings.SettingsDialog) {
        showMapPicker { dlg.refreshMap() }
    }

    private fun setupNav() {        navHost = NavHost(this, desktopBtnNavHome!!, desktopBtnNavCompany!!)
        navHost.onPickerActiveChanged = { syncAutoLaunchPause() }
        navHost.onDestinationPicked = { if (::mapHost.isInitialized) mapHost.cancelAutoReturnHome() }
        navHost.onHideFloat = {
            mapHost.closeFloat()
            if (::musicHost.isInitialized) {
                musicHost.setMusicFloatVisible(false)
                // 悬浮歌词是独立的 APPLICATION_OVERLAY 窗口，会压在对话框之上，一并收起
                musicHost.setFloatAreaVisible(false)
            }
        }
        navHost.onShowFloat = {
            if (binding.viewPager.currentItem == 1) {
                if (::musicHost.isInitialized) musicHost.setFloatAreaVisible(true)
                mapHost.showFloat()
                syncMusicFloat()
            }
        }
        navHost.onSelectMapPackage = { pkg ->
            refreshMapSources().firstOrNull { it.packageName == pkg }?.let { src ->
                mapHost.select(src, autoLaunch = false)
            }
        }
        navHost.start()
        // 导航信息显示：导航中右上角按钮区切换为导航卡（转向/距离/时间/道路/速度）
        navInfoHost = com.nui.launcher.nav.NavInfoHost(
            this,
            desktopNavInfoOverlay!!,
        )
        // 导航/巡航进行中不自动进入负一屏：激活时取消计时，结束时重新调度
        navInfoHost?.onNavActive = { setupAutoMinusTimer() }
        navInfoHost?.onNavInactive = { setupAutoMinusTimer() }
        navInfoHost?.start()
        // 启动即校准：SYSTEM 模式下把系统当前深浅下发给高德（高德此时可能尚未运行，失败无害，回前台/返回时会重发）
        syncAmapDayNightForSystem(force = true)
        // 音乐区上方的红绿灯条：复用 60073 巡航红绿灯胶囊渲染
        desktopLightBar?.let { navInfoHost?.attachLightBar(it) }
        bindNavFavoriteClick()
    }

    /** 收藏夹按钮：打开高德地图收藏夹。page0 由 ViewPager2 管理，ViewHolder 重建后
     *  旧引用失效，须在 bindDesktop 每次重建时重新绑定 */
    private fun bindNavFavoriteClick() {
        desktopBtnNavFavorite?.setOnClickListener {
            val pkg = MapBinding.navigationPackage(this)
            if (pkg == null) {
                NuiToast.show(this, "请先绑定地图应用", android.widget.Toast.LENGTH_SHORT)
                return@setOnClickListener
            }
            val intent = android.content.Intent(
                android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse("androidauto://openFavorite?sourceApplication=nui")
            ).apply { setPackage(pkg) }
            runCatching { startActivity(intent) }
                .onSuccess {
                    // 打开收藏夹后自动回桌面（带防高德冷启动抢回的重试守护）
                    AutoReturn.schedule(this, 4000L, forceDesktop = true)
                }
                .onFailure {
                    val name = MapApps.label(this, pkg) ?: pkg
                    NuiToast.show(this, "无法打开 $name 收藏夹", android.widget.Toast.LENGTH_SHORT)
                }
        }
    }

    /** 右侧面板自适应：绑定时挂全局布局监听，导航卡/红绿灯条显隐或高度变化都会重新分配高度 */
    private fun bindRightPanelAdaptive(v: View) {
        desktopRightPanel?.let { rp ->
            rp.clipToOutline = true
            rp.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    val edge = UiTheme.dockStyle(this@MainActivity) == UiTheme.DockStyle.EDGE
                    outline.setRoundRect(0, 0, view.width, view.height, if (edge) 0f else 24 * resources.displayMetrics.density)
                }
            }
            rp.invalidateOutline()
        }
        desktopRightPanelContent?.viewTreeObserver?.addOnGlobalLayoutListener { scheduleRightPanelLayout() }
        desktopRightPanelContent?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleRightPanelLayout() }
        desktopNavRow?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleRightPanelLayout() }
        desktopNavInfoOverlay?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleRightPanelLayout() }
        desktopLightBar?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleRightPanelLayout() }
        desktopMusicPanel?.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (l == ol && t == ot && r == or && b == ob) return@addOnLayoutChangeListener
            val h = b - t
            val externalAudio = ::musicHost.isInitialized && musicHost.isExternalAudioSource()
            if (h > 0 && !externalAudio && !rightPanelAdaptiveActive && isRightPanelNormalState()) {
                val lp = desktopMusicPanel?.layoutParams
                if (lp != null && lp.height == ViewGroup.LayoutParams.WRAP_CONTENT) preferredMusicHeightPx = h
            }
            scheduleRightPanelLayout()
        }
    }

    private fun isRightPanelNormalState(): Boolean {
        val navVisible = desktopNavInfoOverlay?.visibility == View.VISIBLE
        val lightVisible = desktopLightBar?.visibility == View.VISIBLE
        return !navVisible && !lightVisible
    }

    private fun scheduleRightPanelLayout() {
        if (rightPanelLayoutScheduled) return
        rightPanelLayoutScheduled = true
        binding.root.post {
            rightPanelLayoutScheduled = false
            updateRightPanelLayout()
        }
    }

    private fun measureViewHeight(view: View, widthPx: Int): Int {
        if (view.visibility == View.GONE) return 0
        val wSpec = View.MeasureSpec.makeMeasureSpec(widthPx.coerceAtLeast(0), View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(wSpec, hSpec)
        return view.measuredHeight
    }

    /**
     * 计算右侧面板剩余高度：导航卡/红绿灯条/时钟自然高度优先保留，剩余给音乐区；
     * 空间不够时依次：隐藏时钟日期 → 音乐压到三按钮最小高度；仍然不够则解除时钟 weight，
     * 宁可底部音乐贴边裁切，也保证时间与导航永远可见。
     */
    private fun updateRightPanelLayout() {
        if (isDestroyed || isFinishing) return
        val content = desktopRightPanelContent ?: return
        val panel = desktopMusicPanel ?: return
        val clockArea = desktopClockArea ?: return
        if (content.visibility != View.VISIBLE) return
        val cw = content.width - content.paddingLeft - content.paddingRight
        val ch = content.height - content.paddingTop - content.paddingBottom
        if (cw <= 0 || ch <= 0) return
        val nav = desktopNavInfoOverlay
        val navRow = desktopNavRow
        val light = desktopLightBar
        val navInfoH = if (nav?.visibility == View.VISIBLE && nav.height > 0) nav.height else 0
        val navRowH = if (navRow?.visibility == View.VISIBLE && navRow.height > 0) navRow.height else 0
        val topH = navInfoH + navRowH
        val lightH = if (light?.visibility == View.VISIBLE && light.height > 0) {
            light.height + ((light.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0)
        } else 0
        val clockMargin = (clockArea.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val musicMargin = (panel.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0

        // 日期块高度缓存（强制隐藏日期时用它还原完整时钟自然高度）
        val dateView = desktopClockDate
        if (dateView != null && dateView.visibility == View.VISIBLE) {
            val dh = dateView.height.takeIf { it > 0 } ?: measureViewHeight(dateView, cw)
            val dm = (dateView.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
            if (dh > 0) savedClockDateBlockPx = dh + dm
        }
        val measuredClock = measureViewHeight(clockArea, cw)
        if (measuredClock <= 0) return
        val clockFullNeed = measuredClock + if (clockDateForcedHidden) savedClockDateBlockPx else 0
        val clockReducedNeed = (clockFullNeed - savedClockDateBlockPx).coerceAtLeast(0)

        // 普通无导航状态（顶部还是回家/公司/收藏按钮）：记住音乐区自然高度，作为之后压缩的上限基准
        // 非“我的音乐”卡片结构不同，不能把它的自然高度当成“我的音乐”的自然高度缓存。
        val normal = navInfoH == 0 && lightH == 0
        val externalAudio = ::musicHost.isInitialized && musicHost.isExternalAudioSource()
        // 刚切回我的音乐时 panel.height 可能仍是外部音源卡片高度，不能照搬缓存。
        val justReturnedFromExternal = rightPanelLastExternalAudio && !externalAudio
        if (normal && !rightPanelAdaptiveActive && !externalAudio && !justReturnedFromExternal) {
            val lp = panel.layoutParams
            if (lp.height == ViewGroup.LayoutParams.WRAP_CONTENT && panel.height > 0) {
                preferredMusicHeightPx = panel.height
            }
        }
        val minMusic = if (::musicHost.isInitialized) musicHost.minHeightPx() else dpPx(48)
        // 外部音源卡片在启动时可能被初始 48dp 高度带入布局，不能把这个高度当自然高度基准；
        // 有缓存用缓存，没有缓存给足高度让卡片按完整文字+三按钮布局展示。
        val preferred = if (externalAudio) {
            preferredMusicHeightPx.takeIf { it > 0 } ?: dpPx(280)
        } else {
            preferredMusicHeightPx.takeIf { it > 0 }
                ?: if (justReturnedFromExternal) dpPx(280) else panel.height.takeIf { it > 0 }
                ?: dpPx(280)
        }

        val availableFull = ch - topH - lightH - clockMargin - musicMargin - clockFullNeed
        val availableReduced = ch - topH - lightH - clockMargin - musicMargin - clockReducedNeed
        var hideDate = false
        var available = availableFull
        if (available < minMusic && savedClockDateBlockPx > 0 && availableReduced > available) {
            hideDate = true
            available = availableReduced
        }
        // 中途可能因时钟/导航重新布局，若日期不是本次强制隐藏则恢复
        if (dateView != null) {
            val want = if (hideDate) View.GONE else View.VISIBLE
            if (dateView.visibility != want) dateView.visibility = want
            clockDateForcedHidden = hideDate
        }
        var collapseClockWeight = false
        if (available < minMusic) {
            collapseClockWeight = true
            val clockNeed = if (hideDate) clockReducedNeed else clockFullNeed
            available = (ch - topH - lightH - clockMargin - musicMargin - clockNeed).coerceAtLeast(0)
        }
        val clp = clockArea.layoutParams as? LinearLayout.LayoutParams
        if (clp != null) {
            val wantWeight = if (collapseClockWeight) 0f else 1f
            val wantHeight = if (collapseClockWeight) ViewGroup.LayoutParams.WRAP_CONTENT else 0
            if (clp.weight != wantWeight || clp.height != wantHeight) {
                clp.weight = wantWeight
                clp.height = wantHeight
                clockArea.layoutParams = clp
            }
        }

        val constrained = available < preferred
        val targetHeight = if (constrained) available.coerceAtLeast(minMusic) else ViewGroup.LayoutParams.WRAP_CONTENT
        val panelLp = panel.layoutParams
        if (panelLp.height != targetHeight) {
            panelLp.height = targetHeight
            panel.layoutParams = panelLp
        }
        val effectiveHeight = if (constrained) targetHeight else preferred
        if (::musicHost.isInitialized) {
            musicHost.applyAvailableHeight(effectiveHeight)
        }
        rightPanelAdaptiveActive = constrained
        rightPanelLastExternalAudio = externalAudio
    }

    /** 有有效封面时始终铺满整个右侧面板（不随导航/压缩状态切换，保持一致） */
    private fun updateRightPanelCoverVisibility() {
        val iv = desktopRightPanelCover ?: return
        iv.visibility = if (rightPanelCoverBitmap != null) View.VISIBLE else View.GONE
    }

    /** 右侧面板背景/音乐区样式：全区域封面模式下面板加半透明遮罩；音乐区始终透明融入面板 */
    private fun updateRightPanelBackground() {
        val rp = desktopRightPanel ?: return
        val p = UiTheme.palette(this)
        val dark = UiTheme.isDark(this)
        val edge = UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE
        val fullCover = rightPanelCoverBitmap != null
        val weatherBg = rightPanelWeatherBg?.visibility == View.VISIBLE
        val panelColor = when {
            fullCover -> {
                val alpha = if (dark) 0xB8 else 0xA8
                (p.panelBg and 0x00FFFFFF) or (alpha shl 24)
            }
            // 显示原厂天气背景时减薄面板遮罩，别把背景图压没了
            weatherBg -> (p.panelBg and 0x00FFFFFF) or (0x33 shl 24)
            else -> p.panelBg
        }
        desktopRightPanelContent?.background = GradientDrawable().apply {
            setColor(panelColor)
            cornerRadius = if (edge) 0f else 24 * resources.displayMetrics.density
            setStroke(1, p.divider)
        }
        (desktopMusicPanel ?: rp.findViewById<MaterialCardView>(R.id.musicPanel))?.let { mp ->
            // 音乐区始终透明融入右侧面板：不绘制独立背景、圆角、描边和阴影
            mp.radius = 0f
            mp.strokeWidth = 0
            mp.setCardBackgroundColor(Color.TRANSPARENT)
            mp.cardElevation = 0f
        }
        rp.invalidateOutline()
    }

    private fun setupMusic() {
        // Activity 可能被系统重建（stateNotNeeded）后再次 onCreate：先销毁旧实例，
        // 避免新旧两个 MusicHost 并存（旧实例的自动恢复不受新实例 userPaused 约束 → 暂停后自动播放）
        if (::musicHost.isInitialized) {
            musicHost.onDestroy()
        }
        musicHost = MusicHost(this, desktopMusicContainer!!)
        musicHost.autoLaunchPauseChecker = { shouldPauseAutoLaunch() }
        // 封面统一交给右侧面板全区域 ImageView（centerCrop）绘制，音乐容器自身不再铺封面
        musicHost.setExternalCoverMode(true)
        musicHost.onCoverChanged = { bmp ->
            rightPanelCoverBitmap = bmp
            desktopRightPanelCover?.setImageBitmap(bmp)
            updateRightPanelCoverVisibility()
            updateRightPanelBackground()
        }
        musicHost.onHideFloat = { mapHost.closeFloat(); musicHost.setMusicFloatVisible(false) }
        musicHost.onShowFloat = {
            if (binding.viewPager.currentItem == 1) {
                mapHost.showFloat()
                syncMusicFloat()
            }
        }
        musicHost.floatBoundsProvider = {
            if (::mapHost.isInitialized) mapHost.floatBounds() else null
        }
        // 悬浮歌词底部避让：负一屏底栏 / 系统 Dock；系统 Dock 隐藏时首页可到屏幕最低点
        musicHost.lyricBottomLimitProvider = { lyricBottomLimitPx() }
        // 音乐浮窗几何：桌面音乐面板的屏幕边界（供"音乐悬浮显示"广播使用）
        musicHost.musicPanelBoundsProvider = { rightPanelBounds() }
        musicHost.onExternalAudioSource = {
            if (::videoHost.isInitialized) videoHost.pauseForExternalAudio()
        }
        // 负一屏横条音乐区：同步歌名/歌手/封面/播放状态
        musicHost.onMinusMusic = { title, artist, cover, playing ->
            // 没有会话时不显示任何提示文案（"点击打开音乐"这种占位文案太难看了），
            // 点击行为仍由 minusMusicArea 的点击监听保留
            minusSong?.text = title
            minusArtist?.text = artist
            // 歌名/歌手必须完整显示（不能省略）：字数多时自动降字号，把宽度让给文字而不是截断，
            // 空间不足的部分由右侧进度条收缩来承担。
            minusSong?.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, songTextSizeSp(title))
            minusArtist?.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, artistTextSizeSp(artist))
            // 音乐 App 没启动 / 没有会话：时间+进度条整块不显示
            minusProgressArea?.visibility = if (title.isNotEmpty()) View.VISIBLE else View.GONE
            if (cover != null) {
                minusCover?.setImageBitmap(cover)
                minusCover?.visibility = View.VISIBLE
            } else {
                minusCover?.setImageDrawable(null)
                minusCover?.visibility = View.GONE
            }
            minusBtnPlay?.setImageResource(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            )
            // 切歌/暂停后立即刷新进度，不等下一次每秒轮询
            updateMinusProgress()
        }
        // 负一屏横条歌词：当前行（下一行并入）
        musicHost.start()
        // 初始页面可能早于 setupMusic：补一次歌词层可见状态，确保启动即开始歌词刷新/悬浮歌词
        musicHost.setFloatAreaVisible(
            binding.viewPager.currentItem == 0 || binding.viewPager.currentItem == 1
        )
        // 桌面启动后按配置自动启动绑定音乐并返回桌面（静态标记去重，Activity 重建不重复）
        musicHost.setCarPlaySuppressed(carPlayLinkedState)
        musicHost.autoLaunchIfEnabled()
    }

    /**
     * 页面静止在桌面页时，统一恢复悬浮地图 / 分割条 / 缩放手柄。
     * 正常滑页由 SCROLL_STATE_IDLE 触发；无动画跳页（setCurrentItem(x,false)）不会产生
     * 滚动状态变化，需要调用方主动补一次（如打开视频后跳回桌面）。
     */
    private fun restoreDesktopFloatAndDivider() {
        if (isDestroyed || isFinishing) return
        if (onboardingDialog?.isShowing == true) return
        if (binding.viewPager.currentItem != 1 || !::mapHost.isInitialized) return
        // 语音助手窗口期间保持隐藏，语音结束后由 onVoiceAssistChanged 统一恢复
        if (mapHost.isSuspendedForVoice()) return
        // 左右转向盲区期间保持相机布局（右侧 1/3 地图、无分割条/音乐浮窗）
        if (isCameraOverlayActive()) return
        // 清掉 onResume 的挂起标记（本方法已在页面静止后执行）
        pendingDesktopFloatRestore = false
        // 先显示分割条（alpha=1 + 定位），再恢复浮窗并按新几何刷新
        mapHost.setDividerVisible(true)
        // closeFloat 已置隐藏态，这里恢复显示
        mapHost.resumeFloat()
        mapHost.refreshFloat()
        // 动画期间不刷竖条，静止后一次性落位
        mapHost.refreshDivider()
        // 手柄在过渡中可能未定位（target 未挂载），此处重新落位
        showSwapHandles()
    }

    private fun setupVideo() {
        videoHost = com.nui.launcher.video.VideoHost(this, desktopVideoOverlay!!)
        videoPipContainer = binding.videoPipContainer
        videoPipWindow = binding.videoPipWindow
        // 画中画小窗"回到桌面"按钮：切回桌面页恢复大窗
        videoHost.onPipHome = { binding.viewPager.setCurrentItem(1, true) }
        videoHost.onClose = {
            // 关闭视频：恢复内容层（导航/时钟/音乐区）、解除音乐挂起、退出画中画
            videoPipActive = false
            videoPipContainer?.visibility = View.GONE
            resetPipWindowSize()
            videoHost.setPipMode(false)
            desktopVideoOverlay?.visibility = View.GONE
            desktopRightPanelContent?.visibility = View.VISIBLE
            if (::musicHost.isInitialized) {
                musicHost.uiSuspended = false
                musicHost.resumeAfterVideo()
                musicHost.refresh()
            }
            // 视频窗口已消失：重新武装闲置自动进负一屏计时
            setupAutoMinusTimer()
        }
        // 桌面页双击视频画面 → 全屏；全屏里再双击回到原来的状态（由全屏页处理）
        val videoDoubleTap = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true

            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                if (videoHost.isActive() && !videoPipActive) videoHost.fullscreen()
                return true
            }
        })
        // 控制器（进度条/按钮）会先消费事件；落到空白画面上的触摸才交给 GestureDetector
        desktopVideoOverlay?.setOnTouchListener { _, ev ->
            videoDoubleTap.onTouchEvent(ev)
            true
        }
    }

    /** 打开视频：切到桌面页、挂起音乐、隐藏内容层、显示视频覆盖层（占据整个右侧面板）。 */
    private fun openVideo(path: String) {
        // 视频窗口在桌面页（ViewPager2 index=1）：从应用列表页选完视频回来时先切回桌面，
        // 否则用户停留在应用列表，看不出视频已经开始播放。
        if (binding.viewPager.currentItem != 1) {
            binding.viewPager.setCurrentItem(1, false)
            // 无动画跳页不触发 SCROLL_STATE_IDLE：悬浮地图/分割条需在此补一次恢复
            binding.viewPager.postDelayed({
                if (!isDestroyed && !isFinishing) restoreDesktopFloatAndDivider()
            }, 120)
        }
        // 若之前视频在画中画小窗（切离桌面页播放中又选了新视频），先退出小窗回到桌面
        if (videoPipActive) exitVideoPip()
        if (::musicHost.isInitialized) {
            musicHost.uiSuspended = true
            musicHost.pauseForVideo()
        }
        desktopRightPanelContent?.visibility = View.GONE
        desktopVideoOverlay?.visibility = View.VISIBLE
        if (::videoHost.isInitialized) {
            // 桌面页若被回收重建，这里挂到当前容器；稍后 bindDesktop 还会再校正一次
            desktopVideoOverlay?.let { videoHost.attach(it) }
            videoHost.open(path)
        }
        applyVideoWindowRadius()
        // 视频窗口激活：取消尚未触发的闲置自动进负一屏计时（打开后 isActive()=true，
        // 该调用会清掉回调并提前返回）
        setupAutoMinusTimer()
    }

    /** 切离桌面页：视频迁移到全局小窗继续播放（画中画），不暂停。 */
    private fun enterVideoPip() {
        if (videoPipActive) return
        val win = videoPipWindow ?: return
        videoPipActive = true
        videoHost.setPipMode(true)
        videoHost.attach(win)
        installPipDrag()
        videoPipContainer?.visibility = View.VISIBLE
        // 不暂停：attach 触发 surface 重建，onSurfaceTextureAvailable 依 wantPlaying 自动续播；
        // resumePlayback 兜底处理 surface 未就绪/已就绪两种情况。
        videoHost.resumePlayback()
    }

    /**
     * 画中画小窗手势：按住画面拖动换位（限制在屏幕内，留 8dp 边距）；
     * 轻点切换控制按钮层；双击在「小窗」与「半屏」之间切换大小。
     * 关闭按钮是子 View，不受影响。
     */
    private fun installPipDrag() {
        val win = videoPipWindow ?: return
        val root = win.findViewById<View>(R.id.videoRoot) ?: return
        if (root.tag != null) return
        root.tag = "pipDrag"
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val margin = (8 * resources.displayMetrics.density).toInt()
        var downX = 0f
        var downY = 0f
        var startTx = 0f
        var startTy = 0f
        var moved = false
        // 单击/双击交给 GestureDetector 判定：单击延迟到双击超时后才确认，双击不会误触发单击
        val detector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true

            override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                videoHost.togglePipControls()
                return true
            }

            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                togglePipSize()
                return true
            }
        })
        root.setOnTouchListener { _, ev ->
            // 只有小窗模式接管手势；回到桌面大窗后把事件交还控制层
            if (!videoPipActive) return@setOnTouchListener false
            detector.onTouchEvent(ev)
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    onUserActive()
                    downX = ev.rawX
                    downY = ev.rawY
                    startTx = win.translationX
                    startTy = win.translationY
                    moved = false
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!moved && (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop)) moved = true
                    if (moved) {
                        val cw = videoPipContainer?.width ?: 0
                        val ch = videoPipContainer?.height ?: 0
                        if (cw > 0 && ch > 0) {
                            // translation 以布局位置（win.left/top）为基准换算，并夹在容器内
                            val minTx = margin - win.left.toFloat()
                            val maxTx = (cw - win.width - margin - win.left).toFloat()
                            val minTy = margin - win.top.toFloat()
                            val maxTy = (ch - win.height - margin - win.top).toFloat()
                            win.translationX = (startTx + dx).coerceIn(minTx, maxTx.coerceAtLeast(minTx))
                            win.translationY = (startTy + dy).coerceIn(minTy, maxTy.coerceAtLeast(minTy))
                        }
                    }
                    true
                }
                else -> true
            }
        }
    }

    /** 双击切换小窗大小：小窗 320×180dp，大窗取屏幕一半（仍是 16:9）。 */
    private fun togglePipSize() {
        val win = videoPipWindow ?: return
        val cw = videoPipContainer?.width ?: 0
        val ch = videoPipContainer?.height ?: 0
        if (cw <= 0 || ch <= 0) return
        pipWindowLarge = !pipWindowLarge
        val lp = win.layoutParams
        if (pipWindowLarge) {
            lp.width = cw / 2
            lp.height = ch / 2
        } else {
            val d = resources.displayMetrics.density
            lp.width = (320 * d).toInt()
            lp.height = (180 * d).toInt()
        }
        win.layoutParams = lp
        // 尺寸变化会改变布局位置，重新夹紧，避免放大后越界
        win.post { clampPipPosition() }
    }

    /** 把当前位移夹回容器内（尺寸变化后调用）。 */
    private fun clampPipPosition() {
        val win = videoPipWindow ?: return
        val cw = videoPipContainer?.width ?: return
        val ch = videoPipContainer?.height ?: return
        val margin = (8 * resources.displayMetrics.density).toInt()
        val minTx = margin - win.left.toFloat()
        val maxTx = (cw - win.width - margin - win.left).toFloat().coerceAtLeast(minTx)
        val minTy = margin - win.top.toFloat()
        val maxTy = (ch - win.height - margin - win.top).toFloat().coerceAtLeast(minTy)
        win.translationX = win.translationX.coerceIn(minTx, maxTx)
        win.translationY = win.translationY.coerceIn(minTy, maxTy)
    }

    /** 退出画中画时恢复默认小窗尺寸，下次进入从「小」开始。 */
    private fun resetPipWindowSize() {
        if (!pipWindowLarge) return
        pipWindowLarge = false
        val win = videoPipWindow ?: return
        val d = resources.displayMetrics.density
        val lp = win.layoutParams
        lp.width = (320 * d).toInt()
        lp.height = (180 * d).toInt()
        win.layoutParams = lp
        win.post { clampPipPosition() }
    }

    /** 回到桌面页：视频从小窗迁回右侧面板恢复大窗。 */
    private fun exitVideoPip() {
        if (!videoPipActive) return
        videoPipActive = false
        videoPipContainer?.visibility = View.GONE
        // 不重置尺寸：本次播放期间切页往返，小窗保持用户双击选的大小；仅关闭视频时恢复默认
        videoHost.setPipMode(false)
        val overlay = desktopVideoOverlay
        if (overlay != null) {
            videoHost.attach(overlay)
            overlay.visibility = View.VISIBLE
            desktopRightPanelContent?.visibility = View.GONE
            overlay.post { applyVideoWindowRadius() }
        }
        // overlay 为 null（桌面页尚未重建）时，bindDesktop 的 attach 分支会兜底迁回
        videoHost.resumePlayback()
    }

    /**
     * 视频悬浮窗圆角跟随 Dock 形态：悬浮 24dp（与音乐卡片/右侧面板统一），贴边时矩形。
     * bg_video_window 是 GradientDrawable，改 cornerRadius 会同步更新 clipToOutline 的轮廓，
     * TextureView 画面也会被裁成对应圆角。
     */
    private fun applyVideoWindowRadius() {
        val edge = UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE
        val radius = if (edge) 0f else 24 * resources.displayMetrics.density
        val root = desktopVideoOverlay?.findViewById<View>(R.id.videoRoot) ?: return
        (root.background as? GradientDrawable)?.cornerRadius = radius
    }

    private fun setupWallpaper() {
        wallpaper = WallpaperController(this, binding.root)
        wallpaper.applyOnStart()
        wallpaper.onHideFloat = { mapHost.closeFloat() }
        wallpaper.onShowFloat = { if (binding.viewPager.currentItem == 1) mapHost.showFloat() }
        // 负一屏壁纸选完图片/视频后重新应用，并刷新设置面板状态
        wallpaper.onMinusWallpaperChanged = {
            applyMinusWallpaper()
            settingsDialog?.refreshWallpaper()
        }
        // 负一屏 ViewHolder 在 wallpaper 初始化前就被 ViewPager2 预加载绑定，
        // 当时 applyMinusWallpaper 因 lateinit 未就绪直接 return，这里 wallpaper 就绪后补应用一次
        applyMinusWallpaper()
        applyMinusTheme()
    }

    private fun loadAppGrid(force: Boolean = false) {
        // force：安装/卸载后必须重扫。普通调用仍走「已加载就跳过」的缓存，避免切页重复扫包。
        if (appGridLoaded && !force) return
        appGridLoaded = true

        // 每页行数：按当前 DPI 与图标尺寸精确计算，保证每行图标+名称完整显示。
        // 行高 = item 上下 padding(12dp*2) + 图标(72dp*scale) + 标签区(8dp marginTop + 14sp 文字≈17dp + 上下 padding 4dp)，
        // 可用高 = ViewPager2 实际高度 - 网格上下 padding(32dp + 动态底部)。宁可少放一行也不允许文字被裁掉。
        val density = resources.displayMetrics.density
        // ViewPager2 内容区高度 = 物理屏高 - 状态栏(显示时) - 导航栏(显示时)。
        // 不用 root.height 或 viewPager.height——窗口 flag 切换(沉浸/非沉浸)后这两个值异步更新，
        // 切页瞬间拿到旧值会导致应用网格行数/行高算错、最后一行被裁。
        // 物理屏高和系统栏高度都是确定性常量，立即可用。
        val statusBarId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarH = if (UiTheme.showStatusBar(this) && statusBarId > 0)
            resources.getDimensionPixelSize(statusBarId) else 0
        val navBarH = if (effectiveShowDock()) getNavBarHeight() else 0
        val vpH = realScreenHeight() - statusBarH - navBarH
        // 高度未变则跳过重算（避免每次切到应用列表都刷新 RecyclerView 导致卡顿）
        // force 时例外：安装/卸载后必须重扫，否则列表里会一直留着已卸载的应用
        if (!force && vpH == lastAppGridVpH) return
        lastAppGridVpH = vpH
        val screenHdp = vpH / density
        val iconScale = UiTheme.appIconScale(this)
        val gridPadTop = 32f    // 应用页容器 paddingTop（onCreateViewHolder）
        val gridPadBottom = appGridBottomPadDp() // 应用网格底部内边距（系统 Dock 隐藏时给指示器留空）
        val itemPad = 24f       // item_app_grid.xml item 上下 padding 12dp*2
        val iconSizeDp = UiTheme.DEFAULT_APP_ICON_DP * iconScale
        val labelH = 29f        // 8dp marginTop + 14sp 文字(≈17dp) + 文字上下 padding 4dp
        val itemH = itemPad + iconSizeDp + labelH
        val availH = screenHdp - gridPadTop - gridPadBottom
        // 屏幕可容纳的最大行数：够几行算几行，最少 1 行。
        // 不强制最少 2 行——导航栏很高时可用高度不足 2 行 item 高度，
        // 强制 2 行会导致行高 < item 内容高度，文字被裁。
        val maxRows = (availH / itemH).toInt().coerceAtLeast(1)

        Thread {
            val pm = packageManager
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(main, 0)
            val hidden = HiddenApps.hiddenSet(this)
            val apps = resolved.mapNotNull { ri ->
                val pkg = ri.activityInfo.packageName
                // 隐藏的应用 + NUI 自身（桌面启动器不显示自己）都跳过；
                // 空调面板由下面单独注入一个「空调」入口，避免同一个应用出现两个图标
                if (pkg in hidden || pkg == packageName) return@mapNotNull null
                if (pkg == com.nui.launcher.climate.ClimateHost.PKG) return@mapNotNull null
                val label = ri.loadLabel(pm).toString()
                val hasIcon = IconUtils.hasCustomIcon(pm, ri)
                AppModel(
                    label = label,
                    packageName = pkg,
                    // icon 不在此处加载：AppListAdapter 按需加载（仅显示页加载，LruCache 缓存）
                    hasIcon = hasIcon,
                    launchIntent = pm.getLaunchIntentForPackage(pkg)
                        ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                        ?: Intent(Intent.ACTION_MAIN).setPackage(pkg),
                )
            }.sortedWith(
                // 有自定义图标的应用优先（排前面的页），无图标（系统默认图标）靠后；组内按名称
                compareByDescending<AppModel> { it.hasIcon }.thenBy { it.label.lowercase() }
            )
            val settingsEntry = AppModel(
                label = getString(R.string.desktop_settings),
                packageName = packageName,
                icon = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_settings_ios)!!,
                launchIntent = Intent(),
                onClick = { openDesktopSettings() },
            )
            // 内置视频播放器虚拟条目：与 NUI 同包名会被自包过滤，需像「桌面设置」一样手动注入
            val videoEntry = com.nui.launcher.video.VideoShortcut.model(this)
            // 油耗分析虚拟条目：同包名会被自包过滤，与内置视频一样显式注入
            val fuelEntry = com.nui.launcher.fuel.FuelShortcut.model(this)
            // 空调面板是系统应用、没有 LAUNCHER 入口，装了才注入一个「空调」图标
            val climateEntry = if (com.nui.launcher.climate.ClimateHost.isInstalled(this)) {
                com.nui.launcher.climate.ClimateHost.model(this)
            } else null
            val allApps = listOfNotNull(settingsEntry, videoEntry, fuelEntry, climateEntry) + apps
            // 实际行数 = min(屏幕可容纳最大行数, 应用所需行数)：应用不足整屏时均分可用高度，
            // 不留空行（18 个应用按 3 行均分，而不是算 4 行留空一整行）
            val needRows = maxOf(1, (allApps.size + 5) / 6)
            val rows = minOf(maxRows, needRows)
            val perPage = 6 * rows
            // 固定行高：均分可用高度撑满整屏（最后一行贴底不悬空），item 内容垂直居中
            val rowHeightDp = availH / rows
            android.util.Log.d("NUI.AppGrid", "分页网格: rows=$rows perPage=$perPage availH=$availH itemH=$itemH rowH=$rowHeightDp")
            val pages = allApps.chunked(perPage)
            android.util.Log.d("NUI.AppGrid", "应用总数=${allApps.size} 页数=${pages.size}")
            runOnUiThread {
                // 增量更新应用页：stable ids 保证桌面页 ViewHolder 复用（mapHost 引用不失效），
                // 只插入/删除/重绑应用页，绝不重建整个 adapter
                val pa = binding.viewPager.adapter as? PagerAdapter ?: return@runOnUiThread
                val oldAppCount = pa.appPages.size
                pa.appPages = pages
                pa.appRowHeightDp = rowHeightDp
                when {
                    oldAppCount < pages.size ->
                        pa.notifyItemRangeInserted(2 + oldAppCount, pages.size - oldAppCount)
                    oldAppCount > pages.size ->
                        pa.notifyItemRangeRemoved(2 + pages.size, oldAppCount - pages.size)
                }
                if (minOf(oldAppCount, pages.size) > 0) {
                    pa.notifyItemRangeChanged(2, minOf(oldAppCount, pages.size))
                }
                // 卸载后页数变少、当前正停在已消失的应用页：退回桌面页，避免 ViewPager 停在空页
                if (binding.viewPager.currentItem >= 2 + pages.size) {
                    binding.viewPager.setCurrentItem(1, false)
                }
                setupPageIndicator(2 + pages.size)
            }
        }.start()
    }

    /** 长按应用网格中的应用：卸载 / 隐藏（单个，需确认）/ 多选（批量隐藏入口）；设置入口不响应长按 */
    private fun showAppMenu(app: AppModel) {
        val items = arrayOf(
            getString(R.string.uninstall),
            getString(R.string.hide_app),
            getString(R.string.multi_select_entry),
        )
        android.app.AlertDialog.Builder(this)
            .setTitle(app.label)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> confirmUninstall(app)
                    1 -> confirmHide(app)
                    2 -> enterMultiSelect(app)
                }
            }
            .show()
    }

    private fun confirmUninstall(app: AppModel) {
        // 系统应用不可卸载，直接提示，避免 ACTION_DELETE 无反应造成"卸载无效"
        val isSystem = runCatching {
            packageManager.getApplicationInfo(app.packageName, 0).flags and
                android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
        }.getOrDefault(false)
        if (isSystem) {
            NuiToast.show(this, getString(R.string.cannot_uninstall_system_app), Toast.LENGTH_SHORT)
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.uninstall_confirm_title, app.label))
            .setMessage(R.string.uninstall_confirm_msg)
            .setPositiveButton(R.string.uninstall) { _, _ ->
                val uri = android.net.Uri.parse("package:${app.packageName}")
                val i = Intent(Intent.ACTION_DELETE, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { startActivity(i) }
                // 从系统卸载页返回后 onResume 重载网格，卸载掉的应用从列表消失
                pendingReloadOnResume = true
            }
            .setNegativeButton(R.string.back, null)
            .show()
    }

    private fun confirmHide(app: AppModel) {
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.hide_confirm_title, app.label))
            .setMessage(R.string.hide_confirm_msg)
            .setPositiveButton(R.string.hide_app) { _, _ ->
                HiddenApps.hide(this, app.packageName)
                NuiToast.show(this, getString(R.string.hide_done, app.label), Toast.LENGTH_SHORT)
                // 重新加载应用网格（隐藏项消失），保留"桌面设置"入口
                appGridLoaded = false
                // 应用页 ViewHolder 复用，无需 clear（loadAppGrid 增量更新时会重新 bind）
                loadAppGrid()
            }
            .setNegativeButton(R.string.back, null)
            .show()
    }

    private fun dpPx(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 多选操作条"隐藏(N)"按钮圆角底：可按=品牌橙，不可按=灰 */
    private fun multiHideBtnBg(enabled: Boolean) = GradientDrawable().apply {
        cornerRadius = dpPx(10).toFloat()
        setColor(if (enabled) 0xFFFF7043.toInt() else 0xFF7A7A7A.toInt())
    }

    /** 绑定应用网格多选顶部操作条：取消 / 已选 N 个 / 全选 / 隐藏(N) */
    private fun setupMultiSelectBar() {
        multiState.onChanged = { updateMultiSelectBar() }
        val ripple = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        binding.btnCancel.setBackgroundResource(ripple.resourceId)
        binding.btnSelectAll.setBackgroundResource(ripple.resourceId)
        binding.btnSelectPage.setBackgroundResource(ripple.resourceId)
        binding.btnCancel.setOnClickListener { exitMultiSelect() }
        binding.btnSelectAll.setOnClickListener {
            val selectable = selectableApps()
            if (multiState.isAllSelected(selectable.size)) multiState.clearSelection()
            else multiState.selectAll(selectable.map { it.packageName })
            appPageAdapters.values.forEach { it.refreshMultiSelect() }
        }
        binding.btnSelectPage.setOnClickListener {
            multiState.applyPageSelection(currentPageSelectable().map { it.packageName })
            appPageAdapters.values.forEach { it.refreshMultiSelect() }
        }
        binding.btnHideSelected.setOnClickListener { confirmHideSelected() }
        updateMultiSelectBar()
    }

    /** 当前应用网格中可被勾选/隐藏的应用（排除"桌面设置"等 onClick 非空的内置入口） */
    private fun selectableApps(): List<AppModel> =
        (binding.viewPager.adapter as? PagerAdapter)?.appPages
            ?.flatten()
            ?.filter { it.onClick == null }
            ?: emptyList()

    /** 当前所在应用页（负一屏=0/桌面=1，故应用页从 2 起，减 2）内可被勾选/隐藏的应用，用于"本页全选" */
    private fun currentPageSelectable(): List<AppModel> {
        val pa = binding.viewPager.adapter as? PagerAdapter ?: return emptyList()
        val idx = binding.viewPager.currentItem - 2
        if (idx < 0 || idx >= pa.appPages.size) return emptyList()
        return pa.appPages[idx].filter { it.onClick == null }
    }

    /** 长按应用进入多选：预先勾选被按的应用，顶部显示操作条，网格整体下移让出操作条 */
    private fun enterMultiSelect(initial: AppModel) {
        multiState.enter(initial.packageName)
        binding.multiBar.visibility = View.VISIBLE
        appPageAdapters.values.forEach { it.refreshMultiSelect() }
        updateMultiSelectBar()
        // 网格顶部让出操作条：给应用页"容器"加顶部 padding（容器是 FrameLayout，setPadding 会
        // 重新布局 MATCH_PARENT 的网格 rv，必定带动整页下移；直接改 rv.paddingTop 在固定行高
        // 撑满的 GridLayoutManager 上实测不重排、不生效）。容器原始上 padding=32dp。
        val extra = dpPx(72)
        appPageViews.values.forEach { rv ->
            (rv.parent as? View)?.let { c ->
                c.setPadding(c.paddingLeft, dpPx(32) + extra, c.paddingRight, dpPx(48))
            }
        }
    }

    private fun exitMultiSelect() {
        multiState.exit()
        binding.multiBar.visibility = View.GONE
        // 还原应用页容器上 padding（32dp）
        appPageViews.values.forEach { rv ->
            (rv.parent as? View)?.let { c ->
                c.setPadding(c.paddingLeft, dpPx(32), c.paddingRight, dpPx(48))
            }
        }
        appPageAdapters.values.forEach { it.refreshMultiSelect() }
    }

    /** 同步多选操作条文案 / 按钮状态（勾选变化时由 [MultiSelectState.onChanged] 触发） */
    private fun updateMultiSelectBar() {
        val n = multiState.count()
        binding.multiTitle.text = getString(R.string.multi_selected_count, n)
        binding.btnHideSelected.text = getString(R.string.multi_hide_n, n)
        binding.btnHideSelected.isEnabled = n > 0
        binding.btnHideSelected.background = multiHideBtnBg(n > 0)
        binding.btnSelectAll.text = getString(
            if (multiState.isAllSelected(selectableApps().size)) R.string.multi_deselect_all
            else R.string.multi_select_all
        )
        val pagePkgs = currentPageSelectable().map { it.packageName }
        val pageAll = pagePkgs.isNotEmpty() && pagePkgs.all { it in multiState.selected }
        binding.btnSelectPage.text = getString(
            if (pageAll) R.string.multi_deselect_page else R.string.multi_select_page
        )
    }

    /** 批量隐藏确认：确认后一次性写入并重建网格 */
    private fun confirmHideSelected() {
        val pkgs = multiState.selected.toList()
        if (pkgs.isEmpty()) return
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.multi_hide_confirm_title, pkgs.size))
            .setMessage(R.string.multi_hide_confirm_msg)
            .setPositiveButton(R.string.hide_app) { _, _ ->
                HiddenApps.hideAll(this, pkgs)
                NuiToast.show(this, getString(R.string.multi_hide_done, pkgs.size), Toast.LENGTH_SHORT)
                exitMultiSelect()
                appGridLoaded = false
                // 应用页 ViewHolder 复用，无需 clear（loadAppGrid 增量更新时会重新 bind）
                loadAppGrid()
            }
            .setNegativeButton(R.string.back, null)
            .show()
    }

    /** 右侧面板（音乐栏）宽度随地图右缘动态变化：地图右移 → 音乐栏变窄，太窄则整个消失。
     *  音乐栏右缘固定贴右，左缘 = 地图右缘 + gap；地图可一直右移到音乐栏消失。 */
    private fun syncRightPanel() {
        val rp = desktopRightPanel ?: return
        val mp = desktopMapPanel ?: return
        val density = resources.displayMetrics.density
        val sw = resources.displayMetrics.widthPixels
        val rightMargin = (8 * density).toInt()
        val gap = (12 * density).toInt()
        val minPanel = (180 * density).toInt()          // 音乐栏最小宽度，低于则整体消失
        val availableRight = sw - rightMargin
        // 地图右缘上限：铺满时 = 屏幕宽 - 12dp（MapHost.mapRightLimit），
        // 大于 availableRight（音乐栏贴边）——铺满时音乐栏已隐藏，地图用足右侧空间
        //（旧逻辑钳在 availableRight，浮窗右缘与屏幕右缘之间留 12px 空隙没用上）
        val mapRightCap = if (::mapHost.isInitialized) mapHost.mapRightLimit() else availableRight
        // 地图右缘（相对 Page0，全屏坐标系）。
        // 用 mlp.width 而非 mp.width：拖动时 applyGeometry 刚改了 layoutParams，
        // 但 layout 尚未执行、mp.width 还是旧值，会导致音乐栏宽度滞后、要切页才刷新。
        val mlp = mp.layoutParams as FrameLayout.LayoutParams
        val mapLeft = mlp.leftMargin
        val mapRight = mapLeft + mlp.width
        val swappedMode = ::mapHost.isInitialized && mapHost.swapped
        val geoReady = !::mapHost.isInitialized || mapHost.geometryLoaded

        if (swappedMode) {
            // ===== 互换模式：音乐栏在左，地图在右 =====
            // 面板左缘贴 dock 右侧 + 12dp：与正常模式地图左缘（applyDockStyle 的 dockW+12）
            // 完全一致，保证首次启动与互换后的左侧间隙观感相同；不能压到 dock 栏。
            // 宽度 = mapLeft - gap - leftEdge
            val dockLeft = if (UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE) 0 else 8
            val leftEdge = ((dockLeft + 96 + 12) * density).toInt()
            val panelW = mapLeft - gap - leftEdge
            if (panelW < minPanel && geoReady) {
                // 音乐栏太窄：隐藏，地图自动扩展到左缘（不留空）
                rp.visibility = android.view.View.GONE
                val rightEdge = mapRight
                if (mapLeft > leftEdge + 2) {
                    mlp.leftMargin = leftEdge
                    mlp.width = rightEdge - leftEdge
                    mp.layoutParams = mlp
                }
                mp.post { mapHost?.refreshFloat() }
            } else {
                rp.visibility = android.view.View.VISIBLE
                val lp = rp.layoutParams as FrameLayout.LayoutParams
                // 面板贴左边：gravity 改为 top|start，leftMargin = leftEdge
                val wantGravity = Gravity.TOP or Gravity.START
                if (lp.gravity != wantGravity || lp.leftMargin != leftEdge) {
                    lp.gravity = wantGravity
                    lp.leftMargin = leftEdge
                    rp.layoutParams = lp
                }
                if (lp.width != panelW) {
                    lp.width = panelW
                    rp.layoutParams = lp
                } else if (rp.width != panelW) {
                    // 快速拖动松手后最后一帧 requestLayout 可能被吞（同正常模式的补救）
                    rp.requestLayout()
                }
            }
            syncMusicFloat()
            return
        }
        // ===== 正常模式：地图在左，音乐栏在右 =====
        val panelW = availableRight - gap - mapRight
        // 地图几何尚未加载完成时，不隐藏音乐栏、不扩展地图，避免首次启动把默认位置冲掉
        if (panelW < minPanel && geoReady) {
            // 音乐栏太窄：隐藏，地图自动扩展到右缘（不留空）
            rp.visibility = android.view.View.GONE
            val targetW = mapRightCap - mapLeft
            if (mlp.width < targetW - 2) {
                mlp.width = targetW
                mp.layoutParams = mlp
            }
            // 音乐栏消失后刷新高德浮窗几何：布局可能尚未完成，post 确保取到最新 width
            // （否则浮窗比卡片窄，右边缘露出卡片深色背景）
            mp.post { mapHost?.refreshFloat() }
        } else {
            Log.d("NUI.SyncRight", "音乐栏可见，宽度=$panelW")
            rp.visibility = android.view.View.VISIBLE
            val lp = rp.layoutParams as FrameLayout.LayoutParams
            // 面板贴右边：gravity 恢复 top|end，leftMargin 归零（从互换模式回来时）
            val wantGravity = Gravity.TOP or Gravity.END
            if (lp.gravity != wantGravity || lp.leftMargin != 0) {
                lp.gravity = wantGravity
                lp.leftMargin = 0
                rp.layoutParams = lp
            }
            if (lp.width != panelW) {
                lp.width = panelW
                rp.layoutParams = lp
            } else if (rp.width != panelW) {
                // layoutParams 已是目标值但视图没落地：快速拖动松手后，最后一帧的
                // requestLayout 发生在布局回调里会被系统吞掉，而后续刷新因宽度相等
                // 走不到上面的写入分支、连 requestLayout 都不发 → 间隙永远停在中途帧。
                // 这里补发一次强制重新布局（切页/时间刷新恢复正常的等价物）。
                rp.requestLayout()
            }
        }
        // 音乐栏宽度/显隐变化后同步音乐浮窗几何（面板隐藏时会关闭浮窗）
        syncMusicFloat()
    }

    /** 有效的系统 Dock 显示状态：负一屏（position 0）强制隐藏系统 Dock（不管用户设置），
     *  其它页（桌面/应用列表）按用户设置。切页时由 onPageSelected 重新应用。 */
    private fun effectiveShowDock(): Boolean {
        // 调试：nui_debug_navbar_h>0 时模拟"显示系统 dock"开启，便于无系统栏设备复现
        val simNav = android.provider.Settings.Global.getInt(contentResolver, "nui_debug_navbar_h", 0)
        val showDock = if (simNav > 0) true else UiTheme.showSystemDock(this)
        return showDock && binding.viewPager.currentItem != 0
    }

    /** 悬浮歌词底边允许到达的最大屏幕 y 坐标（px）：
     *  - 负一屏(0)：负一屏底部横条 minusBar 顶部（避免重叠）；
     *  - 首页(1)且系统 Dock 显示：系统 Dock 顶部（realScreenHeight - 导航栏高度）；
     *  - 其余（首页且系统 Dock 隐藏）：屏幕底部，可自由拖到最低点。 */
    private fun lyricBottomLimitPx(): Int {
        val screenH = realScreenHeight()
        if (!::binding.isInitialized) return screenH
        if (binding.viewPager.currentItem == 0) {
            val bar = minusBar
            if (bar != null && bar.height > 0) {
                val loc = IntArray(2)
                bar.getLocationOnScreen(loc)
                if (loc[1] > 0 && loc[1] < screenH) return loc[1]
            }
            return screenH
        }
        if (binding.viewPager.currentItem == 1 && effectiveShowDock()) {
            return (screenH - getNavBarHeight()).coerceAtLeast(0)
        }
        return screenH
    }

    /** 按配置应用系统栏显隐（状态栏/导航栏）。
     *  API30+ 用 WindowInsetsController（应用退出回桌面后重设可靠，旧 systemUiVisibility 在
     *  Android 11+ 已废弃、切回前台后可能不生效）；低版本用 systemUiVisibility。 */
    private fun applySystemUi() {
        val showStatus = UiTheme.showStatusBar(this)
        val showDock = effectiveShowDock()
        if (Build.VERSION.SDK_INT >= 30) {
            val controller = window.insetsController ?: return
            if (showStatus) controller.show(android.view.WindowInsets.Type.statusBars())
            else controller.hide(android.view.WindowInsets.Type.statusBars())
            if (showDock) controller.show(android.view.WindowInsets.Type.navigationBars())
            else controller.hide(android.view.WindowInsets.Type.navigationBars())
            // 手势滑动可临时唤出（等同 IMMERSIVE_STICKY），避免边缘滑出后永久显示
            controller.systemBarsBehavior =
                android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            var vis = 0
            if (!showStatus) {
                vis = vis or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            }
            if (!showDock) {
                vis = vis or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            }
            window.decorView.systemUiVisibility = vis
        }
    }

    /**
     * 系统栏显隐：顶部状态栏与底部系统 Dock（导航栏）两个独立开关组合生效。
     * - 状态栏开：显示顶部状态栏，内容顶部自动让位；关：隐藏，内容延伸铺满顶部。
     * - 系统 Dock 开：显示底部导航栏/Dock（如车机空调快捷控制），内容底部自动让位；关：隐藏，内容延伸铺满底部。
     * - 两者默认均关闭 = 沉浸全屏。
     */
    private fun applySystemDock() {
        val showStatus = UiTheme.showStatusBar(this)
        val showDock = effectiveShowDock()
        if (showStatus) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        // 仅两者都隐藏（沉浸）时让窗口铺满整个屏幕；任一系统栏显示时取消，由系统 insets 自动让位
        if (!showStatus && !showDock) {
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        }

        applySystemUi()

        // 悬浮地图上下 inset：状态栏/导航栏显示时把地图高度限定在内容区，
        // 避免溢进系统栏（表现为上下紧贴、横条被导航栏盖住）。
        if (::mapHost.isInitialized) {
            mapHost.setVerticalInsets(
                getStatusBarHeight(),
                if (showDock) getNavBarHeight() else 0
            )
        }

        // 系统栏显示时显式让位：按状态栏/导航栏 inset 给根布局加 padding，
        // 使左侧 dock、页面、天气层等各窗口动态缩小上移，不遮挡系统 Dock。
        binding.root.setOnApplyWindowInsetsListener { v, insets ->
            val top = if (UiTheme.showStatusBar(this)) insets.getSystemWindowInsetTop() else 0
            // nui_debug_navbar_h 模拟导航栏高度（无系统栏设备调试用），优先于真实 inset
            val simNav = android.provider.Settings.Global.getInt(contentResolver, "nui_debug_navbar_h", 0)
            val bottom = if (effectiveShowDock()) {
                if (simNav > 0) simNav else insets.getSystemWindowInsetBottom()
            } else 0
            v.setPadding(0, top, 0, bottom)
            // 系统 Dock 显隐切换（含负一屏强制隐藏）：ViewPager2 高度变化 → 应用网格可用高度变化，
            // 更新 rv 底部内边距并重算行数/行高。
            // setPadding 触发的 layout 是异步的，单次 post 时 ViewPager2 高度可能还没更新，
            // 双重 post 确保 layout 完成后再重算，否则拿到旧的全屏高度导致最后一行被裁。
            val curDock = effectiveShowDock()
            val prevDock = lastSystemDock
            lastSystemDock = curDock
            if (prevDock == null || prevDock != curDock) {
                applyDockStyle()
                // padding 已同步设置，高度可直接计算，无需等 layout
                appGridLoaded = false
                loadAppGrid()
            }
            // 悬浮地图（高德浮窗）同步避让状态栏/导航栏：按内容区高度重算地图尺寸
            if (::mapHost.isInitialized) {
                mapHost.setVerticalInsets(
                    if (UiTheme.showStatusBar(this)) top else 0,
                    if (effectiveShowDock()) bottom else 0
                )
            }
            insets
        }
        // 模拟导航栏高度时（模拟器无真实导航栏，insets 回调可能不触发），
        // 直接同步设置 root padding：显示 Dock 时留出导航栏高度，隐藏时清除。
        val simNavNow = android.provider.Settings.Global.getInt(contentResolver, "nui_debug_navbar_h", 0)
        if (simNavNow > 0) {
            val bottomPad = if (effectiveShowDock()) simNavNow else 0
            val prevPad = binding.root.paddingBottom
            binding.root.setPadding(0, binding.root.paddingTop, 0, bottomPad)
            if (prevPad != bottomPad) {
                // padding 已同步设置，高度可直接计算，无需等 layout
                appGridLoaded = false
                loadAppGrid()
            }
        }
        binding.root.requestApplyInsets()
        // 系统 Dock 显隐变化后刷新高德浮窗几何（位置/边界可能已变）
        if (::mapHost.isInitialized) {
            mapHost.refreshFloat()
        }
        // 悬浮歌词避让系统 Dock：等 padding/insets 落地后重算位置
        binding.root.post {
            if (!isDestroyed && !isFinishing && ::musicHost.isInitialized) {
                musicHost.refreshLyricFloatPosition()
            }
        }
    }

    /** 系统导航栏高度（px，含手势条场景尽量取系统上报值）；获取失败返回 0 */
    private fun getNavBarHeight(): Int {
        // [调试] 模拟系统导航栏高度（px）：模拟器/无系统栏设备上验证 Dock 边界逻辑用。
        // 用法: adb shell settings put global nui_debug_navbar_h 120 （0=关闭模拟）
        val sim = android.provider.Settings.Global.getInt(
            contentResolver, "nui_debug_navbar_h", 0)
        if (sim > 0) return sim
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /** 状态栏高度（px）；状态栏未显示或获取失败返回 0 */
    private fun getStatusBarHeight(): Int {
        if (!UiTheme.showStatusBar(this)) return 0
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /** 物理屏幕高度（px，含系统栏区域）。
     *  displayMetrics.heightPixels 在非沉浸窗口下会扣掉系统栏，用它算地图底部边界
     *  会造成"有/无系统 Docker 栏"时边界不一致（双重扣减），故统一用真实物理尺寸。 */
    private fun realScreenHeight(): Int {
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager)
            .defaultDisplay.getRealMetrics(m)
        return m.heightPixels
    }

    /** 重新获得焦点时按配置重设系统栏显隐：
     *  启动系统应用期间其前台会显示系统栏（导航栏），应用退出回桌面后系统栏不会自动消失，
     *  必须在此重设隐藏标志。注意：应用自行退出（非 HOME 键）时，窗口恢复早期 SystemUI
     *  会忽略立即重设（HOME 时系统会主动重置导航栏所以看不出），需延迟到过渡结束后再设一次。
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applySystemUi()
            binding.root.requestApplyInsets()
            window.decorView.postDelayed({
                applySystemUi()
            }, 150)
            // 焦点回到桌面窗口（对话框已关闭）且仍在桌面页时，恢复分割条；转向盲区期间保持隐藏
            if (::mapHost.isInitialized && binding.viewPager.currentItem == 1 && !isCameraOverlayActive()) {
                mapHost.setDividerVisible(true)
            }
        } else {
            // 焦点被其它窗口抢走（对话框 / 系统弹窗 / 其它应用）：分割条是
            // TYPE_APPLICATION_OVERLAY，会悬浮在这些窗口之上（竖条压在对话框中间，
            // 难看且挡住点击），必须先隐藏。对话框关闭时上面的 hasFocus 分支会恢复。
            //（底部互换横条由 onDividerVisibilityChanged 联动隐藏，无需单独处理）
            if (::mapHost.isInitialized) mapHost.setDividerVisible(false)
            // 圆角遮罩同理：它也是 overlay，失焦（启动其他 App / 弹窗 / 系统界面）时必须摘掉，
            // 否则四角壁纸块会挂到别人的全屏界面上。
            if (::cornerMaskLayer.isInitialized) cornerMaskLayer.detach()
        }
        if (hasFocus && ::cornerMaskLayer.isInitialized) {
            binding.root.postDelayed({ if (!isDestroyed && !isFinishing) syncCornerMask() }, 300)
        }
    }

    // ===== 底部拖动手柄（灰色横条）：水平拖动超过阈值 → 地图与音乐栏左右互换位置 =====
    // 两个 overlay 小窗（各自 140dp×14dp），常驻显示、跟随分割条显隐（onDividerVisibilityChanged）。
    // 横条落在"窗口底边与屏幕底边之间的空隙"里，不遮挡窗口内容。

    private var swapHandleMap: View? = null
    private var swapHandlePanel: View? = null
    private var swapHandlesVisible = false
    /** 手柄拖动：本次拖动是否已触发过互换（防止一次拖动反复横跳） */
    private var swapDragTriggered = false

    private var swapHandleDownX = 0f
    private var swapHandleStartWinX = 0

    private val SWAP_HANDLE_TRIGGER_DP = 96
    /** 手柄窗口宽/高（dp）：高度压在窗口底部空隙里，故做得扁 */
    private val SWAP_HANDLE_W_DP = 140
    private val SWAP_HANDLE_H_DP = 14

    /** 物理屏幕高度（含系统栏区域），用于把横条定位到窗口底边与屏幕底边的空隙 */
    private val realScreenH: Int by lazy {
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(m)
        m.heightPixels
    }

    private fun dpSwap(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 创建手柄窗口内容：灰色胶囊横条（窗口内水平垂直居中） */
    private fun createSwapHandleContent(): View {
        val w = dpSwap(SWAP_HANDLE_W_DP)
        val h = dpSwap(SWAP_HANDLE_H_DP)
        return FrameLayout(this).apply {
            addView(View(this@MainActivity).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dpSwap(2).toFloat()
                    setColor(0xCCAAAAAA.toInt())   // 灰色横条
                }
            }, FrameLayout.LayoutParams(dpSwap(96), dpSwap(4)).apply {
                gravity = Gravity.CENTER
            })
            layoutParams = android.view.ViewGroup.LayoutParams(w, h)
        }
    }

    /** 显示/刷新两个窗口底部的拖动手柄（常驻）。分割条显示时由 onDividerVisibilityChanged 触发。 */
    fun showSwapHandles() {
        if (binding.viewPager.currentItem != 1 || !::mapHost.isInitialized) return
        if (!Settings.canDrawOverlays(this)) return

        val mp = desktopMapPanel ?: return
        positionSwapHandle(isMap = true, target = mp)
        val rp = desktopRightPanel
        if (rp != null && rp.visibility == android.view.View.VISIBLE && rp.width > 0) {
            positionSwapHandle(isMap = false, target = rp)
        } else {
            removeSwapHandle(isMap = false)
        }
        swapHandlesVisible = true
    }

    /** 刷新两个手柄位置（几何变化后调用）；手柄未显示时不动。 */
    private fun positionSwapHandles() {
        if (!swapHandlesVisible) return
        desktopMapPanel?.let { positionSwapHandle(isMap = true, target = it) }
        val rp = desktopRightPanel
        if (rp != null && rp.visibility == android.view.View.VISIBLE && rp.width > 0) {
            positionSwapHandle(isMap = false, target = rp)
        } else {
            removeSwapHandle(isMap = false)
        }
    }

    private fun positionSwapHandle(isMap: Boolean, target: View) {
        val handle = ensureSwapHandle(isMap)
        // 视图未挂载/无尺寸时定位无意义：手柄保持创建时的屏外位置，等页面稳定后由
        // onPageScrollStateChanged(IDLE) 的 showSwapHandles() 重新定位。
        if (!target.isAttachedToWindow || target.width <= 0) return
        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        val lp = handle.layoutParams as android.view.WindowManager.LayoutParams
        lp.x = loc[0] + target.width / 2 - lp.width / 2
        // 横条放进"窗口底边 ~ 内容区底边"的空隙。
        // 内容区底边取页面根布局（ViewPager 页）的实测屏幕底边：系统 Dock 显示时窗口被 resize，
        // 页面高度已让出系统栏，与地图内容区口径一致（MapHost.contentHeightPx 同样取父布局实测高度）。
        // 不能用 realScreenH - root.paddingBottom：Dock 显示时 FLAG_LAYOUT_NO_LIMITS 被取消，
        // 系统按 resize 让位、不再下发 inset，root.paddingBottom=0，横条会被算进系统 Dock 区域，
        // 在真机上被系统 Dock 窗口盖住而消失（本 bug 根因）。
        val pageRoot = target.parent as? View
        val contentBottom = if (pageRoot != null && pageRoot.height > 0) {
            val ploc = IntArray(2)
            pageRoot.getLocationOnScreen(ploc)
            ploc[1] + pageRoot.height
        } else {
            realScreenH - binding.root.paddingBottom
        }
        val winBottom = loc[1] + target.height
        val gapH = (contentBottom - winBottom).coerceAtLeast(0)
        lp.y = winBottom + (gapH - lp.height) / 2
        runCatching { windowManager.updateViewLayout(handle, lp) }
    }

    private fun ensureSwapHandle(isMap: Boolean): View {
        val existing = if (isMap) swapHandleMap else swapHandlePanel
        if (existing != null) return existing
        val handle = createSwapHandleContent()
        val lp = android.view.WindowManager.LayoutParams(
            dpSwap(SWAP_HANDLE_W_DP), dpSwap(SWAP_HANDLE_H_DP),
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") android.view.WindowManager.LayoutParams.TYPE_PHONE,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 创建时先移到屏幕外：定位前视图可能未挂载（翻页过渡），若用 (0,0) 会
            // 在左上角闪一条横条；定位成功后 updateViewLayout 会把它移到窗口底部。
            x = -10000; y = 0
        }
        handle.setOnTouchListener(swapHandleTouch)
        runCatching { windowManager.addView(handle, lp) }
        if (isMap) swapHandleMap = handle else swapHandlePanel = handle
        return handle
    }

    private val swapHandleTouch = View.OnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swapDragTriggered = false
                swapHandleDownX = e.rawX
                swapHandleStartWinX = (v.layoutParams as android.view.WindowManager.LayoutParams).x
                onUserActive()
                true
            }
            MotionEvent.ACTION_MOVE -> {
                onUserActive()
                val lp = v.layoutParams as android.view.WindowManager.LayoutParams
                lp.x = (swapHandleStartWinX + (e.rawX - swapHandleDownX)).toInt()
                    .coerceIn(0, resources.displayMetrics.widthPixels - lp.width)
                runCatching { windowManager.updateViewLayout(v, lp) }
                if (!swapDragTriggered &&
                    kotlin.math.abs(e.rawX - swapHandleDownX) > dpSwap(SWAP_HANDLE_TRIGGER_DP)) {
                    swapDragTriggered = true
                    mapHost.swapped = !mapHost.swapped
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 松手后手柄回到对应窗口底部居中（互换后窗口位置已变，需重新定位）
                binding.root.post {
                    if (v === swapHandleMap) {
                        desktopMapPanel?.let { positionSwapHandle(isMap = true, target = it) }
                    } else {
                        desktopRightPanel?.let { positionSwapHandle(isMap = false, target = it) }
                    }
                }
                true
            }
            else -> false
        }
    }

    private fun removeSwapHandle(isMap: Boolean) {
        val handle = if (isMap) swapHandleMap else swapHandlePanel
        handle?.let { runCatching { windowManager.removeView(it) } }
        if (isMap) swapHandleMap = null else swapHandlePanel = null
    }

    /** 隐藏两个拖动手柄（分割条隐藏时由 onDividerVisibilityChanged 联动调用） */
    fun hideSwapHandles() {
        if (!swapHandlesVisible) return
        swapHandlesVisible = false
        removeSwapHandle(isMap = true)
        removeSwapHandle(isMap = false)
    }

    /** 手柄置顶（浮窗出现后调用，避免被盖住） */
    fun bringSwapHandlesToFront() {
        if (!swapHandlesVisible) return
        listOfNotNull(swapHandleMap, swapHandlePanel).forEach { h ->
            val old = h.layoutParams as android.view.WindowManager.LayoutParams
            runCatching { windowManager.removeView(h) }
            val lp = android.view.WindowManager.LayoutParams(
                old.width, old.height, old.type, old.flags, old.format
            ).apply {
                gravity = old.gravity; x = old.x; y = old.y
            }
            runCatching { windowManager.addView(h, lp) }
        }
    }
}
