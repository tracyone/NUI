package com.nui.launcher.map

import com.nui.launcher.AutoReturn
import com.nui.launcher.NuiToast

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import com.nui.launcher.UiTheme
import com.google.android.material.card.MaterialCardView
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import java.io.File

/**
 * 悬浮地图容器控制器：
 * - 按数据源渲染内嵌 OSM / 外部应用入口卡 / 广播浮窗（高德）
 * - 管理 [mapPanel] 几何（位置+大小），支持调整模式
 *
 * 调整模式：高德浮窗 closemap 后仍拦截触摸，故 NUI 用自己的 overlay
 * （TYPE_APPLICATION_OVERLAY，悬浮在 mapPanel 之上）接收拖动/缩放手势。
 * 长按非悬浮区（dock 栏）触发 → 关闭高德浮窗 + 显示 overlay → 拖动/缩放 →
 * 放手移除 overlay + 按新几何恢复高德浮窗。
 */
class MapHost(
    private val context: Context,
    private val container: FrameLayout,
    private val mapPanel: MaterialCardView,
    /** 几何（位置/大小）变更回调，用于外部同步联动右侧面板等。 */
    var onGeometryChanged: (() -> Unit)? = null,
    /** 高德浮窗广播发出、窗口出现后回调（用于歌词窗置顶） */
    var onFloatShown: (() -> Unit)? = null,
    /** 调整模式下点击"选择地图"按钮回调。 */
    var onPickMap: (() -> Unit)? = null,
    /** 自动启动外部地图（高德）并首次返回桌面完成后回调（用于延迟天气首次播报等） */
    var onAutoReturnDone: (() -> Unit)? = null,
) {
    /** 外部条件（倒档 / 语音助手 / 导航候选列表）是否应暂停自动启动倒计时 */
    var autoLaunchPauseChecker: (() -> Boolean)? = null
    /** 是否处于"自动启动外部地图并等待首次返回"流程中 */
    val isAutoReturnPending: Boolean get() = autoReturnPending
    private var autoReturnPending = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoLaunchTask: Runnable? = null
    /** 地图自动启动倒计时截止时刻（elapsedRealtime）、暂停状态与暂停时剩余毫秒 */
    private var autoLaunchDeadlineMs = 0L
    private var autoLaunchPaused = false
    private var autoLaunchPausedRemainingMs = -1L
    /** CarPlay 连接时桌面需要显示 CarPlay 占位而非悬浮地图：抑制浮窗/分割条/自动启动 */
    private var suppressed = false
    /** start/select 曾请求过自动启动地图（等抑制解除后再补启动） */
    private var autoLaunchWanted = false
    /** 首次引导显示期间：彻底抑制地图浮窗/分割条，避免系统 overlay 盖住引导弹窗 */
    private var guideMode = false
    private var autoReturnToken: Int? = null
    private var mapView: MapView? = null
    private var current: MapSource? = null
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private var adjustMode = false
    private var adjustOverlay: View? = null
    private val wm: WindowManager
        get() = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    /** 物理屏幕尺寸（含系统栏区域）。displayMetrics 在非沉浸窗口下会扣掉系统栏，用于
     *  地图底部边界会导致"有/无系统 Docker 栏"时边界不一致，故统一用真实物理尺寸。 */
    private val realScreenW: Int by lazy {
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
        m.widthPixels
    }
    private val realScreenH: Int by lazy {
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
        m.heightPixels
    }
    /** 调整模式：起点（按下时的屏幕坐标+overlay尺寸）*/
    private var dragStartX = 0f
    private var dragStartY = 0f
    /** 上一次 MOVE 事件的 x 坐标，用于判断拖动方向 */
    private var lastMoveX = 0f
    /** 是否已吸附到最右端（音乐栏消失状态），用于滞回控制避免跳动 */
    private var snappedToRight = false
    /** 退出吸附的阈值（dp）：已吸附后需向左拖超过此值才退出，避免手指抖动 */
    private val snapExitThreshold: Int get() = dp(30)
    private var startLeft = 0   // 固定左边界（不允许移动）
    private var startTop = 0    // 固定顶边界（不允许移动）
    private var startWidth = 0
    private var startHeight = 0
    private var resizeMode = ResizeMode.NONE
    /** 系统栏上下 inset（px）：状态栏/导航栏显示时由外部传入，用于把地图高度限定在内容区内。
     *  mapPanel 的 topMargin/height 是相对父布局（页面）的坐标，而父布局顶部 = topInset、
     *  底部 = realScreenH - bottomInset。若直接用 realScreenH 算高度，系统栏显示时地图会
     *  溢进状态栏/导航栏区域（表现为"上下紧贴、横条被导航栏盖住"）。 */
    private var topInset = 0
    private var bottomInset = 0
    /** 高德浮窗相对 mapPanel 四边外扩的像素（防浮窗比卡片窄时露底）。
     *  视觉间隙 = 卡片边距 - inset，故设定卡片边距时要把 inset 加回去，才能让浮窗与音乐栏的 8dp 间隙对齐。 */
    private val floatInsetPx = 4
    /** 几何是否已加载完成（loadGeometry 执行完毕），用于防止 syncRightPanel 在默认位置生效前扩展地图 */
    var geometryLoaded = false

    // ===== 常驻悬浮分割条（类似 iOS 分屏竖条，悬浮于高德浮窗之上，拖动调整地图宽度）=====
    private var dividerOverlay: View? = null
    private var dividerShown = false
    private var dividerStartX = 0f
    private var dividerStartMapW = 0
    private var dividerStartLeft = 0
    private var dividerStartRight = 0
    /** 竖条白色细线引用（互换模式下白线水平位置随左右关系动态偏移） */
    private var dividerWhiteLine: View? = null
    /** 互换模式：true = 音乐栏在左、地图在右；false（默认）= 地图在左、音乐栏在右。
     *  与几何一样持久化，重启后保持。 */
    var swapped: Boolean = prefs.getBoolean(KEY_SWAPPED, false)
        set(value) {
            if (field == value) return
            field = value
            prefs.edit { putBoolean(KEY_SWAPPED, value) }
            transformGeometryForSwap(value)
            onGeometryChanged?.invoke()
        }

    /** 切换互换模式时真正调换两个窗口的位置（只动位置关系，不动高度）：
     *  正常 → 互换：音乐栏保持原宽度搬到 dock 右侧（不能压到 dock 栏），地图移到右边、右缘锚定铺满上限；
     *  互换 → 正常：音乐栏保持原宽度搬回右缘，地图左缘恢复贴 dock、宽度填满到音乐栏。
     *  音乐栏当前处于隐藏（地图铺满）状态时只移动地图，音乐栏保持隐藏。 */
    private fun transformGeometryForSwap(toSwapped: Boolean) {
        val lp = mapPanel.layoutParams as FrameLayout.LayoutParams
        val sw = realScreenW
        val gap = dp(MUSIC_GAP_DP)
        val rightMargin = dp(8)
        val leftEdge = dockEdgeX()   // 左侧可用边界：dock 右侧（互换模式下音乐栏/铺满地图都不能压 dock）
        val minPanel = dp(MUSIC_PANEL_MIN_WIDTH_DP)
        if (toSwapped) {
            // 换前音乐栏宽度（正常模式公式：右边距内 - 间距 - 地图右缘）；<minPanel 表示音乐栏已隐藏
            val panelW = (sw - rightMargin) - gap - (lp.leftMargin + lp.width)
            if (panelW >= minPanel) {
                val newLeft = leftEdge + panelW + gap
                lp.leftMargin = newLeft
                lp.width = (mapRightLimit() - newLeft).coerceAtLeast(MIN_SIZE)
            } else {
                // 音乐栏隐藏中：地图铺满整行（左缘=dock 右侧，右缘=铺满上限）
                lp.leftMargin = leftEdge
                lp.width = (mapRightLimit() - leftEdge).coerceAtLeast(MIN_SIZE)
            }
        } else {
            // 互换模式下的音乐栏宽度 = 地图左缘 - 间距 - 左侧可用边界
            val panelW = lp.leftMargin - gap - leftEdge
            val dockX = dockEdgeX()
            lp.leftMargin = dockX
            lp.width = if (panelW >= minPanel) {
                ((sw - rightMargin) - gap - panelW - dockX).coerceAtLeast(MIN_SIZE)
            } else {
                (mapRightLimit() - dockX).coerceAtLeast(MIN_SIZE)
            }
        }
        mapPanel.layoutParams = lp
        saveGeometry()
        refreshFloat()
    }

    /** 左侧可用边界（px）：dock 栏 96dp + 间距 12dp = 108dp，与正常模式地图左缘
     *  （MainActivity.applyDockStyle 的 dockW+12）保持一致。
     *  正常模式地图左缘、互换模式音乐栏左缘/地图铺满左缘都不能越过它（否则压到 dock 栏）。
     *  注意：这里必须是 12dp 而不是 24dp，否则互换后音乐栏离 dock 多出 12dp 空隙，
     *  与首次启动（正常模式）的观感不一致。悬浮 dock 样式下 dock 自身左移 8dp，需一并计入。 */
    private fun dockEdgeX(): Int {
        val dockLeft = if (UiTheme.dockStyle(context) == UiTheme.DockStyle.EDGE) 0 else dp(8)
        return dockLeft + dp(96) + dp(12)
    }
    /** 分割条已吸附到最右（音乐栏隐藏、地图铺满）；滞回阈值内保持吸附，防手指抖动来回跳 */
    private var dividerSnappedRight = false
    private var dividerLastMoveX = 0f
    /** 分割条调整模式：长按竖条后隐藏地图浮窗、只显示绑定地图应用图标，拖动期间生效 */
    private var dividerAdjustActive = false
    /** 调整模式期间显示的地图应用图标 overlay */
    private var iconOverlay: View? = null
    private var longPressPending = false
    private val longPressRunnable = Runnable { enterDividerAdjust() }
    /** 分割条正被触摸（DOWN~UP 之间），置顶 re-add 会断触摸流，需避开 */
    private var dividerTouching = false
    /** 翻页过渡中 loc 异常时，落位后重试定位（否则竖条会永远停在屏外） */
    private val dividerLocateRetry = Runnable { updateDividerPosition() }

    /** 分割条被触摸（按下/拖动）时回调，宿主用来重置"闲置自动进入负一屏"计时。
     *  分割条是独立悬浮窗，触摸不经过 Activity.dispatchTouchEvent，必须单独通知，
     *  否则用户开始拖动时闲置计时可能刚好到点，把页面切到负一屏、竖条中途消失。 */
    var onDividerInteract: (() -> Unit)? = null

    /** 分割条显隐变化回调（宿主用来联动底部互换横条：横条常驻、跟随分割条显隐） */
    var onDividerVisibilityChanged: ((Boolean) -> Unit)? = null

    /** 铺满时地图右缘距屏幕右缘的预留（px）：12dp。高德浮窗右缘比地图卡片外扩约 4px，
     *  剩下 8px 屏幕空隙恰好放 6dp 白线（上下各留 1px），浮窗尽量用足右侧空间；
     *  竖条热区（28dp）允许右侧探出屏外，不影响触摸（可见部分仍可点）。 */
    private val dividerRightReserve: Int get() = dp(12)

    /** 地图右缘允许的最大屏幕坐标（px）：屏幕宽 - 右侧预留。
     *  注意不能与 rightLimit（音乐栏贴边位置 = 屏幕宽-16dp）取 min：
     *  铺满时音乐栏已隐藏，地图应越过它用足右侧空间，否则浮窗右缘与屏幕之间
     *  会留一截没利用的空隙。分割条拖动、浮窗缩放吸附、隐藏音乐栏后的扩展都用它。 */
    fun mapRightLimit(): Int {
        return realScreenW - dividerRightReserve
    }

    /** 内容区高度（px，mapPanel 父布局坐标系）。
     *  直接取父布局（页面）实测高度：它已经扣除了系统栏与 root 的让位 padding，
     *  不会像"realScreenH - inset"那样在窗口非沉浸（内容区已被系统栏压缩）时重复扣减，
     *  造成地图高度超出页面而被裁成上下紧贴。父布局尚未布局（height=0）时退回物理屏高减 inset。 */
    private fun contentHeightPx(): Int {
        val parentH = (mapPanel.parent as? android.view.View)?.height ?: 0
        return if (parentH > 0) parentH else (realScreenH - topInset - bottomInset)
    }

    /** 按内容区高度校正地图上下边距/高度，使浮窗上下间隙恒定。 */
    private fun applyVerticalBounds() {
        val lp = mapPanel.layoutParams as FrameLayout.LayoutParams
        val margin = dp(VERTICAL_MARGIN_DP) + floatInsetPx
        val maxBottom = contentHeightPx() - margin   // 父坐标系下地图底边的上限
        var changed = false
        if (lp.topMargin < margin) {
            lp.topMargin = margin
            changed = true
        }
        val bottomY = lp.topMargin + lp.height
        if (bottomY > maxBottom || (bottomInset == 0 && bottomY < maxBottom)) {
            // 超出内容区：收缩；无导航栏且此前被压矮：拉伸回内容区底边（保持铺满观感）
            val newH = (maxBottom - lp.topMargin).coerceAtLeast(MIN_SIZE)
            if (newH != lp.height) {
                lp.height = newH
                changed = true
            }
        }
        if (changed) {
            mapPanel.layoutParams = lp
            onGeometryChanged?.invoke()
            refreshFloat()
        }
    }

    /** 设置系统栏上下 inset（px），由 MainActivity 在状态栏/导航栏显隐变化时调用。
     *  地图高度 = 内容区高度 - 2*(VERTICAL_MARGIN_DP + floatInsetPx)，使浮窗视觉上与右侧
     *  音乐窗口（音乐卡片）的上下边缘对齐，不溢进系统栏、也不紧贴屏幕边缘。
     *  root padding 在同一帧随 inset 变化，父布局高度是异步更新的：立即应用一次后，
     *  再在布局完成后按真实父高度校正一次。 */
    fun setVerticalInsets(topPx: Int, bottomPx: Int) {
        topInset = topPx
        bottomInset = bottomPx
        applyVerticalBounds()
        mapPanel.post { applyVerticalBounds() }
    }

    /** 外部（如 dock 形态切换）导致地图卡片位置变化后，刷新高德浮窗几何并重发显示广播 */
    /** 是否允许显示悬浮窗（page0 允许；切到其它页 closeFloat 置 false，防止巡航等后台广播
     *  引起布局变化时 refreshFloat 又把浮窗拉回来） */
    private var floatEnabled = false

    /** NUI 宿主（Launcher Activity）是否在前台；onPause/onResume 维护 */
    private var hostResumed = false

    /** 原厂摄像头（左右转向盲区）画面是否正在显示：显示期间把高德浮窗临时挪到屏幕右侧 1/3，
     *  避免遮住原厂摄像头左侧 2/3 的画面；NUI 退后台时也保持该浮窗，直到摄像头关闭。 */
    private var cameraOverlayActive = false

    /** 高德浮窗当前是否已由我们发出 showmap 且未被 closeFloat 关闭 */
    private var floatBroadcastShown = false

    /** 当前是否处于允许显示浮窗的状态（供手势等临时隐藏前判断是否需要恢复） */
    fun isFloatEnabled(): Boolean = floatEnabled
    /** 最近一次实际发出的浮窗几何（外扩后的边界格式）与目标包名，用于 showmap 幂等去重 */
    private var lastShowX = Int.MIN_VALUE
    private var lastShowY = Int.MIN_VALUE
    private var lastShowW = Int.MIN_VALUE
    private var lastShowH = Int.MIN_VALUE
    private var lastShowPkg: String? = null
    private var lastShowAtMs = 0L
    /** 同几何 showmap 去重时间窗（ms）：回桌面时 resumeFloat / refreshFloat 的 layout 回调 /
     *  200ms 兜底会在几十毫秒内连续请求，每次都发广播会让高德浮窗反复 relayout 产生闪烁。
     *  窗口内几何不变就只发一次；超过该窗口仍重发，避免"高德进程刚启动、早先广播丢失"的情况。 */
    private val showDedupMs = 3000L
    /** showFloat 请求合并窗口（ms）：同一时刻多个请求只保留最后一次，按最终几何发一次 */
    private val showCoalesceMs = 120L
    /** showmap 请求序号 / 已发出序号 / 遮罩已置顶序号：用于 800ms 兜底判断是否需要补一次 */
    private var showSeq = 0
    private var lastSentSeq = 0
    private var maskFixedSeq = 0
    /** 自动启动外部地图回桌面流程中：浮窗恢复统一由 goBackToNui 延迟 500ms 后发送，
     *  期间 onResume 的 resumeFloat 不再重复发广播（否则会连发两次，浮窗重建两次闪窗） */
    private var pendingReturnShow = false
    /** 合并 showFloat 请求：回桌面时会由 resumeFloat / refreshFloat / onResume 等在同一时刻
     *  多次请求，逐个立即发广播会让高德浮窗连续 addView/updateViewLayout 闪两下。
     *  这里统一延迟一小段时间只发一次（带 force 合并），等几何稳定后按最终值发送。 */
    private var showQueued = false
    private var showForced = false
    /** 页面未静止时 showFloat 的重试计数（约 100ms 一次，累计 1s 仍不静止则放弃） */
    private var showRetryCount = 0
    private val MAX_SHOW_RETRY = 10

    /** 布局刷新监听：refreshFloat 用一次性 listener 等本次布局完成后再取几何。
     *  用成员字段 + 每次先移除/取消，防止切页多次调用时 listener 与兜底延迟累积，
     *  导致每次布局都重复 showFloat（重发高德浮窗广播）加重车机卡顿。
     *  listener 与 200ms 兜底互斥：任一先触发即取消另一方，一次 refreshFloat 最多只发一次。 */
    private val refreshFloatLayoutListener: android.view.View.OnLayoutChangeListener =
        object : android.view.View.OnLayoutChangeListener {
        override fun onLayoutChange(v: android.view.View, left: Int, top: Int, right: Int, bottom: Int,
                                     oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
            v.removeOnLayoutChangeListener(this)
            v.removeCallbacks(refreshFloatRunnable)
            if (!floatEnabled) return
            if (cameraOverlayActive) {
                sendCameraOverlayNow()
                return
            }
            // 动画期布局变化属过渡，几何不可信：等 IDLE 后的 refreshFloat 重新取数
            if (!primeCache()) return
            showFloat()
        }
    }

    private val refreshFloatRunnable: Runnable = Runnable {
        mapPanel.removeOnLayoutChangeListener(refreshFloatLayoutListener)
        if (!floatEnabled) return@Runnable
        if (cameraOverlayActive) {
            sendCameraOverlayNow()
            return@Runnable
        }
        if (!primeCache()) return@Runnable
        showFloat()
    }

    fun refreshFloat() {
        // 等待布局完成后再取几何，否则 getLocationOnScreen / width 可能是旧值或过渡值
        // 用 OnLayoutChangeListener 确保在本次布局完成后取数；兜底 200ms 防止无布局变化时不触发。
        // 每次调用先移除旧的 listener/延迟，避免切页多次累积导致重复 showFloat。
        mapPanel.removeOnLayoutChangeListener(refreshFloatLayoutListener)
        mapPanel.removeCallbacks(refreshFloatRunnable)
        mapPanel.addOnLayoutChangeListener(refreshFloatLayoutListener)
        mapPanel.postDelayed(refreshFloatRunnable, 200)
    }

    private enum class ResizeMode { NONE, RIGHT, BOTTOM, BOTH }

    init {
        Configuration.getInstance().userAgentValue = context.packageName
        val base = File(context.cacheDir, "osm").apply { mkdirs() }
        Configuration.getInstance().osmdroidBasePath = base
        Configuration.getInstance().osmdroidTileCache = File(base, "tiles")
        loadGeometry()
    }

    val currentId: String? get() = current?.id

    /** 浮窗几何缓存：renderFloat 时取一次，之后永远用。
     *  ViewPager2 翻页后 Page 0 会 detach/attach，getLocationOnScreen 会返回错误值。 */
    private var cachedX = -1
    private var cachedY = -1
    private var cachedW = -1   // 边界格式（x + width）
    private var cachedH = -1   // 边界格式（y + height）

    /** 页面是否已静止（ViewPager2 处于 IDLE）。翻页动画期间页面整体被平移，
     *  mapPanel 的屏幕坐标是过渡值（如负一屏→桌面时取到屏幕中部 x=779），
     *  此时发 showmap 会把浮窗定位到错误位置，并额外触发一次窗口重建（卡顿）。
     *  未提供时按"静止"处理，兼容不依赖 ViewPager 的调用方。 */
    var pageSettledProvider: (() -> Boolean)? = null

    private fun pageSettled(): Boolean = pageSettledProvider?.invoke() ?: true

    fun start(sources: List<MapSource>, autoLaunch: Boolean = false) {
        if (autoLaunch) autoLaunchWanted = true
        // 优先高德浮窗；没有偏好时默认 EXTERNAL_FLOAT
        val defaultSrc = sources.firstOrNull { it.type == MapSource.Type.EXTERNAL_FLOAT }
            ?: sources.firstOrNull()
        val savedId = prefs.getString(KEY_SOURCE, null)
        val savedSrc = savedId?.let { id -> sources.firstOrNull { it.id == id } }
        val src = savedSrc ?: defaultSrc
        src?.let {
            // 绑定的应用暂时不可用（例如被禁用/升级中）时只做会话内回退，
            // 不要用内置地图覆盖已保存的绑定，否则应用恢复后用户会莫名变成内置地图。
            if (savedId == null || savedSrc != null) {
                // 绑定包名是后续悬浮/导航/广播/语音的统一来源
                MapBinding.bind(context, it.id)
            }
            render(it)
            // 抑制前 current 可能还没准备好；渲染后补发一次 close，关掉可能残留的外部地图浮窗
            if (suppressed) closeFloat()
            // 首次启动 NUI 时自动启动外部地图（高德），Activity 重建不重复执行
            if (autoLaunch && !autoLaunched) {
                if (suppressed) {
                    Log.d(TAG, "start: map auto-launch deferred (carplay placeholder)")
                } else {
                    // 挂倒档时 scheduleLaunchAndReturnHome 会把倒计时暂停，R 档退出后继续
                    scheduleLaunchAndReturnHome()
                    autoLaunched = true
                }
            }
        }
    }

    fun select(source: MapSource, autoLaunch: Boolean = false) {
        MapBinding.bind(context, source.id)
        render(source)
        if (autoLaunch) autoLaunchWanted = true
        // 用户主动切换/选择地图：每次都会尝试启动外部地图（如高德）；倒档期间倒计时暂停，退出 R 后继续
        if (autoLaunch && !autoLaunchWantedBlocked()) {
            autoReturnPending = true
            scheduleLaunchAndReturnHome()
            // 同步置位，避免随后 Activity 重建时的 start() 再次自动启动造成重复
            autoLaunched = true
        }
    }

    private fun autoLaunchWantedBlocked(): Boolean = suppressed

    /** 外部切换 CarPlay 连接状态：连接时整个桌面地图浮窗/分割条/自动启动都收掉；
     *  断开后恢复（若之前还没自动启动过地图，则补一次自动启动）。 */
    fun setSuppressed(value: Boolean) {
        if (suppressed == value) return
        suppressed = value
        if (value) {
            Log.d(TAG, "setSuppressed(true): close float/divider, cancel auto launch")
            cancelAutoReturnHome()
            closeFloat(force = true)
            setDividerVisible(false)
            removeCornerMask()
        } else {
            Log.d(TAG, "setSuppressed(false)")
            if (cameraOverlayActive) sendCameraOverlayNow(force = true)
            if (autoLaunchWanted && !autoLaunched) {
                autoLaunched = true
                scheduleLaunchAndReturnHome()
            }
        }
    }

    fun isSuppressed(): Boolean = suppressed

    /** 首次引导显示/关闭：期间关闭并禁止恢复地图浮窗和分割条 */
    fun setGuideMode(value: Boolean) {
        if (guideMode == value) return
        guideMode = value
        if (value) {
            closeFloat(force = true)
            setDividerVisible(false)
        }
    }


    /** 按配置的启动延迟启动外部地图（桌面启动后第 N 秒），随后按返回延迟回桌面 */
    private fun scheduleLaunchAndReturnHome() {
        // 防止重复调用留下两组定时任务（如切换地图源触发）
        clearAutoLaunch()
        autoReturnToken?.let { AutoReturn.cancel(it) }
        autoReturnToken = null
        pendingReturnShow = false
        autoReturnPending = true
        val launchDelayMs = UiTheme.mapLaunchDelaySec(context) * 1000L
        val task = Runnable {
            if (suppressed) {
                Log.i(TAG, "跳过到点的自动启动地图（CarPlay 屏蔽）")
                autoLaunched = false
                return@Runnable
            }
            if (shouldPauseAutoLaunch()) {
                Log.i(TAG, "到点但暂停条件生效：暂停地图自动启动倒计时，等待条件解除")
                autoLaunchPaused = true
                autoLaunchPausedRemainingMs = 0L
                return@Runnable
            }
            autoLaunchPaused = false
            autoLaunchPausedRemainingMs = -1L
            launchAndReturnHome()
        }
        autoLaunchTask = task
        autoLaunchDeadlineMs = android.os.SystemClock.elapsedRealtime() + launchDelayMs
        if (shouldPauseAutoLaunch()) {
            autoLaunchPaused = true
            autoLaunchPausedRemainingMs = launchDelayMs
            Log.i(TAG, "暂停条件下地图自动启动倒计时先暂停，剩余 ${launchDelayMs}ms")
        } else {
            autoLaunchPaused = false
            if (launchDelayMs > 0) mainHandler.postDelayed(task, launchDelayMs) else task.run()
        }
    }

    private fun shouldPauseAutoLaunch(): Boolean =
        runCatching { autoLaunchPauseChecker?.invoke() == true }.getOrDefault(false)

    /**
     * 启动外部地图应用，延迟 [delayMs] 毫秒后返回桌面（HOME）。
     * 默认 delayMs = 返回时刻 - 启动时刻（如第10秒启动、第15秒回桌面，则等5秒）。
     * 自动返回由 [AutoReturn] 负责：NUI 未真正回到前台会持续重试，外部地图冷启动晚于首次 HOME 也能拉回。
     * @return 是否成功发起启动
     */
    fun launchAndReturnHome(
        delayMs: Long = (UiTheme.mapReturnDelaySec(context) - UiTheme.mapLaunchDelaySec(context))
            .coerceAtLeast(1) * 1000L
    ): Boolean {
        val src = current
        if (src == null || src.type == MapSource.Type.EMBEDDED_OSM) {
            finishAutoWithoutReturn()
            return false
        }
        val launch = src.launchIntent
        if (launch == null) {
            finishAutoWithoutReturn()
            return false
        }
        val started = runCatching { context.startActivity(launch) }.isSuccess
        if (!started) {
            Log.e(TAG, "launch external map failed: ${src.packageName}")
            finishAutoWithoutReturn()
            return false
        }
        autoReturnPending = true
        val isFloat = src.type == MapSource.Type.EXTERNAL_FLOAT
        pendingReturnShow = isFloat
        var scheduledToken = 0
        scheduledToken = AutoReturn.schedule(
            context = context,
            delayMs = delayMs,
            forceDesktop = false,
            onDone = {
                if (autoReturnToken != scheduledToken) return@schedule
                autoReturnToken = null
                autoReturnPending = false
                if (pendingReturnShow && AutoReturn.isHostResumed()) {
                    // 首次回到 NUI 后恢复浮窗：等地图进程从后台稳定下来再 force 重建一次，
                    // 此时 onResume 的 resumeFloat 会被 pendingReturnShow 跳过，避免连发两次闪窗。
                    mainHandler.postDelayed({
                        pendingReturnShow = false
                        showFloat(force = true)
                    }, 500L)
                } else {
                    pendingReturnShow = false
                }
                onAutoReturnDone?.invoke()
            },
        )
        autoReturnToken = scheduledToken
        return true
    }

    private fun clearAutoLaunch() {
        autoLaunchTask?.let { mainHandler.removeCallbacks(it) }
        autoLaunchTask = null
        autoLaunchDeadlineMs = 0L
        autoLaunchPaused = false
        autoLaunchPausedRemainingMs = -1L
    }

    /** 启动失败/无需启动：结束自动返回流程并通知等待方 */
    private fun finishAutoWithoutReturn() {
        clearAutoLaunch()
        autoReturnToken?.let { AutoReturn.cancel(it) }
        autoReturnToken = null
        pendingReturnShow = false
        autoReturnPending = false
        onAutoReturnDone?.invoke()
    }

    /** 外部暂停条件变化：暂停/恢复地图自动启动倒计时（保留剩余时间） */
    fun syncAutoLaunchPause(paused: Boolean) {
        if (paused) pauseAutoLaunch() else resumeAutoLaunch()
    }

    private fun pauseAutoLaunch() {
        val task = autoLaunchTask ?: return
        if (autoReturnToken != null) return // 地图已经拉起，不存在倒计时可暂停
        if (autoLaunchPaused) return
        mainHandler.removeCallbacks(task)
        autoLaunchPaused = true
        autoLaunchPausedRemainingMs = (autoLaunchDeadlineMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        Log.i(TAG, "暂停地图自动启动倒计时，剩余 ${autoLaunchPausedRemainingMs}ms")
    }

    private fun resumeAutoLaunch() {
        if (!autoLaunchPaused) return
        autoLaunchPaused = false
        val remaining = autoLaunchPausedRemainingMs
        autoLaunchPausedRemainingMs = -1L
        val task = autoLaunchTask
        if (task == null) return
        if (suppressed) return
        autoLaunchDeadlineMs = android.os.SystemClock.elapsedRealtime() + remaining
        Log.i(TAG, "恢复地图自动启动倒计时，剩余 ${remaining}ms")
        if (remaining > 0) mainHandler.postDelayed(task, remaining) else task.run()
    }

    /** 取消尚未执行的"自动返回桌面"（不影响已经发出的那一次） */
    fun cancelAutoReturnHome() {
        val hadPending = autoReturnPending || autoLaunchTask != null || autoReturnToken != null
        clearAutoLaunch()
        autoReturnToken?.let { AutoReturn.cancel(it) }
        autoReturnToken = null
        pendingReturnShow = false
        autoReturnPending = false
        if (hadPending) {
            Log.d(TAG, "cancelAutoReturnHome")
            onAutoReturnDone?.invoke()
        }
    }

    private fun render(source: MapSource) {
        current = source
        destroyMap()
        container.removeAllViews()
        when (source.type) {
            MapSource.Type.EMBEDDED_OSM -> renderOsm()
            MapSource.Type.EXTERNAL -> renderExternal(source)
            MapSource.Type.EXTERNAL_FLOAT -> renderFloat(source)
        }
        if (cameraOverlayActive && source.type == MapSource.Type.EXTERNAL_FLOAT) {
            sendCameraOverlayNow(force = true)
        }
        // 数据源变化会影响是否需要圆角遮罩（只有外部浮窗需要）
        refreshCornerMask()
    }

    private fun renderOsm() {
        val mv = MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            setBuiltInZoomControls(true)
            setUseDataConnection(true)
            isHorizontalMapRepetitionEnabled = true
            controller.setZoom(11.0)
            controller.setCenter(GeoPoint(39.9042, 116.4074))
        }
        container.addView(
            mv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        mapView = mv
    }

    private fun renderExternal(source: MapSource) {
        val v = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val icon = ImageView(context).apply {
            setImageDrawable(source.icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        v.addView(icon, LinearLayout.LayoutParams(dp(96), dp(96)).apply { bottomMargin = dp(12) })
        val name = TextView(context).apply {
            text = source.label
            setTextColor(Color.parseColor("#ECEFF1"))
            textSize = 20f
            gravity = Gravity.CENTER
        }
        v.addView(name)
        val hint = TextView(context).apply {
            text = "点击进入地图"
            setTextColor(Color.parseColor("#9AA0A6"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        v.addView(hint)
        v.setOnClickListener {
            val launch = source.launchIntent ?: source.packageName?.let {
                MapApps.resolveLaunchIntent(context, it)
            }
            if (launch == null) {
                NuiToast.show(context, "${source.label} 没有可用启动入口", Toast.LENGTH_SHORT)
            } else {
                runCatching { context.startActivity(launch) }.onFailure {
                    NuiToast.show(context, "无法启动 ${source.label}", Toast.LENGTH_SHORT)
                }
            }
        }
        container.addView(
            v,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun renderFloat(source: MapSource) {
        if (suppressed || guideMode || source.floatShowAction == null) return
        container.post {
            if (suppressed) return@post
            if (cameraOverlayActive) {
                sendCameraOverlayNow(force = true)
                return@post
            }
            primeCache()
            sendFloatBroadcast(source.floatShowAction)
        }
    }

    private fun primeCache(): Boolean {
        // 翻页动画中页面整体被平移，此时 mapPanel 的屏幕坐标是过渡值：
        // 必须在页面静止后才采样，否则会把浮窗发到屏幕中间（并多建一次窗口导致卡顿）
        if (!pageSettled()) {
            Log.d(TAG, "primeCache skip: page scrolling")
            return false
        }
        val loc = IntArray(2)
        mapPanel.getLocationOnScreen(loc)
        val sw = context.resources.displayMetrics.widthPixels
        val sh = context.resources.displayMetrics.heightPixels
        // 合理性检查：视图必须在屏幕内，否则可能是布局过渡中取到的错误坐标，跳过更新
        if (loc[0] < 0 || loc[0] >= sw || loc[1] < 0 || loc[1] >= sh ||
            mapPanel.width <= 0 || mapPanel.height <= 0) {
            Log.w(TAG, "primeCache skip: loc=${loc[0]},${loc[1]} size=${mapPanel.width}x${mapPanel.height}")
            return false
        }
        cachedX = loc[0]
        cachedY = loc[1]
        cachedW = cachedX + mapPanel.width
        cachedH = cachedY + mapPanel.height
        return true
    }

    /**
     * 发送 showmap 广播。
     * @param force true=忽略去重强制发送（如自动启动地图回桌面后的恢复）
     * @return 是否真正发出了广播（几何未变且在去重窗口内会跳过，返回 false）
     */
    private fun sendFloatBroadcast(action: String?, force: Boolean = false): Boolean {
        if (action == null) return false
        var x = cachedX; var y = cachedY; var w = cachedW; var h = cachedH
        if (w <= 0) {
            val loc = IntArray(2)
            container.getLocationOnScreen(loc)
            x = loc[0]; y = loc[1]
            w = x + container.width; h = y + container.height
            if (container.width <= 0 || container.height <= 0) return false
            cachedX = x; cachedY = y; cachedW = w; cachedH = h
        }
        // 浮窗边界比 mapPanel 四边外扩 floatInsetPx：防浮窗比卡片窄时边缘露底。
        // 注意不要内缩：开关浮窗像素对比实测浮窗右缘外壁纸亮度与无浮窗时完全一致，
        // 高德浮窗并无深色边/投影；浅色模式下的竖向阴影来自分割条热区黑底（已改透明）。
        val inset = floatInsetPx
        return sendBoundsBroadcast(
            action,
            x - inset, y - inset, w + inset, h + inset,
            current?.packageName,
            force,
        )
    }

    /** 按屏幕坐标（x1,y1,x2,y2）发送高德 showmap 广播；正常悬浮地图与摄像头联动共用去重逻辑。 */
    private fun sendBoundsBroadcast(
        action: String?,
        bx: Int,
        by: Int,
        bw: Int,
        bh: Int,
        pkg: String?,
        force: Boolean,
    ): Boolean {
        if (action == null) return false
        val now = android.os.SystemClock.elapsedRealtime()
        val unchanged = floatBroadcastShown && bx == lastShowX && by == lastShowY &&
            bw == lastShowW && bh == lastShowH && pkg == lastShowPkg
        if (!force && unchanged && now - lastShowAtMs in 0 until showDedupMs) {
            Log.d(TAG, "showmap skip: 几何未变（${now - lastShowAtMs}ms 内）")
            return false
        }
        val intent = Intent(action).apply {
            putExtra("x", bx)
            putExtra("y", by)
            putExtra("w", bw)
            putExtra("h", bh)
            // 关键：setPackage 只发给地图 App，否则酷我等其它 App 也会收到这个广播并按相同坐标创建自己的 FloatApp，覆盖在高德浮窗上
            pkg?.let { setPackage(it) }
        }
        // 用有序广播：高德在 onReceive 里同步 addView 浮窗，结果回调到达时新窗口必然已经
        // 盖在圆角遮罩之上，此刻立刻把遮罩重新压回最顶层，避免"先看到方角地图、0.8s 后才变圆角"。
        val seq = ++showSeq
        val resultReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context?, i: Intent?) {
                if (!floatEnabled) return
                // 浮窗窗口刚被 addView，压在所有 overlay 之上：立刻把分割条与圆角遮罩重新置顶，
                // 这样回桌面时圆角是同步出现的，不会先露一帧方角
                if (dividerShown && !dividerTouching && !dividerAdjustActive) bringDividerToFront()
                if (cornerMaskVisible) applyCornerMask(force = true)
                maskFixedSeq = seq
                Log.d(TAG, "showmap result: 浮窗已创建，遮罩/竖条置顶 seq=$seq")
            }
        }
        val sent = runCatching {
            context.sendOrderedBroadcast(
                intent, null, resultReceiver, null,
                android.app.Activity.RESULT_OK, null, null
            )
        }.recoverCatching {
            // 有序广播失败时退回普通广播，保证浮窗仍能显示（遮罩由 800ms 兜底补置顶）
            context.sendBroadcast(intent)
        }.isSuccess
        if (sent) {
            lastShowX = bx; lastShowY = by; lastShowW = bw; lastShowH = bh
            lastShowPkg = pkg
            lastShowAtMs = now
            lastSentSeq = seq
            floatBroadcastShown = true
        }
        return sent
    }

    /** 原厂摄像头画面（左右转向盲区）显隐：显示期间把高德悬浮窗临时挪到屏幕右侧 1/3，
     *  让出左侧 2/3 给原厂摄像头；关闭后按原几何恢复。 */
    fun setCameraOverlay(active: Boolean) {
        if (cameraOverlayActive == active) return
        cameraOverlayActive = active
        cancelQueuedShow()
        if (active) {
            Log.i(TAG, "camera overlay: move float map to right 1/3")
            sendCameraOverlayNow(force = true)
        } else {
            Log.i(TAG, "camera overlay: restore normal float geometry")
            if (hostResumed && floatEnabled && !suppressed) {
                showFloat(force = true)
            } else {
                // NUI 不在前台：不能把正常悬浮地图留在其它 App / 摄像头画面上
                closeFloat(force = true)
            }
        }
    }

    private fun sendCameraOverlayNow(force: Boolean = false) {
        if (!cameraOverlayActive || suppressed) return
        val src = current?.takeIf { it.type == MapSource.Type.EXTERNAL_FLOAT } ?: return
        val w = realScreenW
        val h = realScreenH
        val third = w / 3
        val left = w - third
        val sent = sendBoundsBroadcast(
            src.floatShowAction,
            left, 0, w, h,
            current?.packageName,
            force,
        )
        if (sent) {
            Log.i(TAG, "camera overlay showmap: x=$left y=0 w=$w h=$h (right 1/3)")
        }
    }

    /** 悬浮地图几何（边界格式 x1,y1,x2,y2），未显示过返回 null */
    fun floatBounds(): IntArray? =
        if (cachedX < 0 || cachedW <= cachedX || cachedH <= cachedY) null
        else intArrayOf(cachedX, cachedY, cachedW, cachedH)

    fun closeFloat(force: Boolean = false) {
        // 摄像头画面期间 NUI 会退后台触发 onPause → closeFloat；此时必须保留右侧 1/3 地图浮窗，
        // 只清掉“正常桌面浮窗允许显示”标记，不向高德发 closemap。
        if (cameraOverlayActive && !force) {
            floatEnabled = false
            cancelQueuedShow()
            return
        }
        floatEnabled = false
        floatBroadcastShown = false
        cancelQueuedShow()
        val closeAction = current?.floatCloseAction ?: return
        val targetPkg = current?.packageName ?: MapBinding.boundPackage(context)
        // 关闭广播每次都发：NUI 进程重启后自身状态已重置，但高德浮窗可能仍在，必须能关掉。
        // 只发给当前绑定的地图包，避免误关其它监听同一 action 的 App（如绑定的音乐浮窗）。
        runCatching {
            val closeIntent = Intent(closeAction).apply { targetPkg?.let { setPackage(it) } }
            context.sendBroadcast(closeIntent)
        }
    }

    private fun cancelQueuedShow() {
        showQueued = false
        showForced = false
        container.removeCallbacks(showNowRunnable)
    }

    /** 合并后的真正发送动作：取最新几何发一次 showmap，并安排浮窗置顶/圆角遮罩重压 */
    private val showNowRunnable: Runnable = Runnable {
        showQueued = false
        val forced = showForced
        showForced = false
        if (!floatEnabled || suppressed) return@Runnable
        if (cameraOverlayActive) {
            sendCameraOverlayNow(force = forced)
            return@Runnable
        }
        val src = current?.takeIf { it.type == MapSource.Type.EXTERNAL_FLOAT } ?: return@Runnable
        // 页面还在滚动：几何不可信，推迟到静止后再发（避免浮窗落到过渡位置 + 多建一次窗口）
        if (!primeCache()) {
            if (showRetryCount < MAX_SHOW_RETRY) {
                showRetryCount++
                showQueued = true
                container.postDelayed(showNowRunnable, 100)
            }
            return@Runnable
        }
        showRetryCount = 0
        val sent = sendFloatBroadcast(src.floatShowAction, forced)
        // 几何未变被去重跳过：浮窗没有重建/重定位，无需再重复置顶与补遮罩
        if (!sent) return@Runnable
        container.postDelayed({ onFloatShown?.invoke() }, 600)
        // 兜底：有序广播结果回调若没到（地图进程异常/广播丢失），0.8s 后再补一次置顶。
        // 正常情况下回调已经立刻处理过，这里不再重复 remove/add（避免多余的窗口操作）。
        container.postDelayed({
            if (maskFixedSeq < lastSentSeq) {
                if (dividerShown && !dividerTouching && !dividerAdjustActive) bringDividerToFront()
                if (cornerMaskVisible) applyCornerMask(force = true)
            }
        }, 800)
    }

    fun showFloat(force: Boolean = false) {
        if (suppressed || guideMode) {
            floatEnabled = false
            return
        }
        floatEnabled = true
        if (current?.type != MapSource.Type.EXTERNAL_FLOAT) return
        if (force) showForced = true
        if (showQueued) return
        showQueued = true
        container.postDelayed(showNowRunnable, showCoalesceMs)
    }

    fun onResume() {
        hostResumed = true
        mapView?.onResume()
    }

    /** 离开桌面：无 pending 逻辑（保留空实现兼容调用方） */
    fun cancelPendingShow() {
        // no-op
    }

    /** 回到桌面：恢复高德悬浮窗（保留简单实现，兼容调用方）。
     *  自动启动地图回桌面的恢复广播由 goBackToNui 延迟统一发送，这里跳过避免连发两次。 */
    fun resumeFloat() {
        if (suppressed || guideMode) {
            floatEnabled = false
            return
        }
        if (pendingReturnShow) {
            floatEnabled = true
            return
        }
        showFloat()
    }

    fun onPause() {
        Log.d(TAG, "onPause: close float")
        hostResumed = false
        mapView?.onPause()
        closeFloat()
        // 分割条是独立悬浮窗（TYPE_APPLICATION_OVERLAY），Activity 退到后台不会自动消失。
        // 从 dock/应用列表启动其它应用后不隐藏的话，竖条会浮在被启动的应用之上。
        setDividerVisible(false)
    }

    fun onDestroy() {
        Log.d(TAG, "onDestroy")
        cameraOverlayActive = false
        clearAutoLaunch()
        autoReturnToken?.let { AutoReturn.cancel(it) }
        autoReturnToken = null
        pendingReturnShow = false
        autoReturnPending = false
        cancelQueuedShow()
        removeCornerMask()
        destroyMap()
    }

    private fun destroyMap() {
        closeFloat(force = true)
        mapView?.let { it.onDetach(); mapView = null }
    }

    // ==================== 调整模式：边缘拖拽缩放（左/顶固定）====================
    //  - 左边、顶边固定不动，不允许拖动位移
    //  - 从右边缘条 拖动 → 变宽/变窄
    //  - 从下边缘条 拖动 → 变高/变矮
    //  - 从右下角    拖动 → 同时变宽变高

    private val edgeZone: Int get() = dp(EDGE_ZONE_DP)

    /** 长按非悬浮区触发。进入：关闭高德浮窗 + 显示带边缘条的 overlay；已在调整则退出。 */
    fun isAdjustMode() = adjustMode

    /** 当前绑定的外部地图应用包名（内置 OSM 时返回 null），用于 dock 固定槽位 */
    fun currentMapPackage(): String? = current?.packageName

    fun toggleAdjust() {
        if (adjustMode) { exitAdjust(); return }
        if (!Settings.canDrawOverlays(context)) {
            NuiToast.show(context, "需要悬浮窗权限，授权后重试", Toast.LENGTH_LONG)
            val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            return
        }
        enterAdjust()
    }

    private fun enterAdjust() {
        if (adjustMode) return
        adjustMode = true
        closeFloat()
        val loc = IntArray(2)
        mapPanel.getLocationOnScreen(loc)
        val lp0 = mapPanel.layoutParams as FrameLayout.LayoutParams
        startLeft = lp0.leftMargin
        startTop = lp0.topMargin
        startWidth = mapPanel.width
        startHeight = mapPanel.height

        val overlay = FrameLayout(context).apply {
                setBackgroundColor(0x00000000) // 透明底，仅地图区域上色
                // 地图区域淡蓝底（提示调整区域）
                addView(View(context).apply {
                    setBackgroundColor(0x332196F3.toInt())
                }, FrameLayout.LayoutParams(startWidth, startHeight).apply {
                    leftMargin = startLeft
                    topMargin = startTop
                })
                // 左上角透明点击热区（与原 btnSwitchMap 位置一致：40dp 图标 + 10dp margin）
                addView(View(context).apply {
                    setBackgroundColor(0x00000000)
                    setOnClickListener {
                        adjustOverlay?.let { runCatching { wm.removeView(it) } }
                        adjustOverlay = null
                        adjustMode = false
                        resizeMode = ResizeMode.NONE
                        saveGeometry()
                        closeFloat()
                        onPickMap?.invoke()
                    }
                }, FrameLayout.LayoutParams(
                    (40 * context.resources.displayMetrics.density).toInt(),
                    (40 * context.resources.displayMetrics.density).toInt()
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    leftMargin = startLeft + (10 * context.resources.displayMetrics.density).toInt()
                    topMargin = startTop + (10 * context.resources.displayMetrics.density).toInt()
                })
                // 右边缘条（可视化 + 热区）
                addView(View(context).apply {
                    background = ColorDrawable(0xFF1976D2.toInt()) // 深青蓝实条
                }, FrameLayout.LayoutParams(edgeZone, startHeight).apply {
                    leftMargin = startLeft + startWidth - edgeZone
                    topMargin = startTop
                })
                // 下边缘条
                addView(View(context).apply {
                    background = ColorDrawable(0xFF1976D2.toInt())
                }, FrameLayout.LayoutParams(startWidth, edgeZone).apply {
                    leftMargin = startLeft
                    topMargin = startTop + startHeight - edgeZone
                })
                // 右下角把手
                addView(View(context).apply {
                    background = ColorDrawable(0xFF0D47A1.toInt()) // 最深蓝
                }, FrameLayout.LayoutParams(edgeZone, edgeZone).apply {
                    leftMargin = startLeft + startWidth - edgeZone
                    topMargin = startTop + startHeight - edgeZone
                })
                setOnTouchListener(adjustTouch)
            }
            val lp = WindowManager.LayoutParams().apply {
                type = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
                format = PixelFormat.TRANSLUCENT
                // NO_LIMITS：让 overlay 覆盖整个物理屏幕（含系统导航栏/Dock 区域），
                // 否则非沉浸时 overlay 被限制在可用区域，地图底部拖不进系统栏区域
                flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                width = realScreenW
                height = realScreenH
            }
        runCatching { wm.addView(overlay, lp) }
            .onFailure {
                Log.e(TAG, "addView overlay failed", it)
                adjustMode = false
                showFloat()  // 失败了恢复高德，不要让用户看不到地图
                return
            }
        adjustOverlay = overlay
        NuiToast.show(context, "从右/下边缘或右下角拖，放手完成", Toast.LENGTH_LONG)
    }

    private val adjustTouch = View.OnTouchListener { _, e ->
        val ov = adjustOverlay ?: return@OnTouchListener false
        val lp = ov.layoutParams as WindowManager.LayoutParams
        val ez = edgeZone
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartX = e.rawX
                dragStartY = e.rawY
                lastMoveX = e.rawX
                snappedToRight = false
                // startWidth/startHeight 已在 enterAdjust 记录为地图区域大小
                // 根据按下位置决定是调右 / 调下 / 同时调右下（相对地图区域）
                val relX = e.rawX - startLeft
                val relY = e.rawY - startTop
                val onRight = relX >= startWidth - ez
                val onBottom = relY >= startHeight - ez
                resizeMode = when {
                    onRight && onBottom -> ResizeMode.BOTH
                    onRight -> ResizeMode.RIGHT
                    onBottom -> ResizeMode.BOTTOM
                    else -> ResizeMode.NONE
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount == 1 && resizeMode != ResizeMode.NONE) {
                    val dx = (e.rawX - dragStartX).toInt()
                    val dy = (e.rawY - dragStartY).toInt()
                    var nw = startWidth
                    var nh = startHeight
                    if (resizeMode == ResizeMode.RIGHT || resizeMode == ResizeMode.BOTH) nw += dx
                    if (resizeMode == ResizeMode.BOTTOM || resizeMode == ResizeMode.BOTH) nh += dy

                    val effectiveRight = mapRightLimit()
                    val snapWidth = effectiveRight - startLeft

                    if (snappedToRight) {
                        // 已吸附到最右端：保持宽度，直到向左拖超过阈值才退出（滞回，防手指抖动跳动）
                        if (dragStartX - e.rawX > snapExitThreshold) {
                            snappedToRight = false
                        } else {
                            nw = snapWidth
                        }
                    } else {
                        // 未吸附：仅向右拖动时检测吸附阈值
                        if (e.rawX > lastMoveX) {
                            val remainingRight = effectiveRight - (startLeft + nw)
                            if (remainingRight < dp(MUSIC_PANEL_MIN_WIDTH_DP + MUSIC_GAP_DP)) {
                                snappedToRight = true
                                nw = snapWidth
                                // 更新基准：使退出吸附后从当前吸附宽度继续计算，避免跳变
                                startWidth = snapWidth
                                dragStartX = e.rawX
                            }
                        }
                    }
                    lastMoveX = e.rawX

                    val c = clampSizeFixed(startLeft, startTop, nw, nh)
                    lp.width = c[2]
                    lp.height = c[3]
                    runCatching { wm.updateViewLayout(ov, lp) }
                    applyGeometry(null, null, c[2], c[3])
                }
            }
            MotionEvent.ACTION_UP -> exitAdjust()
        }
        true
    }

        fun exitAdjust() {
        adjustMode = false
        adjustOverlay?.let { runCatching { wm.removeView(it) } }
        adjustOverlay = null
        resizeMode = ResizeMode.NONE
        saveGeometry()
        // 同步外部联动（右侧音乐栏宽度等），确保最终几何落定后对齐
        onGeometryChanged?.invoke()
        showFloat()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ NuiToast.show(context, "已应用新大小", Toast.LENGTH_SHORT) }, 300L)
    }

    /** 按固定 x/y 限制宽高最大值（左/顶不动，只约束右侧/底部不越界）。
     *  右面板的显示/隐藏由外部 syncRightPanel 根据剩余空间自动处理，
     *  这里地图右边可铺到屏幕宽 - 20dp。 */
    private fun clampSizeFixed(x: Int, y: Int, w: Int, h: Int): IntArray {
        val sw = realScreenW
        // 内容区高度（页面实测高度，已扣除系统栏/让位 padding），地图底边不得超出内容区
        val availableH = contentHeightPx()
        val margin = dp(VERTICAL_MARGIN_DP) + floatInsetPx
        // 右侧：地图右缘上限 = 屏幕宽 - 分割条预留（铺满时音乐栏已隐藏，可越过音乐栏贴边位置）
        val maxRight = mapRightLimit()
        // 底部：内容区底边 - 间隙（避开导航栏且与音乐栏底边对齐）
        val maxBottom = availableH - margin
        var nw = w.coerceAtLeast(MIN_SIZE)
        var nh = h.coerceAtLeast(MIN_SIZE)
        if (x + nw > maxRight) nw = (maxRight - x).coerceAtLeast(MIN_SIZE)
        if (y + nh > maxBottom) nh = (maxBottom - y).coerceAtLeast(MIN_SIZE)
        return intArrayOf(x, y, nw, nh)
    }

    private fun applyGeometry(x: Int?, y: Int?, w: Int?, h: Int?) {
        val lp = mapPanel.layoutParams as FrameLayout.LayoutParams
        if (x != null) lp.leftMargin = x
        if (y != null) lp.topMargin = y
        if (w != null) lp.width = w
        if (h != null) lp.height = h
        mapPanel.layoutParams = lp
        mapPanel.post { updateDividerPosition() }
        onGeometryChanged?.invoke()
    }

    /** 外部几何联动完成后刷新分割条位置（公开，供 MainActivity 在 onGeometryChanged 调用） */
    fun refreshDivider() = mapPanel.post { updateDividerPosition() }

    private fun loadGeometry() {
        // 一次性重置旧版地图几何（dock 变窄后旧位置离 dock 太远）
        val geomV2 = prefs.getBoolean(KEY_GEOM_V2, false)
        Log.d(TAG, "loadGeometry: KEY_GEOM_V2=$geomV2, KEY_GEOMETRY=${prefs.getString(KEY_GEOMETRY, null)}")
        if (!geomV2) {
            prefs.edit { remove(KEY_GEOMETRY); putBoolean(KEY_GEOM_V2, true) }
            Log.d(TAG, "loadGeometry: 首次启动/版本升级，已清除旧几何数据")
        }
        val g = prefs.getString(KEY_GEOMETRY, null)
        if (g != null) {
            val p = g.split(',').mapNotNull { it.toIntOrNull() }
            if (p.size == 4) {
                val c = clampSizeFixed(p[0], p[1], p[2], p[3])
                Log.d(TAG, "loadGeometry: 从 SharedPreferences 读取几何 x=${c[0]} y=${c[1]} w=${c[2]} h=${c[3]}")
                applyGeometry(c[0], c[1], c[2], c[3])
                normalizeVerticalMargins()
                geometryLoaded = true
                return
            }
        }
        // 默认位置：根据屏幕分辨率精确计算，确保悬浮地图和音乐栏都能看到
        // 布局公式（与 MainActivity.syncRightPanel 保持一致）：
        //   屏幕宽度 = 左边距 + 地图宽度 + 间距 + 音乐栏宽度 + 右边距
        //   音乐栏默认 240dp（大于最小 180dp，保证舒适可见）
        val x = dockEdgeX()          // dock 右缘 + 12dp，不遮盖 dock 栏
        val margin = dp(VERTICAL_MARGIN_DP) + floatInsetPx
        val y = margin
        val sw = realScreenW
        val sh = realScreenH
        val density = context.resources.displayMetrics.density
        val musicPanelW = dp(240)   // 音乐栏默认宽度（>180dp 最小阈值，保证可见）
        val gap = dp(12)             // 地图与音乐栏之间的间距
        val rightMargin = dp(8)      // 屏幕右边距（与 rightPanel marginEnd 一致）
        // 地图宽度 = 屏幕宽度 - 左边距 - 间距 - 音乐栏宽度 - 右边距
        val defaultW = (sw - x - gap - musicPanelW - rightMargin).coerceAtLeast(MIN_SIZE)
        // 高度 = 内容区高度 - 上下各(间隙 + inset)，浮窗视觉上与音乐窗口上下边缘对齐
        val defaultH = (contentHeightPx() - 2 * margin).coerceAtLeast(MIN_SIZE)
        Log.d(TAG, "loadGeometry: 使用默认几何 sw=$sw sh=$sh density=$density x=$x y=$y defaultW=$defaultW defaultH=$defaultH (音乐栏应=$musicPanelW)")
        val c = clampSizeFixed(x, y, defaultW, defaultH)
        applyGeometry(c[0], c[1], c[2], c[3])
        geometryLoaded = true
        // 布局完成后再次确认宽度生效（防止 syncRightPanel 在布局测量前覆盖）
        mapPanel.post {
            val lp = mapPanel.layoutParams as FrameLayout.LayoutParams
            if (lp.width != c[2]) {
                Log.d(TAG, "loadGeometry: post 修正宽度 ${lp.width} -> ${c[2]}")
                lp.width = c[2]
                mapPanel.layoutParams = lp
                onGeometryChanged?.invoke()
            }
        }
    }

    /** 强制地图上下边距与音乐窗口对齐（间隙 + 浮窗外扩补偿），保留左右位置和宽度。
     *  用页面实测内容区高度而非物理屏高，否则系统栏显示时地图会溢进状态栏/导航栏。 */
    private fun normalizeVerticalMargins() {
        val lp = mapPanel.layoutParams as FrameLayout.LayoutParams
        val availableH = contentHeightPx()
        val margin = dp(VERTICAL_MARGIN_DP) + floatInsetPx
        val targetTop = margin
        val targetH = (availableH - 2 * margin).coerceAtLeast(MIN_SIZE)
        if (lp.topMargin != targetTop || lp.height != targetH) {
            lp.topMargin = targetTop
            lp.height = targetH
            mapPanel.layoutParams = lp
            onGeometryChanged?.invoke()
        }
    }

    private fun saveGeometry() {
        primeCache()  // 刷新缓存，否则 showFloat 会用旧坐标
        val lp = mapPanel.layoutParams as FrameLayout.LayoutParams
        prefs.edit { putString(KEY_GEOMETRY, "${lp.leftMargin},${lp.topMargin},${lp.width},${lp.height}") }
    }

    /** 分割条拖动完成后保存当前几何（供外部 UI 调用，复用 saveGeometry 逻辑） */
    fun saveGeometryForDivider() = saveGeometry()

    // ==================== 圆角遮罩（外观"悬浮（圆角）"下给外部地图浮窗补圆角）====================
    // 外部地图（高德/百度）的浮窗是独立 APPLICATION_OVERLAY 窗口（FrameLayout + SurfaceView），
    // NUI 无法直接裁剪它的 SurfaceView。这里在浮窗之上再叠一层透明 overlay：把"圆角矩形之外"
    // 的四个角楔形区域用桌面壁纸重绘，视觉上等价于浮窗被裁成圆角（这些区域本来透出的就是壁纸）。
    /** 四个角遮罩窗口（索引 = corner * MASK_LAYERS + layer）。
     *  拆成 4 个小窗（而不是 1 个整窗）：整窗要铺满浮窗、且要做像素级壁纸取样，小窗只需 r×r，
     *  内存/合成开销都可忽略。每个角叠 [MASK_LAYERS] 层的原因见下方常量注释。 */
    private val cornerMaskViews = arrayOfNulls<CornerMaskView>(4 * MASK_LAYERS)
    /** 非位图壁纸（纯色/渐变）按屏幕栅格化的缓存，drawable 换了才重建 */
    private var rasterWallpaper: android.graphics.Bitmap? = null
    private var rasterWallpaperSrc: android.graphics.drawable.Drawable? = null
    /** 圆角遮罩开关（由 MainActivity 按 Dock 形态设置：悬浮圆角=开，贴边矩形=关） */
    private var cornerMaskEnabled = false
    /** 遮罩圆角半径（px），悬浮形态下由 MainActivity 传入 24dp */
    private var cornerMaskRadiusPx = 0
    private var cornerMaskVisible = false
    /** 桌面壁纸 drawable（根布局背景，铺满全屏），由 MainActivity 注入 */
    var wallpaperProvider: (() -> android.graphics.drawable.Drawable?)? = null

    /** Dock 形态变化时调用：enabled=false（贴边矩形）关闭圆角遮罩 */
    fun setCornerMask(enabled: Boolean, radiusPx: Int) {
        cornerMaskEnabled = enabled && radiusPx > 0
        cornerMaskRadiusPx = if (cornerMaskEnabled) radiusPx else 0
        if (!cornerMaskEnabled) removeCornerMask()
        else if (cornerMaskVisible) applyCornerMask()
    }

    /** 圆角半径：未启用（贴边形态）返回 0，表示不做遮罩 */
    private fun cornerRadiusPx(): Int =
        if (cornerMaskEnabled && cornerMaskRadiusPx > 0) cornerMaskRadiusPx else 0

    /** 当前外部浮窗的屏幕矩形（已含 floatInsetPx 外扩）；非悬浮形态 / 几何未就绪 / 未显示时返回 null。
     *  供统一圆角遮罩层（CornerMaskLayer）使用。 */
    fun floatWindowRect(): android.graphics.Rect? {
        if (current?.type != MapSource.Type.EXTERNAL_FLOAT) return null
        if (!floatEnabled) return null
        if (cachedW - cachedX <= 0 || cachedH - cachedY <= 0) return null
        return android.graphics.Rect(
            cachedX - floatInsetPx,
            cachedY - floatInsetPx,
            cachedW + floatInsetPx,
            cachedH + floatInsetPx,
        )
    }

    /** 几何变化后重定位圆角遮罩（拖动/缩放/互换后调用） */
    fun refreshCornerMask() {
        if (cornerMaskVisible) applyCornerMask()
    }

    /** 与分割条同步显隐：非 page0 / 失焦 / 对话框时不显示（遮罩会压在壁纸或图标上） */
    private fun setCornerMaskVisible(visible: Boolean) {
        // 【性能】切页不再 removeView/addView 8 个角窗（跨进程 IPC 会阻塞主线程掉帧）：
        // 仅切换 alpha，窗口常驻 WindowManager。回桌面时 applyCornerMask 刷新位图/位置，
        // 浮窗重建后的置顶由 showFloat 结果回调 / 800ms 兜底的 force 路径处理。
        if (cornerMaskVisible == visible) {
            if (visible) applyCornerMask()
            return
        }
        cornerMaskVisible = visible
        if (!visible) {
            cornerMaskViews.forEach { it?.alpha = 0f }
            return
        }
        // 显示：补建缺失角窗 + 刷新位图/位置（非 force，已有窗不 remove+add）
        applyCornerMask()
        cornerMaskViews.forEach { it?.alpha = 1f }
        // 几何可能未稳定（cachedX/cachedW 仍为 0），与分割条一致做延迟重试
        mapPanel.postDelayed({ if (cornerMaskVisible) { applyCornerMask(); cornerMaskViews.forEach { it?.alpha = 1f } } }, 500)
        mapPanel.postDelayed({ if (cornerMaskVisible) { applyCornerMask(); cornerMaskViews.forEach { it?.alpha = 1f } } }, 1500)
    }

    private fun removeCornerMask() {
        // 仅在 onDestroy / applyCornerMask(force) 时真正移除窗口；切页隐藏走 alpha 切换
        for (i in cornerMaskViews.indices) {
            cornerMaskViews[i]?.let {
                runCatching { wm.removeView(it) }
                it.release()
            }
            cornerMaskViews[i] = null
        }
    }

    /** 创建/重定位四个角窗（外部地图每次 showmap 都可能重建浮窗，需重新 addView 才压得住） */
    private fun applyCornerMask(force: Boolean = false) {
        if (!cornerMaskVisible) return
        val radius = cornerRadiusPx()
        if (radius <= 0) { removeCornerMask(); return }
        // 只有外部地图浮窗（高德）需要补圆角：内嵌 OSM / 外部应用入口卡本身就在圆角卡片内
        if (current?.type != MapSource.Type.EXTERNAL_FLOAT) { removeCornerMask(); return }
        if (!Settings.canDrawOverlays(context)) return
        // 浮窗几何 = mapPanel 四边外扩 floatInsetPx（与 sendFloatBroadcast 一致）
        val x = cachedX - floatInsetPx
        val y = cachedY - floatInsetPx
        val w = (cachedW - cachedX) + floatInsetPx * 2
        val h = (cachedH - cachedY) + floatInsetPx * 2
        if (w <= radius * 2 || h <= radius * 2) return
        // force：浮窗重建/置顶后旧角窗会被压到下面，必须 remove + add 重新置顶
        if (force) removeCornerMask()
        val src = resolveWallpaperBitmap() ?: return
        val left = intArrayOf(x, x + w - radius)
        val top = intArrayOf(y, y + h - radius)
        for (corner in 0 until 4) {
            val cx = left[corner % 2]
            val cy = top[corner / 2]
            val bmp = buildCornerBitmap(src, cx, cy, radius, corner) ?: continue
            for (layer in 0 until MASK_LAYERS) {
                val idx = corner * MASK_LAYERS + layer
                val existing = cornerMaskViews[idx]
                if (existing == null) {
                    val v = CornerMaskView(context)
                    v.setMask(bmp)
                    try {
                        wm.addView(v, cornerMaskLp(cx, cy, radius))
                        cornerMaskViews[idx] = v
                    } catch (e: Exception) {
                        Log.e(TAG, "applyCornerMask: addView FAILED", e)
                        v.setMask(null)
                    }
                } else {
                    // 壁纸/主题/昼夜可能已换，重绘遮罩位图
                    existing.setMask(bmp)
                    val lp = existing.layoutParams as WindowManager.LayoutParams
                    if (lp.x != cx || lp.y != cy || lp.width != radius || lp.height != radius) {
                        lp.x = cx
                        lp.y = cy
                        lp.width = radius
                        lp.height = radius
                        runCatching { wm.updateViewLayout(existing, lp) }
                    }
                }
            }
        }
    }

    /** 角窗 LayoutParams：r×r、不可触摸（不抢地图触摸）；尺寸只覆盖圆角被裁掉的小方块 */
    private fun cornerMaskLp(cx: Int, cy: Int, r: Int) = WindowManager.LayoutParams(
        r, r,
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        this.x = cx
        this.y = cy
        alpha = 1.0f
    }

    /** 生成单个角遮罩位图：先铺该角 r×r 区域的壁纸像素，再把圆角内侧的四分之一圆挖空。
     *  corner：0=左上 1=右上 2=左下 3=右下（与浮窗四个角一一对应）。 */
    private fun buildCornerBitmap(
        src: android.graphics.Bitmap, offX: Int, offY: Int, r: Int, corner: Int,
    ): android.graphics.Bitmap? {
        if (src.isRecycled || src.width < r || src.height < r) return null
        // 贴边保护：浮窗极靠近屏幕边缘时源矩形可能越界，向内平移取样（视觉上不可辨）
        val sx = offX.coerceIn(0, src.width - r)
        val sy = offY.coerceIn(0, src.height - r)
        val out = android.graphics.Bitmap.createBitmap(r, r, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        c.drawBitmap(
            src,
            android.graphics.Rect(sx, sy, sx + r, sy + r),
            android.graphics.Rect(0, 0, r, r),
            android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG),
        )
        // 挖掉圆角内侧的 1/4 圆（Antialias + CLEAR，得到平滑的圆角边缘）
        val rr = r.toFloat()
        val hole = android.graphics.Path()
        when (corner) {
            0 -> {
                hole.arcTo(android.graphics.RectF(0f, 0f, 2 * rr, 2 * rr), 180f, 90f, true)
                hole.lineTo(rr, rr)
            }
            1 -> {
                hole.arcTo(android.graphics.RectF(-rr, 0f, rr, 2 * rr), 270f, 90f, true)
                hole.lineTo(0f, rr)
            }
            2 -> {
                hole.arcTo(android.graphics.RectF(0f, -rr, 2 * rr, rr), 90f, 90f, true)
                hole.lineTo(rr, 0f)
            }
            else -> {
                hole.arcTo(android.graphics.RectF(-rr, -rr, rr, rr), 0f, 90f, true)
                hole.lineTo(0f, 0f)
            }
        }
        hole.close()
        c.drawPath(hole, android.graphics.Paint().apply {
            isAntiAlias = true
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)
        })
        return out
    }

    /** 取当前桌面壁纸的"屏幕像素副本"：把根布局背景 drawable 按屏幕尺寸栅格化后按像素取样。
     *  不能直接用 BitmapDrawable.bitmap：壁纸位图未必与屏幕等大（实测 1920×720 被缩放到
     *  1280×720 的根布局上），直接按屏幕坐标取样会取到错位的位置。 */
    private fun resolveWallpaperBitmap(): android.graphics.Bitmap? {
        val bg = wallpaperProvider?.invoke() ?: return null
        val cached = rasterWallpaper
        if (cached != null && !cached.isRecycled && rasterWallpaperSrc === bg) return cached
        return try {
            val bmp = android.graphics.Bitmap.createBitmap(
                realScreenW, realScreenH, android.graphics.Bitmap.Config.ARGB_8888,
            )
            val c = android.graphics.Canvas(bmp)
            // 用副本绘制，避免改动共享 drawable（根布局）的 bounds
            val d = bg.constantState?.newDrawable(context.resources) ?: bg
            d.setBounds(0, 0, realScreenW, realScreenH)
            d.draw(c)
            if (cached != null && !cached.isRecycled) cached.recycle()
            rasterWallpaper = bmp
            rasterWallpaperSrc = bg
            bmp
        } catch (e: Exception) {
            Log.e(TAG, "resolveWallpaperBitmap failed", e)
            null
        }
    }

    /** 把预生成的角遮罩位图直接贴到窗口上（不做任何额外透明度，避免与地图混色） */
    private inner class CornerMaskView(ctx: Context) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        private var mask: android.graphics.Bitmap? = null

        fun setMask(bmp: android.graphics.Bitmap?) {
            mask = bmp
            invalidate()
        }

        fun release() {
            mask = null
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val b = mask ?: return
            if (b.isRecycled) return
            canvas.drawBitmap(b, 0f, 0f, paint)
        }
    }

    // ==================== 常驻悬浮分割条（类似 iOS 分屏竖条）====================
    // 高德浮窗（TYPE_APPLICATION_OVERLAY）覆盖 mapPanel 右缘，布局内 view 会被其遮挡，
    // 故分割条用独立的悬浮 overlay，z 序高于高德浮窗，常驻显示、可拖动。

    fun showDivider() {
        if (suppressed || cameraOverlayActive) return
        if (dividerShown && dividerOverlay != null) {
            // 已存在：仅更新位置（竖条在高德浮窗外，无需置顶）
            updateDividerPosition()
            return
        }
        if (!Settings.canDrawOverlays(context)) return
        dividerShown = true
        ensureDivider()
        updateDividerPosition()
        // 延迟重试：setupMap 调用时 mapPanel 可能尚未布局完成（loc 异常 → x=-10000），
        // 等布局稳定后再定位一次。
        mapPanel.postDelayed({ updateDividerPosition() }, 500)
        mapPanel.postDelayed({ updateDividerPosition() }, 1500)
    }

    /** 切换分割条可见性：非 page0 时把竖条移出屏幕（x=-10000）并将角窗置透明，
     *  page0 时恢复并定位到音乐栏左缘。
     *  【性能】角窗(8个)走 alpha 切换免 remove/add IPC；竖条单窗 updateViewLayout 移到屏外
     *  （既隐藏又防触摸穿透到其它 App），仅 1 次 IPC，可接受。 */
    fun setDividerVisible(visible: Boolean) {
        // 左右转向盲区期间不显示分割条和圆角遮罩，避免压在原厂摄像头画面上
        val show = visible && !suppressed && !cameraOverlayActive
        setCornerMaskVisible(show)
        if (show) {
            if (dividerOverlay == null) {
                showDivider()
            } else {
                dividerOverlay?.alpha = 1f
                dividerOverlay?.visibility = View.VISIBLE
                dividerShown = true
                updateDividerPosition()
                // bringToFront 延迟到动画结束后（IDLE 回调 / showFloat 结果回调），
                // 避免动画期间 removeView+addView 阻塞主线程
            }
            onDividerVisibilityChanged?.invoke(true)
        } else {
            dividerShown = false
            dividerAdjustActive = false
            // 竖条移出屏幕：既不可见也不拦截触摸（alpha=0 会留下触摸热区穿透到其它 App）
            dividerOverlay?.let {
                val lp = it.layoutParams as WindowManager.LayoutParams
                if (lp.x != -10000) {
                    lp.x = -10000
                    runCatching { wm.updateViewLayout(it, lp) }
                }
            }
            hideDividerIcon()
            onDividerVisibilityChanged?.invoke(false)
        }
    }

    fun hideDivider() {
        setCornerMaskVisible(false)
        dividerShown = false
        dividerAdjustActive = false
        dividerOverlay?.let { runCatching { wm.removeView(it) } }
        dividerOverlay = null
        dividerWhiteLine = null
        hideDividerIcon()
        onDividerVisibilityChanged?.invoke(false)
    }

    fun isDividerShown() = dividerShown

    // ==================== 语音助手唤醒期间让位 ====================
    // 语音助手界面（DuerOS 等）弹出时会被高德浮窗压住，导致用户看不到语音交互界面。
    // 这里在语音唤醒时把浮窗、分割条、圆角遮罩一起收掉，语音结束后按原状态恢复。

    /** 是否因为语音助手唤醒而临时隐藏 */
    private var suspendedForVoice = false
    private var voiceResumeFloat = false
    private var voiceResumeDivider = false

    /**
     * 语音助手被唤醒：临时关闭高德浮窗（含分割条/圆角遮罩）。
     * @return true 表示本次确实隐藏了内容，需要后续 [restoreAfterVoiceAssist]
     */
    fun suspendForVoiceAssist(): Boolean {
        if (suspendedForVoice) return true
        // 自动启动地图回桌面流程中不动，避免打乱 goBackToNui 的恢复节奏
        if (pendingReturnShow) return false
        val wasFloat = floatEnabled
        val wasDivider = dividerShown
        if (!wasFloat && !wasDivider) return false
        suspendedForVoice = true
        voiceResumeFloat = wasFloat
        voiceResumeDivider = wasDivider
        closeFloat()
        setDividerVisible(false)
        return true
    }

    /**
     * 语音助手结束：恢复唤醒前的浮窗/分割条状态。
     * @param allowShow false 时只清状态不重建浮窗（语音结束后没回到桌面，交给下次 onResume 恢复）
     */
    fun restoreAfterVoiceAssist(allowShow: Boolean = true) {
        if (!suspendedForVoice) return
        suspendedForVoice = false
        val needFloat = voiceResumeFloat
        val needDivider = voiceResumeDivider
        voiceResumeFloat = false
        voiceResumeDivider = false
        if (!allowShow || suppressed) return
        if (needFloat) {
            // closeFloat 已把 floatEnabled 置 false，必须走 force 重建而不是 resumeFloat
            showFloat(force = true)
        }
        if (needDivider) setDividerVisible(true)
    }

    /** 语音隐藏期间（用于外部判断，例如避免 onResume 把浮窗又拉回来） */
    fun isSuspendedForVoice(): Boolean = suspendedForVoice

    private fun ensureDivider() {
        if (dividerOverlay != null) return
        val barW = dp(DIVIDER_BAR_W_DP)
        val bar = FrameLayout(context).apply {
            // 触摸热区保持全透明：此前有 13% 黑底（0x22000000）"提示可拖动区域"，
            // 但浅色模式下它是地图与音乐栏交界处一条明显的竖向暗带（被误认为阴影）。
            // 可视提示由中央灰色细条承担，热区本身不需要可见。
            addView(View(context), FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(View(context).apply {
                // 用代码创建细条背景，避免 release 下 getIdentifier 找不到 drawable
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(3).toFloat()
                    setColor(0xE6AAAAAA.toInt())   // 灰色（原白色太扎眼）
                }
            }, FrameLayout.LayoutParams(
                dp(6),
                dp(120),
                Gravity.CENTER_VERTICAL,
            ).apply {
                // 竖条整体（触摸热区）中心贴音乐栏左缘，保证大部分落在高德浮窗右侧可点；
                // 白色细条左移半个间隙并补偿高德浮窗外扩的 4px，使其对齐
                // "地图浮窗右缘 ~ 音乐栏左缘" 之间可见间隙的中央。
                // swapped 模式（音乐栏在左）下白线位置由 updateDividerPosition 动态计算。
                val whiteW = dp(6)
                val overhangDp = (4 / context.resources.displayMetrics.density).toInt()
                leftMargin = barW / 2 - whiteW / 2 - dp(MUSIC_GAP_DP) / 2 + overhangDp / 2
            })
        }
        // 保留白线引用：swapped 切换时 updateDividerPosition 需动态改其 leftMargin
        dividerWhiteLine = (bar.getChildAt(1))
        val lp = WindowManager.LayoutParams(
            barW,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        lp.width = barW
        lp.height = realScreenH
        bar.setOnTouchListener(dividerTouch)
        try {
            wm.addView(bar, lp)
            dividerOverlay = bar
        } catch (e: Exception) {
            Log.e(TAG, "ensureDivider: addView FAILED", e)
            dividerOverlay = null
        }
    }

    /** 把分割条重新 addView 置顶（高德浮窗同为 TYPE_APPLICATION_OVERLAY、后加会在上）。
     *  切回桌面/拖动前调用，确保分割条悬浮于地图浮窗之上可见可拖。
     *  【性能】removeView+addView 是双重跨进程 IPC，切页动画结束时多个调用点（onPageSelected、
     *  postDelayed、IDLE refresh）会反复触发；加 500ms 限频合并，避免车机主线程被 IPC 阻塞导致动画掉帧。 */
    private var lastBringDividerTs = 0L
    private fun bringDividerToFront() {
        val bar = dividerOverlay ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastBringDividerTs < 500) return
        lastBringDividerTs = now
        val oldLp = bar.layoutParams as WindowManager.LayoutParams
        runCatching { wm.removeView(bar) }
        val lp = WindowManager.LayoutParams(oldLp.width, oldLp.height, oldLp.type,
            oldLp.flags, oldLp.format).apply {
            gravity = oldLp.gravity; x = oldLp.x; y = oldLp.y
        }
        runCatching { wm.addView(bar, lp) }
    }

    /** 分割条贴音乐栏左缘（地图与音乐栏的实际边界），用屏幕坐标定位。
     *  注意：竖条中央对齐 musicLeft，白色细条（固定偏移）恰好落在高德浮窗右缘之外；
     *  铺满（音乐栏隐藏）时白线落在 [浮窗右缘, 屏幕右缘] 的空隙中央，热区部分探出屏外。 */
    private fun updateDividerPosition() {
        val bar = dividerOverlay ?: return
        // 已隐藏（非桌面页/退到后台）时不再定位，否则任何几何刷新都会把它拉回屏幕
        if (!dividerShown) return
        val lp = bar.layoutParams as WindowManager.LayoutParams
        val loc = IntArray(2)
        mapPanel.getLocationOnScreen(loc)
        val sw = realScreenW
        // mapPanel 只在桌面页存在且布局正常；非桌面页（负一屏/应用列表）mapPanel 不可见，
        // getLocationOnScreen 返回异常（0 或屏幕外），此时把分割条移出屏幕。
        if (loc[0] <= 0 || loc[0] >= sw || mapPanel.width <= 0) {
            if (lp.x != -10000) {
                lp.x = -10000
                runCatching { wm.updateViewLayout(bar, lp) }
            }
            // 翻页过渡中（页面还在滑动、未落位）loc 会短暂异常；此时若不做延迟重试，
            // 竖条会永远停在 -10000，回到桌面也不出现。落位后（600ms）再定位一次；
            // 仍异常（非桌面页已隐藏 → dividerShown=false）时重试会自动空转，不会死循环。
            bar.removeCallbacks(dividerLocateRetry)
            bar.postDelayed(dividerLocateRetry, 600)
            return
        }
        val gap = dp(MUSIC_GAP_DP)
        // 竖条中央对齐"音乐栏与地图的边界"：正常模式 = mapPanel 右缘 + gap；互换模式 = mapPanel 左缘 - gap。
        // 不能钳制到屏内：铺满时若钳制，白线会被拉进高德浮窗内部造成重叠；热区探出屏外无碍触摸。
        val boundary = if (swapped) loc[0] - gap else loc[0] + mapPanel.width + gap
        val targetX = (boundary - lp.width / 2).coerceAtLeast(0)
        if (lp.x != targetX) {
            lp.x = targetX
            runCatching { wm.updateViewLayout(bar, lp) }
        }
        // 白线水平位置：白线应落在地图与音乐栏之间的可见间隙正中（相对热区的 leftMargin）。
        // 正常模式：间隙 = 浮窗右缘(卡右+4) ~ 面板左缘(卡右+12)，中心 = 卡右+8 = +gap/2 + 2；
        // 互换模式：间隙 = 面板右缘(卡左-12) ~ 浮窗左缘(卡左-4)，中心 = 卡左-8 = -gap/2 - 2。
        dividerWhiteLine?.let { wl ->
            val wlLp = wl.layoutParams as FrameLayout.LayoutParams
            val whiteW = dp(6)
            val lineCenterAbs = if (swapped) {
                loc[0] - gap / 2 - 2
            } else {
                loc[0] + mapPanel.width + gap / 2 + 2
            }
            val wantMargin = (lineCenterAbs - targetX - whiteW / 2).coerceAtLeast(0)
            if (wlLp.leftMargin != wantMargin) {
                wlLp.leftMargin = wantMargin
                wl.layoutParams = wlLp
            }
        }
    }

    /** 拖动分割条 → 调整地图宽度（高度不变），音乐栏宽度由外部 syncRightPanel 联动。
     *  长按（或按下即拖动）进入调整模式：先隐藏地图浮窗、只显示绑定地图应用图标，
     *  拖动过程实时改宽度，松手保存几何并恢复地图浮窗。 */
    private val dividerTouch = View.OnTouchListener { bar, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 注意：不能在 DOWN 里 removeView/addView 分割条（置顶会中断触摸流，
                // 后续 MOVE 会被派发给下层 ViewPager 导致误切页）。置顶只发生在非触摸时机。
                dividerTouching = true
                onDividerInteract?.invoke()
                val lpDown = mapPanel.layoutParams as FrameLayout.LayoutParams
                dividerStartX = e.rawX
                dividerStartMapW = lpDown.width
                dividerStartLeft = lpDown.leftMargin
                dividerStartRight = lpDown.leftMargin + lpDown.width
                dividerLastMoveX = e.rawX
                // 起点已是铺满状态（音乐栏隐藏、地图占满）时保持吸附，避免一按下就抖动
                // 正常模式吸附右端（宽度=limitW）；互换模式吸附左端（leftMargin=左边距）
                dividerSnappedRight = if (swapped) {
                    dividerStartLeft <= dockEdgeX() + 1
                } else {
                    val limitW0 = mapRightLimit() - lpDown.leftMargin
                    dividerStartMapW >= limitW0 - 1
                }
                longPressPending = true
                bar.removeCallbacks(longPressRunnable)
                bar.postDelayed(longPressRunnable, LONG_PRESS_MS)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                // 长按前就开始移动（快速拖动）→ 同样进入调整模式
                onDividerInteract?.invoke()
                if (!dividerAdjustActive && longPressPending) enterDividerAdjust()
                if (dividerAdjustActive) {
                    val lp = mapPanel.layoutParams as FrameLayout.LayoutParams
                    if (swapped) {
                        // ===== 互换模式：音乐栏在左，地图在右。拖动手条改变地图左缘（左Margin），右缘固定。 =====
                        val leftEdge = dockEdgeX()   // 左侧可用边界：dock 右侧（铺满/音乐栏贴边都不能压 dock）
                        // 还能容下音乐栏时的最大 mapLeft：leftEdge + gap + minPanel
                        val keepPanelMaxLeft = leftEdge + dp(MUSIC_GAP_DP) + dp(MUSIC_PANEL_MIN_WIDTH_DP)
                        var newLeft = dividerStartLeft + (e.rawX - dividerStartX).toInt()
                        if (dividerSnappedRight) {
                            // 已吸附铺满：保持铺满，明确向右拖过阈值才退出（滞回，防手指抖动来回跳）
                            if (e.rawX - dividerStartX > snapExitThreshold) {
                                dividerSnappedRight = false
                                newLeft = keepPanelMaxLeft
                                dividerStartLeft = keepPanelMaxLeft
                                dividerStartX = e.rawX
                            } else {
                                newLeft = leftEdge
                            }
                        } else if (e.rawX < dividerLastMoveX && newLeft < keepPanelMaxLeft) {
                            // 向左拖且会挤掉音乐栏 → 吸附铺满
                            dividerSnappedRight = true
                            newLeft = leftEdge
                            dividerStartLeft = leftEdge
                            dividerStartX = e.rawX
                        }
                        dividerLastMoveX = e.rawX
                        newLeft = newLeft.coerceIn(leftEdge, dividerStartRight - MIN_SIZE)
                        val newW = dividerStartRight - newLeft
                        if (newLeft != lp.leftMargin) {
                            applyGeometry(newLeft, null, newW, null)
                            updateDividerPosition()
                            updateDividerIconPosition()
                        }
                    } else {
                        // ===== 正常模式：地图在左，音乐栏在右。拖动手条改变地图宽度，左缘固定。 =====
                        // 地图右缘上限（音乐栏隐藏后地图可铺满到这里；已扣除竖条所需右侧预留）
                        val limitW = (mapRightLimit() - lp.leftMargin).coerceAtLeast(MIN_SIZE)
                        // 还能容下音乐栏时的地图最大宽度，超过就会被 syncRightPanel 判定为"音乐栏太窄"而隐藏
                        val keepPanelMaxW = (limitW - dp(MUSIC_GAP_DP) - dp(MUSIC_PANEL_MIN_WIDTH_DP))
                            .coerceAtLeast(MIN_SIZE)
                        var newW = dividerStartMapW + (e.rawX - dividerStartX).toInt()
                        if (dividerSnappedRight) {
                            // 已吸附铺满：保持铺满，明确向左拖过阈值才退出（滞回，防手指抖动来回跳）。
                            // 退出时直接落到"音乐栏刚好还能显示"的宽度（而不是让地图缩到中间、音乐栏还没
                            // 回来的空白区），并重置基准，之后继续向左拖就是平滑收缩、音乐栏同步变宽。
                            if (dividerStartX - e.rawX > snapExitThreshold) {
                                dividerSnappedRight = false
                                newW = keepPanelMaxW
                                dividerStartMapW = keepPanelMaxW
                                dividerStartX = e.rawX
                            } else {
                                newW = limitW
                            }
                        } else if (e.rawX > dividerLastMoveX && newW > keepPanelMaxW) {
                            // 向右拖且会挤掉音乐栏 → 吸附铺满。必须在这里一步到位：
                            // syncRightPanel 会一边隐藏音乐栏一边把地图拉满，慢拖时和拖动逐帧互相打架，
                            // 结果就是"音乐栏没了但右边留空、还拖不动"。吸附后重置基准，退出吸附不跳变。
                            dividerSnappedRight = true
                            newW = limitW
                            dividerStartMapW = limitW
                            dividerStartX = e.rawX
                        }
                        dividerLastMoveX = e.rawX
                        newW = newW.coerceIn(MIN_SIZE, limitW)
                        if (newW != lp.width) {
                            lp.width = newW
                            mapPanel.layoutParams = lp
                            applyGeometry(null, null, newW, null)
                            updateDividerPosition()
                            updateDividerIconPosition()
                        }
                    }
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                bar.removeCallbacks(longPressRunnable)
                longPressPending = false
                dividerTouching = false
                if (dividerAdjustActive) exitDividerAdjust()
                // 松手后再触发一次几何回调：此时布局已稳定，音乐浮窗按最终几何重发一次
                onGeometryChanged?.invoke()
                // 松手后高德浮窗会重新出现（后加在竖条之上），延迟把竖条置顶回来，
                // 保证下一次还能在浮窗之上抓到竖条。
                bar.postDelayed({ if (!dividerTouching && !dividerAdjustActive) bringDividerToFront() }, 350)
                true
            }
            else -> false
        }
    }

    /** 进入调整模式：隐藏地图浮窗（拖动过程不实时渲染地图、性能优先），显示绑定地图应用图标占位 */
    private fun enterDividerAdjust() {
        if (dividerAdjustActive) return
        dividerAdjustActive = true
        closeFloat()
        showDividerIcon()
    }

    /** 退出调整模式：隐藏图标、保存新几何、恢复地图浮窗 */
    private fun exitDividerAdjust() {
        if (!dividerAdjustActive) return
        dividerAdjustActive = false
        hideDividerIcon()
        saveGeometryForDivider()
        // 快速拖动松手后，最后一帧的联动（音乐栏宽度/浮窗几何）可能停在中途状态
        //（表现为地图与音乐栏之间露出一截间隙，切页/时间刷新后才恢复）。
        // 主动刷新两次兜底：post 等布局完成后刷新一次，300ms 后再刷一次，
        // 等价于用户手动"切一下 page / 等时间更新"的恢复效果。
        mapPanel.post {
            if (dividerAdjustActive) return@post
            primeCache()
            showFloat()
            onGeometryChanged?.invoke()
        }
        mapPanel.postDelayed({
            if (!dividerAdjustActive) onGeometryChanged?.invoke()
        }, 300)
    }

    /** 调整模式期间在地图区域中央显示绑定地图应用的图标（悬浮 overlay）。
     *  直接铺满图标本体，不套白色卡片——套卡片会让图标显得很小、外圈多一个矩形。 */
    private fun showDividerIcon() {
        if (iconOverlay != null) return
        val icon = current?.icon ?: return
        val view = ImageView(context).apply {
            setImageDrawable(icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val size = dp(DIVIDER_ICON_DP)
        val lp = WindowManager.LayoutParams(
            size, size,
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
        }
        runCatching { wm.addView(view, lp) }
            .onFailure { Log.e(TAG, "addView divider icon failed", it); return }
        iconOverlay = view
        updateDividerIconPosition()
    }

    /** 图标保持在地图区域中央（拖动中地图变宽/变窄时跟随居中） */
    private fun updateDividerIconPosition() {
        val icon = iconOverlay ?: return
        val lp = icon.layoutParams as WindowManager.LayoutParams
        val loc = IntArray(2)
        mapPanel.getLocationOnScreen(loc)
        if (loc[0] <= 0 || loc[0] >= realScreenW || mapPanel.width <= 0) return
        lp.x = loc[0] + (mapPanel.width - lp.width) / 2
        lp.y = loc[1] + (mapPanel.height - lp.height) / 2
        runCatching { wm.updateViewLayout(icon, lp) }
    }

    private fun hideDividerIcon() {
        iconOverlay?.let { runCatching { wm.removeView(it) } }
        iconOverlay = null
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "MapHost"
        private const val PREFS = "nui_map"
        private const val KEY_SOURCE = "float_map_source_id"
        private const val KEY_GEOMETRY = "map_geometry"
        private const val KEY_GEOM_V2 = "geometry_v2" // 新版几何标记（dock 变窄后重置旧位置）
        private const val KEY_SWAPPED = "map_swapped"   // 地图与音乐栏左右位置是否互换
        private const val EDGE_ZONE_DP = 28   // 右/下边缘把手宽度
        private val MIN_SIZE = 240 // px，缩放下限
        /** 长按分割条进入调整模式（隐藏地图、显示图标）的阈值 */
        private const val LONG_PRESS_MS = 500L
        /** 调整模式下地图区域中央显示的地图应用图标尺寸（dp） */
        private const val DIVIDER_ICON_DP = 96
        /** autoLaunch 是否已执行过——静态变量，防止 Activity 重建导致重复启动外部地图 */
        private var autoLaunched = false
        /** 右侧音乐栏最小宽度（dp）：低于此值音乐栏整体消失，地图吸附到最右端 */
        private const val MUSIC_PANEL_MIN_WIDTH_DP = 180
        /** 地图与音乐栏之间的间距（dp），与 MainActivity.syncRightPanel 保持一致 */
        private const val MUSIC_GAP_DP = 12
        /** 悬浮地图距内容区上下边缘的视觉间隙（dp）：与右侧音乐窗口面板的 marginTop/Bottom 一致（8dp）。
         *  浮窗比卡片外扩 floatInsetPx，故卡片边距 = 该值 + floatInsetPx，保证浮窗可见间隙正好 8dp。 */
        private const val VERTICAL_MARGIN_DP = 8
        /** 分割条触摸热区宽度（dp），与 ensureDivider 中 barW 保持一致 */
        private const val DIVIDER_BAR_W_DP = 28
        /** 每个圆角的遮罩层数。不可触摸（FLAG_NOT_TOUCHABLE）的 overlay 在部分 ROM（实测
         *  BlueStacks / Android 13）上会被系统把窗口 alpha 压到 0.8，导致角部壁纸与地图混色
         *  （0.8×壁纸 + 0.2×地图）。叠 2 层 → 0.96，肉眼已不可辨；真机若 alpha=1.0，
         *  两层完全重合，无任何副作用（切不可改成"可触摸窗口"来换 alpha=1.0，那会挡住地图角上的按钮）。 */
        private const val MASK_LAYERS = 2

        /** MainActivity.onNewIntent 识别地图自动返回的 Intent 标记 */
        const val EXTRA_AUTO_BACK = "nui_auto_back"

        /** 从 prefs 直接读取当前绑定的外部地图应用包名（不需要 MapHost 实例初始化，首次渲染即可用） */
        fun currentMapPackage(context: Context): String? = MapBinding.boundPackage(context)
    }
}
