package com.nui.launcher.settings

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.nui.launcher.R
import com.nui.launcher.UiTheme
import com.nui.launcher.car.CarProps
import com.nui.launcher.car.CarStateVoice
import com.nui.launcher.car.UsbPhoneAutoPower
import com.nui.launcher.music.MusicHost
import com.nui.launcher.weather.WeatherFetcher
import com.nui.launcher.voice.NuiTts

/** 桌面设置：右侧滑入面板（CarPlay 风格，dock 栏始终可见） */
class SettingsDialog(context: Context) : Dialog(context) {

    companion object {
        private val UI_HANDLER = android.os.Handler(android.os.Looper.getMainLooper())
    }

    private lateinit var recordList: LinearLayout
    private lateinit var seekLyricAlpha: SeekBar
    private lateinit var tvLyricAlphaValue: TextView
    private lateinit var tvLyricTitle: TextView
    private lateinit var tabMusic: TextView
    private lateinit var tabSteering: TextView
    private lateinit var tabAppearance: TextView
    private lateinit var tabWallpaper: TextView
    private lateinit var tabVoice: TextView
    private lateinit var tabMap: TextView
    private lateinit var tabApps: TextView
    private lateinit var tabAbout: TextView
    private lateinit var panelMusic: View
    private lateinit var panelSteering: View
    private lateinit var panelAppearance: View
    private lateinit var panelWallpaper: View
    private lateinit var panelVoice: View
    private lateinit var panelMap: View
    private lateinit var panelApps: View
    private lateinit var panelAbout: View
    private lateinit var edMapLaunch: EditText
    private lateinit var edMapReturn: EditText
    private lateinit var edMusicLaunch: EditText
    private lateinit var edMusicReturn: EditText
    private lateinit var edSummerSteps: EditText
    private lateinit var edSummerHold: EditText
    private lateinit var edSummerGap: EditText
    private lateinit var tvMapAppValue: TextView
    private lateinit var checkSystem: TextView
    private lateinit var checkDark: TextView
    private lateinit var checkLight: TextView
    private lateinit var tvOptSystem: TextView
    private lateinit var tvOptDark: TextView
    private lateinit var tvOptLight: TextView
    private lateinit var checkDockEdge: TextView
    private lateinit var checkDockFloat: TextView
    private lateinit var tvOptDockEdge: TextView
    private lateinit var tvOptDockFloat: TextView
    private lateinit var optStatusBar: View
    private lateinit var tvOptStatusBar: TextView
    private lateinit var checkStatusBar: TextView
    private lateinit var optSystemDock: View
    private lateinit var tvOptSystemDock: TextView
    private lateinit var checkSystemDock: TextView
    private lateinit var tvSystemDockHint: TextView
    private lateinit var tvDockIconTitle: TextView
    private lateinit var seekDockIcon: SeekBar
    private lateinit var tvDockIconValue: TextView
    private lateinit var seekUiDpi: SeekBar
    private lateinit var tvUiDpiValue: TextView
    private lateinit var seekAppIcon: SeekBar
    private lateinit var tvAppIconValue: TextView
    private lateinit var tvAppIconTitle: TextView
    private lateinit var tvOptVoiceFemale: TextView
    private lateinit var checkVoiceFemale: TextView
    private lateinit var tvOptVoiceMale: TextView
    private lateinit var checkVoiceMale: TextView
    private lateinit var tvAboutPin: TextView
    private lateinit var tvAboutSn: TextView
    private lateinit var tvAutoCloseWindowsStatus: TextView
    private lateinit var tvCarplayAutoUsbStatus: TextView
    private lateinit var edGearVoiceP: EditText
    private lateinit var edGearVoiceD: EditText
    private lateinit var edGearVoiceN: EditText
    private lateinit var edGearVoiceR: EditText
    private lateinit var edTurnVoiceLeft: EditText
    private lateinit var edTurnVoiceRight: EditText
    private lateinit var tvGearAudioP: TextView
    private lateinit var tvGearAudioD: TextView
    private lateinit var tvGearAudioN: TextView
    private lateinit var tvGearAudioR: TextView
    private lateinit var tvAutoHoldVoiceStatus: TextView
    private lateinit var edAutoHoldVoiceText: EditText
    private lateinit var tvAutoHoldAudio: TextView
    private lateinit var tvTurnAudioLeft: TextView
    private lateinit var tvTurnAudioRight: TextView

    private val voiceModeButtons = LinkedHashMap<String, TextView>()
    private val voiceModeLabels = HashMap<String, String>()

    private data class DoorVoiceViews(
        val id: String,
        val label: TextView,
        val edit: EditText,
        val selector: TextView
    )
    private val doorVoiceViews = mutableListOf<DoorVoiceViews>()
    private var systemIdsLoading = false
    /** 正在用代码回填车控语音输入框（避免触发 TextWatcher 把预置兜底文字写进用户配置） */
    private var updatingCarVoiceUi = false

    /** 系统 TTS 男声可用性：null=引擎未就绪（未知），false=不支持（置灰），true=支持 */
    private var voiceMaleSupported: Boolean? = null

    /** 系统 TTS 引擎可用性：null=未知，false=不可用，true=可用（用于 applySettingsTheme 统一上色） */
    private var voiceSystemAvailable: Boolean? = null

    /** 引擎初始化轮询计数（上限 12 次 × 500ms = 6s，超时按不可用处理） */
    private var voiceSupportRetries = 0
    private lateinit var optWallpaperDay: View
    private lateinit var optWallpaperNight: View
    private lateinit var optWallpaperMinusDay: View
    private lateinit var optWallpaperMinusNight: View
    private lateinit var optWallpaperMinusRandom: View
    private lateinit var tvWallpaperDayStatus: TextView
    private lateinit var tvWallpaperNightStatus: TextView
    private lateinit var tvWallpaperMinusDayStatus: TextView
    private lateinit var tvWallpaperMinusRandomStatus: TextView
    private lateinit var tvWallpaperMinusNightStatus: TextView
    private lateinit var tvWallpaperHint: TextView

    // 负一屏分组：闲置自动进入开关、闲置等待时间
    private lateinit var optAutoMinus: View
    private lateinit var checkAutoMinus: View
    private lateinit var optAutoMinusMinutes: View
    private lateinit var tvAutoMinusMinutesValue: TextView

    /** 负一屏偏好（大号时钟 / 闲置自动进入 / 等待时间）变化后，由宿主刷新负一屏与空闲计时 */
    var onMinusPrefsChanged: (() -> Unit)? = null

    /** 壁纸槽位是否已设置（由 MainActivity 注入，读 WallpaperController 状态） */
    var wallpaperHasCustom: ((com.nui.launcher.WallpaperController.Slot) -> Boolean)? = null

    /** 壁纸槽位显示文件名（由 MainActivity 注入，未设置返回 null） */
    var wallpaperDisplayName: ((com.nui.launcher.WallpaperController.Slot) -> String?)? = null

    /** 当前绑定的悬浮地图名称（由 MainActivity 注入） */
    var mapLabelProvider: (() -> String?)? = null

    /** 点击"绑定地图应用"（由 MainActivity 注入，弹出地图选择器） */
    var onPickMap: (() -> Unit)? = null

    /** 点击壁纸槽位（由 MainActivity 注入，弹出该槽位的壁纸菜单） */
    var onWallpaperPick: ((com.nui.launcher.WallpaperController.Slot) -> Unit)? = null

    /** 对话框内有触摸事件时回调（MainActivity 用来重置闲置计时） */
    var onUserTouch: (() -> Unit)? = null

    /** 点击负一屏白天/晚上壁纸行：由宿主弹菜单（true=白天，false=晚上） */
    var onMinusWallpaperPick: ((day: Boolean) -> Unit)? = null

    /** 负一屏指定槽位壁纸状态文字（由 MainActivity 注入，"跟随桌面/已设置"） */
    var minusWallpaperStatus: ((day: Boolean) -> String)? = null
    /** 负一屏随机壁纸状态文字（文件夹名 / 未启用） */
    var minusRandomStatus: (() -> String)? = null
    /** 点击"负一屏随机壁纸"行：弹选择/更换/关闭菜单 */
    var onMinusRandomPick: (() -> Unit)? = null

    /** 「音乐悬浮显示」开关变化（由 MainActivity 注入，立即同步音乐浮窗） */
    var onMusicFloatChanged: (() -> Unit)? = null

    private var currentTab = 0

    /** 弹窗窗口焦点监听（用于系统栏标志重设，API<26 用 ViewTreeObserver） */
    private var windowFocusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null

    init {
        setContentView(R.layout.activity_settings)
        setCanceledOnTouchOutside(true)

        findViewById<View>(R.id.btnBack).setOnClickListener { dismiss() }
        findViewById<View>(R.id.btnAdd).setOnClickListener { startEdit(null) }
        recordList = findViewById(R.id.recordList)
        seekLyricAlpha = findViewById(R.id.seekLyricAlpha)
        tvLyricAlphaValue = findViewById(R.id.tvLyricAlphaValue)
        tvLyricTitle = findViewById(R.id.tvLyricTitle)
        tabMusic = findViewById(R.id.tabMusic)
        tabSteering = findViewById(R.id.tabSteering)
        tabAppearance = findViewById(R.id.tabAppearance)
        tabWallpaper = findViewById(R.id.tabWallpaper)
        tabVoice = findViewById(R.id.tabVoice)
        tabMap = findViewById(R.id.tabMap)
        tabApps = findViewById(R.id.tabApps)
        tabAbout = findViewById(R.id.tabAbout)
        panelMusic = findViewById(R.id.panelMusic)
        panelSteering = findViewById(R.id.panelSteering)
        panelAppearance = findViewById(R.id.panelAppearance)
        panelWallpaper = findViewById(R.id.panelWallpaper)
        panelVoice = findViewById(R.id.panelVoice)
        panelMap = findViewById(R.id.panelMap)
        panelApps = findViewById(R.id.panelApps)
        panelAbout = findViewById(R.id.panelAbout)
        edMapLaunch = findViewById(R.id.edMapLaunch)
        edMapReturn = findViewById(R.id.edMapReturn)
        edMusicLaunch = findViewById(R.id.edMusicLaunch)
        edMusicReturn = findViewById(R.id.edMusicReturn)
        edSummerSteps = findViewById(R.id.edSummerSteps)
        edSummerHold = findViewById(R.id.edSummerHold)
        edSummerGap = findViewById(R.id.edSummerGap)
        tvMapAppValue = findViewById(R.id.tvMapAppValue)
        tvCarplayAutoUsbStatus = findViewById(R.id.tvCarplayAutoUsbStatus)
        edGearVoiceP = bindGearVoiceField(R.id.edGearVoiceP, "P")
        edGearVoiceD = bindGearVoiceField(R.id.edGearVoiceD, "D")
        edGearVoiceN = bindGearVoiceField(R.id.edGearVoiceN, "N")
        edGearVoiceR = bindGearVoiceField(R.id.edGearVoiceR, "R")
        edTurnVoiceLeft = bindTurnVoiceField("turn_left_edit", "left")
        edTurnVoiceRight = bindTurnVoiceField("turn_right_edit", "right")
        tvAutoHoldVoiceStatus = findViewById(R.id.tvAutoHoldVoiceStatus)
        edAutoHoldVoiceText = findViewById(R.id.edAutoHoldVoiceText)
        tvGearAudioP = findViewById(R.id.tvGearAudioP)
        tvGearAudioD = findViewById(R.id.tvGearAudioD)
        tvGearAudioN = findViewById(R.id.tvGearAudioN)
        tvGearAudioR = findViewById(R.id.tvGearAudioR)
        tvAutoHoldAudio = findViewById(R.id.tvAutoHoldAudio)
        tvTurnAudioLeft = addTurnAudioSelector("left", edTurnVoiceLeft)
        tvTurnAudioRight = addTurnAudioSelector("right", edTurnVoiceRight)
        bindAutoHoldVoiceField()
        setupGearAudioSelector(tvGearAudioP, "P")
        setupGearAudioSelector(tvGearAudioD, "D")
        setupGearAudioSelector(tvGearAudioN, "N")
        setupGearAudioSelector(tvGearAudioR, "R")
        setupAutoHoldAudioSelector(tvAutoHoldAudio)
        for (id in CarStateVoice.DOOR_VOICE_IDS) {
            val label = findViewByTag("door_label_$id") as? TextView ?: continue
            val et = findViewByTag("door_edit_$id") as? EditText ?: continue
            val selector = findViewByTag("door_audio_$id") as? TextView ?: continue
            bindDoorVoiceField(et, id)
            setupDoorAudioSelector(selector, id)
            doorVoiceViews += DoorVoiceViews(id, label, et, selector)
        }
        initVoiceModeSelectors()
        // 档位 / 车门语音子折叠：默认收起，点击标题行展开或收起设置项
        setupCollapsibleSection(
            "gear_header", "gear_body", "gear_toggle",
            R.string.gear_voice_expand, R.string.gear_voice_collapse
        )
        setupCollapsibleSection(
            "door_header", "door_body", "door_toggle",
            R.string.door_voice_expand, R.string.door_voice_collapse
        )
        setupCollapsibleSection(
            "turn_header", "turn_body", "turn_toggle",
            R.string.turn_voice_expand, R.string.turn_voice_collapse
        )
        findViewById<View>(R.id.tvVoiceModeTts).setOnClickListener {
            selectVoiceMode(CarStateVoice.VOICE_MODE_TTS)
        }
        findViewById<View>(R.id.tvVoiceModeAudio).setOnClickListener {
            selectVoiceMode(CarStateVoice.VOICE_MODE_AUDIO)
        }
        findViewById<View>(R.id.tvVoiceModeOff).setOnClickListener {
            selectVoiceMode(CarStateVoice.VOICE_MODE_OFF)
        }
        findViewById<View>(R.id.btnResetGearVoice).setOnClickListener {
            val appCtx = context.applicationContext
            edGearVoiceP.setText(CarStateVoice.defaultGearVoiceText("P"))
            edGearVoiceD.setText(CarStateVoice.defaultGearVoiceText("D"))
            edGearVoiceN.setText(CarStateVoice.defaultGearVoiceText("N"))
            edGearVoiceR.setText(CarStateVoice.defaultGearVoiceText("R"))
            for (gear in listOf("P", "D", "N", "R")) {
                CarStateVoice.setItemVoiceMode(
                    appCtx, CarStateVoice.gearVoiceId(gear), CarStateVoice.VOICE_MODE_TTS
                )
                CarStateVoice.clearGearCustomAudio(appCtx, gear)
            }
            applyCarVoiceAvailability()
            android.widget.Toast.makeText(
                context, context.getString(R.string.gear_voice_reset_done),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        (findViewByTag("door_reset") as? TextView)?.setOnClickListener {
            val appCtx = context.applicationContext
            for (f in doorVoiceViews) {
                f.edit.setText(CarStateVoice.defaultDoorVoiceText(f.id))
                CarStateVoice.setItemVoiceMode(
                    appCtx, CarStateVoice.doorVoiceId(f.id), CarStateVoice.VOICE_MODE_TTS
                )
                CarStateVoice.clearDoorCustomAudio(appCtx, f.id)
            }
            applyCarVoiceAvailability()
            android.widget.Toast.makeText(
                context, context.getString(R.string.door_voice_reset_done),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        (findViewByTag("turn_reset") as? TextView)?.setOnClickListener {
            val appCtx = context.applicationContext
            CarStateVoice.setTurnVoiceEnabled(appCtx, false)
            for (dir in listOf("left", "right")) {
                CarStateVoice.setItemVoiceMode(
                    appCtx, CarStateVoice.turnVoiceId(dir), CarStateVoice.VOICE_MODE_OFF
                )
                CarStateVoice.clearTurnCustomAudio(appCtx, dir)
            }
            CarStateVoice.setTurnVoiceText(appCtx, "left", CarStateVoice.DEFAULT_TURN_VOICE_LEFT)
            CarStateVoice.setTurnVoiceText(appCtx, "right", CarStateVoice.DEFAULT_TURN_VOICE_RIGHT)
            updatingCarVoiceUi = true
            edTurnVoiceLeft.setText(CarStateVoice.DEFAULT_TURN_VOICE_LEFT)
            edTurnVoiceRight.setText(CarStateVoice.DEFAULT_TURN_VOICE_RIGHT)
            updatingCarVoiceUi = false
            applyCarVoiceAvailability()
            android.widget.Toast.makeText(
                context, context.getString(R.string.turn_voice_reset_done),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        (findViewByTag("turn_enable_row") as? View)?.setOnClickListener {
            val appCtx = context.applicationContext
            val next = !CarStateVoice.isTurnVoiceEnabled(appCtx)
            CarStateVoice.setTurnVoiceEnabled(appCtx, next)
            applyCarVoiceAvailability()
            android.widget.Toast.makeText(
                context,
                context.getString(if (next) R.string.turn_voice_on else R.string.turn_voice_off),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<View>(R.id.btnResetAutoHoldVoice).setOnClickListener {
            val appCtx = context.applicationContext
            edAutoHoldVoiceText.setText(CarStateVoice.DEFAULT_AUTO_HOLD_VOICE_TEXT)
            CarStateVoice.setAutoHoldVoiceEnabled(appCtx, true)
            CarStateVoice.setItemVoiceMode(
                appCtx, CarStateVoice.AUTO_HOLD_VOICE_ID, CarStateVoice.VOICE_MODE_TTS
            )
            CarStateVoice.clearAutoHoldCustomAudio(appCtx)
            applyCarVoiceAvailability()
            android.widget.Toast.makeText(
                context, context.getString(R.string.auto_hold_voice_reset_done),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<View>(R.id.optAutoHoldVoice).setOnClickListener {
            val appCtx = context.applicationContext
            val next = !CarStateVoice.isAutoHoldVoiceEnabled(appCtx)
            CarStateVoice.setAutoHoldVoiceEnabled(appCtx, next)
            updateAutoHoldVoiceStatus()
            android.widget.Toast.makeText(
                context,
                context.getString(if (next) R.string.auto_hold_voice_on else R.string.auto_hold_voice_off),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        updateAutoHoldVoiceStatus()
        updateCarplayAutoUsbStatus()
        findViewById<View>(R.id.optCarplayAutoUsb).setOnClickListener {
            val appCtx = context.applicationContext
            val next = !UsbPhoneAutoPower.isEnabled(appCtx)
            UsbPhoneAutoPower.setEnabled(appCtx, next)
            updateCarplayAutoUsbStatus()
            android.widget.Toast.makeText(
                context,
                context.getString(if (next) R.string.carplay_auto_usb_power_on else R.string.carplay_auto_usb_power_off),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<View>(R.id.optFuelAnalysis).setOnClickListener {
            dismiss()
            context.startActivity(
                Intent(context, com.nui.launcher.fuel.FuelAnalysisActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        findViewById<View>(R.id.optRestart).setOnClickListener { restartDesktop() }
        tvAboutPin = findViewById(R.id.tvAboutPin)
        tvAboutSn = findViewById(R.id.tvAboutSn)
        findViewById<View>(R.id.optAboutPin).setOnClickListener { refreshSystemIds() }
        findViewById<View>(R.id.optAboutSn).setOnClickListener { refreshSystemIds() }
        tvAutoCloseWindowsStatus = findViewById(R.id.tvAutoCloseWindowsStatus)
        updateAutoCloseWindowsStatus()
        findViewById<View>(R.id.optAutoCloseWindows).setOnClickListener {
            val appCtx = context.applicationContext
            val next = !CarProps.isAutoCloseWindowsEnabled(appCtx)
            CarProps.setAutoCloseWindowsEnabled(appCtx, next)
            updateAutoCloseWindowsStatus()
            android.widget.Toast.makeText(
                context,
                context.getString(if (next) R.string.auto_close_windows_on else R.string.auto_close_windows_off),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        // 左侧菜单可滚动时底部渐隐提示（DPI 大时"应用/关于"在屏外，提示用户下滑）
        findViewById<android.widget.ScrollView>(R.id.leftMenuScroll).setOnScrollChangeListener { _, _, _, _, _ ->
            updateLeftMenuFade()
        }
        // 右侧面板可滚动时底部渐隐提示（外观/方向盘等设置多时超出可视区）
        findViewById<android.widget.ScrollView>(R.id.rightPanelScroll).setOnScrollChangeListener { _, _, _, _, _ ->
            updateRightPanelFade()
        }
        checkSystem = findViewById(R.id.checkSystem)
        checkDark = findViewById(R.id.checkDark)
        checkLight = findViewById(R.id.checkLight)
        tvOptSystem = findViewById(R.id.tvOptSystem)
        tvOptDark = findViewById(R.id.tvOptDark)
        tvOptLight = findViewById(R.id.tvOptLight)
        checkDockEdge = findViewById(R.id.checkDockEdge)
        checkDockFloat = findViewById(R.id.checkDockFloat)
        tvOptDockEdge = findViewById(R.id.tvOptDockEdge)
        tvOptDockFloat = findViewById(R.id.tvOptDockFloat)
        optStatusBar = findViewById(R.id.optStatusBar)
        tvOptStatusBar = findViewById(R.id.tvOptStatusBar)
        checkStatusBar = findViewById(R.id.checkStatusBar)
        optSystemDock = findViewById(R.id.optSystemDock)
        tvOptSystemDock = findViewById(R.id.tvOptSystemDock)
        checkSystemDock = findViewById(R.id.checkSystemDock)
        tvSystemDockHint = findViewById(R.id.tvSystemDockHint)
        tvDockIconTitle = findViewById(R.id.tvDockIconTitle)
        seekDockIcon = findViewById(R.id.seekDockIcon)
        tvDockIconValue = findViewById(R.id.tvDockIconValue)
        seekUiDpi = findViewById(R.id.seekUiDpi)
        tvUiDpiValue = findViewById(R.id.tvUiDpiValue)
        seekAppIcon = findViewById(R.id.seekAppIcon)
        tvAppIconValue = findViewById(R.id.tvAppIconValue)
        tvAppIconTitle = findViewById(R.id.tvAppIconTitle)
        tvOptVoiceFemale = findViewById(R.id.tvOptVoiceFemale)
        checkVoiceFemale = findViewById(R.id.checkVoiceFemale)
        tvOptVoiceMale = findViewById(R.id.tvOptVoiceMale)
        checkVoiceMale = findViewById(R.id.checkVoiceMale)
        // 外观 → 壁纸（白天 / 晚上 / 负一屏）
        optWallpaperDay = findViewById(R.id.optWallpaperDay)
        optWallpaperNight = findViewById(R.id.optWallpaperNight)
        optWallpaperMinusDay = findViewById(R.id.optWallpaperMinusDay)
        optWallpaperMinusNight = findViewById(R.id.optWallpaperMinusNight)
        optWallpaperMinusRandom = findViewById(R.id.optWallpaperMinusRandom)
        tvWallpaperDayStatus = findViewById(R.id.tvWallpaperDayStatus)
        tvWallpaperNightStatus = findViewById(R.id.tvWallpaperNightStatus)
        tvWallpaperMinusDayStatus = findViewById(R.id.tvWallpaperMinusDayStatus)
        tvWallpaperMinusRandomStatus = findViewById(R.id.tvWallpaperMinusRandomStatus)
        tvWallpaperMinusNightStatus = findViewById(R.id.tvWallpaperMinusNightStatus)
        tvWallpaperHint = findViewById(R.id.tvWallpaperHint)
        findViewById<View>(R.id.optHiddenApps).setOnClickListener { showHiddenAppsDialog() }

        tabMusic.setOnClickListener { selectTab(0) }
        tabSteering.setOnClickListener { selectTab(1) }
        tabAppearance.setOnClickListener { selectTab(2) }
        tabWallpaper.setOnClickListener { selectTab(3) }
        tabVoice.setOnClickListener { selectTab(4) }
        tabMap.setOnClickListener { selectTab(5) }
        tabApps.setOnClickListener { selectTab(6) }
        tabAbout.setOnClickListener { selectTab(7) }
        selectTab(0)

        // 地图：绑定地图应用 + 自动启动开关 + 两个延迟配置，输入即时保存
        findViewById<View>(R.id.optMapApp).setOnClickListener { onPickMap?.invoke() }
        findViewById<View>(R.id.optMapAutoLaunch).setOnClickListener {
            UiTheme.setMapAutoLaunchEnabled(context, !UiTheme.mapAutoLaunchEnabled(context))
            renderMapAutoLaunch()
        }
        edMapLaunch.setOnEditorActionListener { _, _, _ -> saveMapConfig(); true }
        edMapLaunch.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveMapConfig() }
        edMapReturn.setOnEditorActionListener { _, _, _ -> saveMapConfig(); true }
        edMapReturn.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveMapConfig() }
        edMusicLaunch.setOnEditorActionListener { _, _, _ -> saveMusicConfig(); true }
        edMusicLaunch.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveMusicConfig() }
        edMusicReturn.setOnEditorActionListener { _, _, _ -> saveMusicConfig(); true }
        edMusicReturn.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveMusicConfig() }
        for (et in listOf(edSummerSteps, edSummerHold, edSummerGap)) {
            et.setOnEditorActionListener { _, _, _ -> saveSummerConfig(); true }
            et.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveSummerConfig() }
        }
        findViewById<Button>(R.id.btnTestSummerDelay).setOnClickListener {
            saveSummerConfig()
            val app = context.applicationContext
            CarProps.testSummerWindows(app)
            Toast.makeText(
                context,
                context.getString(
                    R.string.summer_mode_delay_test_started,
                    CarProps.summerSteps(app),
                    CarProps.summerHoldMs(app),
                    CarProps.summerGapMs(app)
                ),
                Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<Button>(R.id.btnArmSummerMode).setOnClickListener {
            saveSummerConfig()
            val app = context.applicationContext
            CarProps.armSummerMode(app)
            Toast.makeText(context, R.string.summer_mode_armed_toast, Toast.LENGTH_SHORT).show()
        }

        findViewById<View>(R.id.optSystem).setOnClickListener {
            UiTheme.setMode(context, UiTheme.Mode.SYSTEM)
            renderAppearance()
            applySettingsTheme()
            (context as? com.nui.launcher.MainActivity)?.refreshForThemeChange()
        }
        findViewById<View>(R.id.optDark).setOnClickListener {
            UiTheme.setMode(context, UiTheme.Mode.DARK)
            renderAppearance()
            applySettingsTheme()
            (context as? com.nui.launcher.MainActivity)?.refreshForThemeChange()
        }
        findViewById<View>(R.id.optLight).setOnClickListener {
            UiTheme.setMode(context, UiTheme.Mode.LIGHT)
            renderAppearance()
            applySettingsTheme()
            (context as? com.nui.launcher.MainActivity)?.refreshForThemeChange()
        }
        findViewById<View>(R.id.optFollowMap).setOnClickListener {
            UiTheme.setMode(context, UiTheme.Mode.FOLLOW_MAP)
            renderAppearance()
            applySettingsTheme()
            (context as? com.nui.launcher.MainActivity)?.refreshForThemeChange()
        }
        // 天气源：vehicle.baidu.com（默认）/ api.open-meteo.com（NUI 旧源）
        findViewById<View>(R.id.optWeatherSourceCar).setOnClickListener {
            WeatherFetcher.Source.set(context, WeatherFetcher.Source.CAR)
            renderAppearance()
            (context as? com.nui.launcher.MainActivity)?.onWeatherSourceChanged()
        }
        findViewById<View>(R.id.optWeatherSourceNui).setOnClickListener {
            WeatherFetcher.Source.set(context, WeatherFetcher.Source.OPEN_METEO)
            renderAppearance()
            (context as? com.nui.launcher.MainActivity)?.onWeatherSourceChanged()
        }
        findViewById<View>(R.id.optDockEdge).setOnClickListener {
            UiTheme.setDockStyle(context, UiTheme.DockStyle.EDGE)
            renderAppearance()
            // 面板自身立即跟随形态（不必等关闭弹窗后由桌面重排）
            applyPanelShape()
        }
        findViewById<View>(R.id.optDockFloat).setOnClickListener {
            UiTheme.setDockStyle(context, UiTheme.DockStyle.FLOAT)
            renderAppearance()
            applyPanelShape()
        }
        // 显示顶部状态栏（独立开关）：切换后立即生效
        optStatusBar.setOnClickListener {
            UiTheme.setShowStatusBar(context, !UiTheme.showStatusBar(context))
            renderAppearance()
            applySettingsTheme()
            (context as? com.nui.launcher.MainActivity)?.refreshForThemeChange()
        }
        // 显示系统 Dock（底部导航栏，独立开关）：切换后立即让 NUI 退出/进入沉浸
        optSystemDock.setOnClickListener {
            UiTheme.setShowSystemDock(context, !UiTheme.showSystemDock(context))
            renderAppearance()
            applySettingsTheme()
            (context as? com.nui.launcher.MainActivity)?.refreshForThemeChange()
        }
        // 语音：女声 / 男声（通用离线语音服务，零下载）
        findViewById<View>(R.id.optVoiceFemale).setOnClickListener {
            android.util.Log.i("NuiTts", "switch_click gender=female")
            NuiTts.setVoiceGender(context, NuiTts.VOICE_FEMALE)
            NuiTts(context).switchVoice(NuiTts.VOICE_FEMALE)
            renderVoice()
        }
        findViewById<View>(R.id.optVoiceMale).setOnClickListener {
            android.util.Log.i("NuiTts", "switch_click gender=male")
            NuiTts.setVoiceGender(context, NuiTts.VOICE_MALE)
            NuiTts(context).switchVoice(NuiTts.VOICE_MALE)
            renderVoice()
        }
        // 男声能力检测：引擎未就绪时先预热，就绪后刷新可用性
        NuiTts(context).warmUp()
        refreshVoiceSupport()
        renderVoice()
        findViewById<View>(R.id.optVoiceAccessService).setOnClickListener {
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
                .onFailure { Toast.makeText(context, "无法打开系统无障碍设置", Toast.LENGTH_SHORT).show() }
        }
        // 语音指令：解析语音界面文字（导航 / 打开应用）
        findViewById<View>(R.id.optVoiceCommands).setOnClickListener {
            com.nui.launcher.voice.VoiceAssist.setCommandEnabled(
                context,
                !com.nui.launcher.voice.VoiceAssist.commandEnabled(context),
            )
            renderVoiceAssist()
        }
        renderVoiceAssist()
        renderMap()
        renderSummerDelay()
        renderAbout()
        // 外观 → 壁纸：白天 / 晚上（点击弹菜单，由宿主接管选图）
        optWallpaperDay.setOnClickListener { onWallpaperPick?.invoke(com.nui.launcher.WallpaperController.Slot.DAY) }
        optWallpaperNight.setOnClickListener { onWallpaperPick?.invoke(com.nui.launcher.WallpaperController.Slot.NIGHT) }
        optWallpaperMinusDay.setOnClickListener { onMinusWallpaperPick?.invoke(true) }
        optWallpaperMinusNight.setOnClickListener { onMinusWallpaperPick?.invoke(false) }
        optWallpaperMinusRandom.setOnClickListener { onMinusRandomPick?.invoke() }
        // 负一屏分组：闲置自动进入 / 等待时间
        optAutoMinus = findViewById(R.id.optAutoMinus)
        checkAutoMinus = findViewById(R.id.checkAutoMinus)
        optAutoMinusMinutes = findViewById(R.id.optAutoMinusMinutes)
        tvAutoMinusMinutesValue = findViewById(R.id.tvAutoMinusMinutesValue)
        optAutoMinus.setOnClickListener {
            UiTheme.setAutoMinus(context, !UiTheme.autoMinus(context))
            renderMinus()
            onMinusPrefsChanged?.invoke()
        }
        optAutoMinusMinutes.setOnClickListener {
            if (!UiTheme.autoMinus(context)) return@setOnClickListener
            // 30 秒起步，然后 1/2/3/5/10/15 分钟
            val options = intArrayOf(30, 60, 120, 180, 300, 600, 900)
            val names = options.map { UiTheme.formatAutoMinus(it) }.toTypedArray()
            val checked = options.indexOf(UiTheme.autoMinusSeconds(context)).coerceAtLeast(0)
            AlertDialog.Builder(context)
                .setTitle("闲置等待时间")
                .setSingleChoiceItems(names, checked) { d, which ->
                    UiTheme.setAutoMinusSeconds(context, options[which])
                    renderMinus()
                    onMinusPrefsChanged?.invoke()
                    d.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        renderMinus()
        refreshWallpaper()
        tvDockIconValue.text = "${(UiTheme.dockIconScale(context) * 100).toInt()}%"
        seekDockIcon.apply {
            progress = ((UiTheme.dockIconScale(context) - 0.6f) / 0.8f * 80).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val scale = 0.6f + progress / 80f * 0.8f
                        UiTheme.setDockIconScale(context, scale)
                        tvDockIconValue.text = "${(scale * 100).toInt()}%"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        tvAppIconValue.text = "${(UiTheme.appIconScale(context) * 100).toInt()}%"
        seekAppIcon.apply {
            progress = ((UiTheme.appIconScale(context) - 0.6f) / 0.8f * 80).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val scale = 0.6f + progress / 80f * 0.8f
                        UiTheme.setAppIconScale(context, scale)
                        tvAppIconValue.text = "${(scale * 100).toInt()}%"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        // 界面 DPI：0=跟随系统；1~200 映射 160~359。改动写入后提示重启生效
        fun updateUiDpiLabel(dpi: Int) {
            tvUiDpiValue.text = if (dpi <= 0) context.getString(R.string.ui_dpi_follow_system) else "$dpi dpi"
        }
        updateUiDpiLabel(UiTheme.uiDpi(context))
        seekUiDpi.apply {
            max = 200
            progress = UiTheme.uiDpi(context).let { if (it <= 0) 0 else it - 159 }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val dpi = if (progress <= 0) 0 else progress + 159
                    UiTheme.setUiDpi(context, dpi)
                    updateUiDpiLabel(dpi)
                    if (dpi > 0) {
                        com.nui.launcher.NuiToast.show(context, "重启桌面后生效", Toast.LENGTH_SHORT)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        renderAppearance()
        applySettingsTheme()

        tvLyricAlphaValue.text = "${MusicHost.lyricBgAlpha(context)}%"
        seekLyricAlpha.apply {
            max = 100
            progress = MusicHost.lyricBgAlpha(context)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        MusicHost.setLyricBgAlpha(context, progress)
                        tvLyricAlphaValue.text = "$progress%"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        // 音乐外观：经典 / 黑胶唱片
        findViewById<View>(R.id.optMusicClassic).setOnClickListener {
            MusicHost.setMusicStyle(context, MusicHost.MusicStyle.CLASSIC)
            renderMusicStyle()
        }
        findViewById<View>(R.id.optMusicVinyl).setOnClickListener {
            MusicHost.setMusicStyle(context, MusicHost.MusicStyle.VINYL)
            renderMusicStyle()
        }
        renderMusicStyle()
        // 音乐悬浮显示：请求绑定的音乐 App（内置 touka 悬浮插件，如酷我车机版）在音乐窗口内悬浮
        findViewById<View>(R.id.optMusicFloat).setOnClickListener {
            MusicHost.setFloatEnabled(context, !MusicHost.floatEnabled(context))
            renderMusicFloat()
            onMusicFloatChanged?.invoke()
        }
        renderMusicFloat()
        // 显示桌面歌词：控制播放中无歌词时是否仍然显示歌词框
        findViewById<View>(R.id.optDesktopLyric).setOnClickListener {
            MusicHost.setDesktopLyricEnabled(context, !MusicHost.desktopLyricEnabled(context))
            renderDesktopLyric()
            onMusicFloatChanged?.invoke()   // 复用同一个"音乐浮窗/歌词刷新"回调
        }
        renderDesktopLyric()
        // 桌面歌词样式：白天 / 晚上 / 跟随桌面外观
        findViewById<View>(R.id.optLyricStyleDay).setOnClickListener {
            MusicHost.setLyricStyle(context, MusicHost.LYRIC_STYLE_DAY)
            renderLyricStyle()
            onMusicFloatChanged?.invoke()
        }
        findViewById<View>(R.id.optLyricStyleNight).setOnClickListener {
            MusicHost.setLyricStyle(context, MusicHost.LYRIC_STYLE_NIGHT)
            renderLyricStyle()
            onMusicFloatChanged?.invoke()
        }
        findViewById<View>(R.id.optLyricStyleFollow).setOnClickListener {
            MusicHost.setLyricStyle(context, MusicHost.LYRIC_STYLE_FOLLOW)
            renderLyricStyle()
            onMusicFloatChanged?.invoke()
        }
        renderLyricStyle()
        // 启动桌面后自动启动音乐：开关 + 延迟秒数
        findViewById<View>(R.id.optMusicAutoLaunch).setOnClickListener {
            UiTheme.setMusicAutoLaunchEnabled(context, !UiTheme.musicAutoLaunchEnabled(context))
            renderMusicAutoLaunch()
        }
        renderMusicAutoLaunch()
        renderMapAutoLaunch()
        render()
    }

    /** 是否已把本弹窗挂成宿主 Activity 的子窗口（此时系统栏状态继承宿主，不再自己设置） */
    private var attachedAsPanel = false

    /**
     * 把弹窗挂成宿主 Activity 的子窗口。
     *
     * 独立窗口（TYPE_APPLICATION）是新的 input window，系统会按"新窗口默认显示系统栏"重新
     * 布局一帧；即使立刻调用 hide()，车机 Dock 也会先以退场动画冒出来一次（实测 insetsController
     * 在 onCreate/show 时还是 PendingInsetsController，窗口根本没 attach，hide 只是排队）。子窗口
     * 归属父窗口，宿主桌面已经是沉浸状态，系统不会为它重算系统栏。
     */
    private fun attachAsPanelWindow() {
        val activity = context as? android.app.Activity ?: return
        val token = activity.window?.decorView?.windowToken ?: return
        val w = window ?: return
        val lp = w.attributes
        lp.token = token
        lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        w.attributes = lp
        attachedAsPanel = true
    }

    /**
     * 窗口属性必须在 Dialog 真正 addView 之前设好。
     * 之前只在 show() 里 super.show() 之后再改，系统会先按默认策略把弹窗画出来一帧
     * —— 这一帧底部导航栏（车机 Dock）是显示的，于是"隐藏系统 Dock 后打开设置会闪一下"。
     * Dialog.show() 的顺序是 dispatchOnCreate() → addView，所以在这里设置正好赶在添加之前。
     */
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        attachAsPanelWindow()
        window?.apply {
            setGravity(Gravity.END or Gravity.BOTTOM)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            // 动画/尺寸都提前定好，避免 show() 后重新布局再闪一次
            setLayout(
                context.resources.displayMetrics.widthPixels,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        applyPanelShape()
        applySystemDock()
    }

    override fun show() {
        super.show()
        window?.apply {
            setGravity(Gravity.END or Gravity.BOTTOM)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            // 面板几何/圆角跟随 Dock 形态（贴边矩形 / 悬浮圆角，上下右边距与 dock 一致）
            applyPanelShape()
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        // 系统栏策略与主桌面一致：状态栏 / 系统 Dock 分别跟随设置开关，
        // 否则打开设置弹窗时系统栏（含车机底部 Dock）总是显示出来
        applySystemDock()
        // 状态回调由宿主在构造后、show() 前赋值；构造 init 内的首次刷新拿不到负一屏状态。
        // 这里在视图 attach 完成后再 post 刷新一次，保证每次打开（含退出后重进）都显示真实壁纸状态。
        window?.decorView?.post { refreshWallpaper() }
    }

    /** 按 UiTheme 两个开关设置弹窗窗口的系统栏显隐；系统栏显示时根布局让位（保留原有 24dp padding） */
    private fun applySystemDock() {
        val w = window ?: return
        val showStatus = UiTheme.showStatusBar(context)
        val showDock = UiTheme.showSystemDock(context)
        val dm = context.resources.displayMetrics
        val base = (24 * dm.density).toInt()

        if (attachedAsPanel) {
            // 子窗口：系统栏完全继承宿主桌面（已按开关隐藏/显示），这里再写 systemUiVisibility=0
            // 反而会清掉沉浸标志、把 Dock 拉起来。只按开关调整内容让位。
            applyDockPadding(w, showStatus, showDock, base)
            return
        }

        if (showStatus) {
            w.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        } else {
            w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        if (!showStatus && !showDock) {
            w.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        } else {
            w.clearFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        }

        var vis = 0
        if (!showStatus) {
            vis = vis or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        }
        if (!showDock) {
            vis = vis or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
        w.decorView.systemUiVisibility = vis
        if (Build.VERSION.SDK_INT >= 30) {
            w.insetsController?.apply {
                if (showStatus) show(android.view.WindowInsets.Type.statusBars())
                else hide(android.view.WindowInsets.Type.statusBars())
                if (showDock) show(android.view.WindowInsets.Type.navigationBars())
                else hide(android.view.WindowInsets.Type.navigationBars())
                systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }

        applyDockPadding(w, showStatus, showDock, base)
        w.decorView.requestApplyInsets()
        // 弹窗获得焦点后重设（部分设备焦点变化后会恢复系统栏）
        windowFocusListener?.let { w.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(it) }
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) {
                var fv = 0
                if (!showStatus) {
                    fv = fv or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                }
                if (!showDock) {
                    fv = fv or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                }
                w.decorView.systemUiVisibility = fv
                if (Build.VERSION.SDK_INT >= 30) {
                    w.insetsController?.apply {
                        if (!showDock) hide(android.view.WindowInsets.Type.navigationBars())
                        if (!showStatus) hide(android.view.WindowInsets.Type.statusBars())
                    }
                }
            }
        }
        windowFocusListener = focusListener
        w.decorView.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
    }

    /** 内容按系统栏开关让位：显示时留出系统栏高度，隐藏时只留基础边距 */
    private fun applyDockPadding(
        w: android.view.Window,
        showStatus: Boolean,
        showDock: Boolean,
        base: Int,
    ) {
        findViewById<View>(R.id.settingsRoot).setOnApplyWindowInsetsListener { v, insets ->
            val top = base + (if (showStatus) insets.getSystemWindowInsetTop() else 0)
            val bottom = base + (if (showDock) insets.getSystemWindowInsetBottom() else 0)
            v.setPadding(base, top, base, bottom)
            insets
        }
        w.decorView.requestApplyInsets()
    }

    private fun selectTab(index: Int) = selectTab(index, UiTheme.isDark(context))

    private fun selectTab(index: Int, dark: Boolean) {
        currentTab = index
        val p = UiTheme.settingsPalette(dark)
        val tabs = listOf(tabMusic, tabSteering, tabAppearance, tabWallpaper, tabVoice, tabMap, tabApps, tabAbout)
        val panels = listOf(panelMusic, panelSteering, panelAppearance, panelWallpaper, panelVoice, panelMap, panelApps, panelAbout)
        tabs.forEachIndexed { i, tab ->
            val isSel = i == index
            tab.isSelected = isSel
            tab.setTextColor(if (isSel) Color.WHITE else p.label)
            panels[i].visibility = if (isSel) View.VISIBLE else View.GONE
        }
        if (index == 5) renderApps()
        // 语音页：每次进入刷新无障碍服务状态（用户可能刚从系统设置里打开/关闭）
        if (index == 4) {
            renderVoiceAssist()
            startVoiceDebugLoop()
        } else {
            stopVoiceDebugLoop()
        }
    }

    /**
     * 调试文字定时刷新。
     * 注意：selectTab() 在构造阶段就会被调用，此时实例属性还没初始化，
     * 所以 Handler 放在伴生对象（类加载时初始化），停止用世代号而不是 removeCallbacks。
     */
    private var voiceDebugGeneration = 0

    private fun startVoiceDebugLoop() {
        voiceDebugGeneration++
        val gen = voiceDebugGeneration
        val step = object : Runnable {
            override fun run() {
                if (gen != voiceDebugGeneration || !isShowing || currentTab != 4) return
                renderVoiceDebug()
                UI_HANDLER.postDelayed(this, 600L)
            }
        }
        UI_HANDLER.post(step)
    }

    private fun stopVoiceDebugLoop() {
        voiceDebugGeneration++
    }

    override fun dismiss() {
        // 输入框原来只在“键盘完成/失焦”时保存；点返回箭头或弹窗外关闭时不会触发失焦，
        // 用户刚改的脉冲时长等配置会丢，所以关闭前统一补一次保存。
        if (::edSummerSteps.isInitialized) saveSummerConfig()
        if (::edMapLaunch.isInitialized && ::edMapReturn.isInitialized) saveMapConfig()
        if (::edMusicLaunch.isInitialized && ::edMusicReturn.isInitialized) saveMusicConfig()
        stopVoiceDebugLoop()
        super.dismiss()
    }

    /** 应用管理：列出已隐藏的应用 */
    private fun renderApps() {
        val hidden = com.nui.launcher.HiddenApps.hiddenSet(context)
        findViewById<View>(R.id.optHiddenApps).visibility = View.VISIBLE
        if (hidden.isEmpty()) {
            com.nui.launcher.NuiToast.show(context, context.getString(R.string.no_hidden_apps), Toast.LENGTH_SHORT)
        }
    }

    /** 弹出已隐藏应用列表，点击恢复 */
    private fun showHiddenAppsDialog() {
        val hidden = com.nui.launcher.HiddenApps.hiddenSet(context).toMutableList()
        if (hidden.isEmpty()) {
            com.nui.launcher.NuiToast.show(context, context.getString(R.string.no_hidden_apps), Toast.LENGTH_SHORT)
            return
        }
        val pm = context.packageManager
        val items = hidden.mapNotNull { pkg ->
            runCatching {
                val label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                label to pkg
            }.getOrNull()
        }
        if (items.isEmpty()) {
            com.nui.launcher.NuiToast.show(context, context.getString(R.string.no_hidden_apps), Toast.LENGTH_SHORT)
            return
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.manage_hidden_apps)
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                val pkg = items[which].second
                AlertDialog.Builder(context)
                    .setTitle(context.getString(R.string.restore_confirm_title, items[which].first))
                    .setMessage(R.string.restore)
                    .setPositiveButton(R.string.restore) { _, _ ->
                        com.nui.launcher.HiddenApps.unhide(context, pkg)
                        com.nui.launcher.NuiToast.show(
                            context, context.getString(R.string.restore_done, items[which].first), Toast.LENGTH_SHORT
                        )
                    }
                    .setNegativeButton(R.string.back, null)
                    .let { showDialog(it) }
            }
            .setNegativeButton(R.string.back, null)
            .let { showDialog(it) }
    }

    /** 关于：版本号取实际安装版本，与 versionName 保持一致 */
    private fun renderAbout() {
        val ver = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: ""
        findViewById<TextView>(R.id.tvAboutVersion).text = ver
        refreshSystemIds()
    }

    /** 关于页：后台读取二级 PIN 码 / 系统 SN，结果回主线程展示（点击行可重试） */
    private fun refreshSystemIds() {
        if (systemIdsLoading) return
        systemIdsLoading = true
        tvAboutPin.text = "读取中…"
        tvAboutSn.text = "读取中…"
        val appCtx = context.applicationContext
        Thread {
            val pin = CarProps.getSystemPinCode(appCtx)
            val sn = CarProps.getSystemSerialNumber(appCtx)
            UI_HANDLER.post {
                systemIdsLoading = false
                if (!isShowing) return@post
                tvAboutPin.text = pin
                tvAboutSn.text = sn
            }
        }.start()
    }

    /** 左侧菜单顶部/底部渐隐+箭头：
     *  - 底部箭头：可向下滚动时显示，提示还有更多分类
     *  - 顶部箭头：向下滚动后可向上滚动时显示，提示上方还有内容 */
    private fun updateLeftMenuFade() {
        val scroll = findViewById<android.widget.ScrollView>(R.id.leftMenuScroll) ?: return
        val fade = findViewById<View>(R.id.leftMenuFade) ?: return
        val topFade = findViewById<View>(R.id.leftMenuTopFade) ?: return
        val dark = UiTheme.isDark(context)
        val p = UiTheme.settingsPalette(dark)
        val bg = p.bg
        // 底部渐隐：上透明→下实色
        fade.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, bg)
        )
        // 顶部渐隐：上实色→下透明
        topFade.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(bg, 0x00000000)
        )
        findViewById<TextView>(R.id.leftMenuFadeArrow)?.setTextColor(p.label)
        findViewById<TextView>(R.id.leftMenuTopFadeArrow)?.setTextColor(p.label)
        scroll.post {
            fade.visibility = if (scroll.canScrollVertically(1)) View.VISIBLE else View.GONE
            topFade.visibility = if (scroll.canScrollVertically(-1)) View.VISIBLE else View.GONE
        }
    }

    /** 右侧面板底部渐隐+箭头：内容超出可视区（可向下滚动）时显示 */
    private fun updateRightPanelFade() {
        val scroll = findViewById<android.widget.ScrollView>(R.id.rightPanelScroll) ?: return
        val fade = findViewById<View>(R.id.rightPanelFade) ?: return
        val p = UiTheme.settingsPalette(UiTheme.isDark(context))
        fade.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, p.bg)
        )
        findViewById<TextView>(R.id.rightPanelFadeArrow)?.setTextColor(p.label)
        scroll.post {
            fade.visibility = if (scroll.canScrollVertically(1)) View.VISIBLE else View.GONE
        }
    }

    private fun bindAutoHoldVoiceField() {
        val appCtx = context.applicationContext
        edAutoHoldVoiceText.setText(CarStateVoice.autoHoldVoiceText(appCtx))
        edAutoHoldVoiceText.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (updatingCarVoiceUi) return
                CarStateVoice.setAutoHoldVoiceText(appCtx, s?.toString().orEmpty())
            }
        })
    }

    private fun selectVoiceMode(mode: String) {
        CarStateVoice.setVoiceMode(context.applicationContext, mode)
        renderCarVoiceMode()
        applyCarVoiceAvailability()
    }

    /** 播报方式三选一：高亮当前项（✓ + accent 色） */
    private fun renderCarVoiceMode() {
        val p = UiTheme.settingsPalette(UiTheme.isDark(context))
        val mode = CarStateVoice.voiceMode(context.applicationContext)
        fun style(id: Int, selected: Boolean, textRes: Int) {
            val tv = findViewById<TextView>(id) ?: return
            tv.text = if (selected) "✓ " + context.getString(textRes) else context.getString(textRes)
            tv.setTextColor(if (selected) p.accent else p.label)
        }
        style(R.id.tvVoiceModeTts, mode == CarStateVoice.VOICE_MODE_TTS, R.string.voice_mode_tts)
        style(R.id.tvVoiceModeAudio, mode == CarStateVoice.VOICE_MODE_AUDIO, R.string.voice_mode_audio)
        style(R.id.tvVoiceModeOff, mode == CarStateVoice.VOICE_MODE_OFF, R.string.voice_mode_off)
        findViewById<TextView>(R.id.tvVoiceModeTitle)?.setTextColor(p.label)
        findViewById<TextView>(R.id.tvVoiceModeHint)?.setTextColor(p.value)
    }

    /** 解包 Dialog 的 ContextThemeWrapper，取到宿主 Activity */
    private fun hostActivity(): com.nui.launcher.MainActivity? {
        var c: Context = context
        while (true) {
            if (c is com.nui.launcher.MainActivity) return c
            val base = (c as? android.content.ContextWrapper)?.baseContext ?: return null
            if (base === c) return null
            c = base
        }
    }

    private fun setupGearAudioSelector(tv: TextView, gear: String) {
        tv.setOnClickListener {
            val act = hostActivity() ?: return@setOnClickListener
            act.pickVoiceAudioFile { uri, name ->
                if (uri != null) {
                    CarStateVoice.setGearCustomAudio(context.applicationContext, gear, uri.toString(), name)
                    if (isShowing) applyCarVoiceAvailability()
                }
            }
        }
    }

    private fun setupAutoHoldAudioSelector(tv: TextView) {
        tv.setOnClickListener {
            val act = hostActivity() ?: return@setOnClickListener
            act.pickVoiceAudioFile { uri, name ->
                if (uri != null) {
                    CarStateVoice.setAutoHoldCustomAudio(context.applicationContext, uri.toString(), name)
                    if (isShowing) applyCarVoiceAvailability()
                }
            }
        }
    }

    private fun findViewByTag(tag: String): View? =
        findViewById<View>(R.id.settingsRoot)?.findViewWithTag(tag)

    /** 设置子项折叠：点击标题行切换内容区显示/隐藏，并更新右侧"展开/收起"提示 */
    private fun setupCollapsibleSection(
        headerTag: String,
        bodyTag: String,
        toggleTag: String,
        expandRes: Int,
        collapseRes: Int
    ) {
        val body = findViewByTag(bodyTag) ?: return
        val toggle = findViewByTag(toggleTag) as? TextView
        findViewByTag(headerTag)?.setOnClickListener {
            val expand = body.visibility != View.VISIBLE
            body.visibility = if (expand) View.VISIBLE else View.GONE
            toggle?.text = context.getString(if (expand) collapseRes else expandRes)
        }
    }

    private fun setupDoorAudioSelector(tv: TextView, id: String) {
        tv.setOnClickListener {
            val act = hostActivity() ?: return@setOnClickListener
            act.pickVoiceAudioFile { uri, name ->
                if (uri != null) {
                    CarStateVoice.setDoorCustomAudio(context.applicationContext, id, uri.toString(), name)
                    if (isShowing) applyCarVoiceAvailability()
                }
            }
        }
    }

    /** 为档位/车门/转向/自动驻车每一项插入独立的“播报方式”下拉按钮 */
    private fun initVoiceModeSelectors() {
        val gearRows = listOf(
            Triple(R.id.optGearVoiceP, "P", edGearVoiceP),
            Triple(R.id.optGearVoiceD, "D", edGearVoiceD),
            Triple(R.id.optGearVoiceN, "N", edGearVoiceN),
            Triple(R.id.optGearVoiceR, "R", edGearVoiceR)
        )
        for ((rowId, gear, _) in gearRows) {
            val row = findViewById<View>(rowId) as? LinearLayout ?: continue
            val label = context.getString(when (gear) {
                "P" -> R.string.gear_voice_p_label
                "D" -> R.string.gear_voice_d_label
                "N" -> R.string.gear_voice_n_label
                else -> R.string.gear_voice_r_label
            })
            addVoiceModeButton(row, CarStateVoice.gearVoiceId(gear), label)
        }
        for (f in doorVoiceViews) {
            val row = f.label.parent as? LinearLayout ?: continue
            addVoiceModeButton(row, CarStateVoice.doorVoiceId(f.id), f.label.text.toString())
        }
        for ((rowView, dir) in listOf(
            edTurnVoiceLeft.parent as? LinearLayout to "left",
            edTurnVoiceRight.parent as? LinearLayout to "right"
        )) {
            val row = rowView ?: continue
            val label = context.getString(
                if (dir == "left") R.string.turn_voice_left_label else R.string.turn_voice_right_label
            )
            addVoiceModeButton(row, CarStateVoice.turnVoiceId(dir), label)
        }
        val holdLabel = context.getString(R.string.auto_hold_voice)
        val holdRow = findViewById<View>(R.id.rowAutoHoldVoiceText) as? LinearLayout
        if (holdRow != null) {
            addVoiceModeButton(holdRow, CarStateVoice.AUTO_HOLD_VOICE_ID, holdLabel)
        }
        findViewById<TextView>(R.id.tvAutoHoldVoiceTextLabel)?.text = holdLabel
        findViewById<View>(R.id.rowAutoHoldVoiceText)?.visibility = View.VISIBLE
    }

    private fun addVoiceModeButton(row: LinearLayout, id: String, label: String): TextView {
        val tv = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(108), dp(40)).apply { marginEnd = dp(6) }
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), 0, dp(4), 0)
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            isClickable = true
            isFocusable = true
            tag = "voice_mode_btn_$id"
        }
        tv.setOnClickListener { showVoiceModePicker(id) }
        voiceModeButtons[id] = tv
        voiceModeLabels[id] = label
        row.addView(tv, 1)
        return tv
    }

    private fun addTurnAudioSelector(direction: String, edit: EditText): TextView {
        val row = edit.parent as? LinearLayout ?: throw IllegalStateException("turn row missing")
        val tv = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(6) }
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        tv.setOnClickListener {
            val act = hostActivity() ?: return@setOnClickListener
            act.pickVoiceAudioFile { uri, name ->
                if (uri != null) {
                    CarStateVoice.setTurnCustomAudio(
                        context.applicationContext, direction, uri.toString(), name
                    )
                    if (isShowing) applyCarVoiceAvailability()
                }
            }
        }
        row.addView(tv)
        return tv
    }

    private fun showVoiceModePicker(id: String) {
        val appCtx = context.applicationContext
        val modes = listOf(
            CarStateVoice.VOICE_MODE_TTS,
            CarStateVoice.VOICE_MODE_AUDIO,
            CarStateVoice.VOICE_MODE_OFF
        )
        val labels = arrayOf(
            context.getString(R.string.voice_mode_tts),
            context.getString(R.string.voice_mode_audio),
            context.getString(R.string.voice_mode_off)
        )
        val current = CarStateVoice.itemVoiceMode(appCtx, id)
        val checked = modes.indexOf(current).coerceAtLeast(0)
        val title = voiceModeLabels[id]?.let {
            context.getString(R.string.voice_mode_title) + " · " + it
        } ?: context.getString(R.string.voice_mode_title)
        val builder = AlertDialog.Builder(context)
            .setTitle(title)
            .setSingleChoiceItems(labels, checked) { dlg, which ->
                CarStateVoice.setItemVoiceMode(appCtx, id, modes[which])
                dlg.dismiss()
                applyCarVoiceAvailability()
            }
            .setNegativeButton(R.string.back, null)
        showDialog(builder)
    }

    private fun styleVoiceModeButtons() {
        val p = UiTheme.settingsPalette(UiTheme.isDark(context))
        val density = context.resources.displayMetrics.density
        for ((id, tv) in voiceModeButtons) {
            val mode = CarStateVoice.itemVoiceMode(context.applicationContext, id)
            val labelRes = when (mode) {
                CarStateVoice.VOICE_MODE_AUDIO -> R.string.voice_mode_audio
                CarStateVoice.VOICE_MODE_OFF -> R.string.voice_mode_off
                else -> R.string.voice_mode_tts
            }
            tv.text = context.getString(
                R.string.voice_item_mode_dropdown, context.getString(labelRes)
            )
            tv.setTextColor(if (mode == CarStateVoice.VOICE_MODE_OFF) p.value else p.accent)
            tv.background = GradientDrawable().apply {
                setColor(p.btnBg)
                cornerRadius = 8f * density
            }
        }
    }

    /** 车控播报输入状态：每一项独立按 语音引擎 / 播放音频 / 关闭 展示对应输入控件 */
    private fun applyCarVoiceAvailability() {
        if (!::edGearVoiceP.isInitialized || !::tvGearAudioP.isInitialized) return
        val appCtx = context.applicationContext
        val ttsAvailable = NuiTts(appCtx).isSystemAvailable()
        updatingCarVoiceUi = true
        try {
            styleVoiceModeButtons()
            fun applyField(et: EditText, selector: TextView, mode: String, audioLabel: String) {
                val showAudio = mode == CarStateVoice.VOICE_MODE_AUDIO ||
                    (mode == CarStateVoice.VOICE_MODE_TTS && ttsAvailable == false)
                val showText = mode == CarStateVoice.VOICE_MODE_TTS && !showAudio
                et.visibility = if (showText) View.VISIBLE else View.GONE
                et.isEnabled = showText
                et.alpha = 1f
                selector.visibility = if (showAudio) View.VISIBLE else View.GONE
                selector.isEnabled = showAudio
                selector.alpha = 1f
                selector.text = if (showAudio) context.getString(
                    R.string.voice_audio_dropdown, audioLabel
                ) else ""
            }
            val gearFields = listOf(
                Triple("P", edGearVoiceP, tvGearAudioP),
                Triple("D", edGearVoiceD, tvGearAudioD),
                Triple("N", edGearVoiceN, tvGearAudioN),
                Triple("R", edGearVoiceR, tvGearAudioR)
            )
            for ((gear, et, selector) in gearFields) {
                val want = CarStateVoice.gearVoiceText(appCtx, gear)
                if (et.text.toString() != want) et.setText(want)
                applyField(
                    et, selector,
                    CarStateVoice.gearVoiceMode(appCtx, gear),
                    CarStateVoice.gearAudioLabel(appCtx, gear)
                )
            }
            for (f in doorVoiceViews) {
                val want = CarStateVoice.doorVoiceText(appCtx, f.id)
                if (f.edit.text.toString() != want) f.edit.setText(want)
                applyField(
                    f.edit, f.selector,
                    CarStateVoice.doorVoiceMode(appCtx, f.id),
                    CarStateVoice.doorAudioLabel(appCtx, f.id)
                )
            }
            val holdWant = CarStateVoice.autoHoldVoiceText(appCtx)
            if (edAutoHoldVoiceText.text.toString() != holdWant) {
                edAutoHoldVoiceText.setText(holdWant)
            }
            applyField(
                edAutoHoldVoiceText, tvAutoHoldAudio,
                CarStateVoice.autoHoldVoiceMode(appCtx),
                CarStateVoice.autoHoldAudioLabel(appCtx)
            )
            for ((dir, et, selector) in listOf(
                Triple("left", edTurnVoiceLeft, tvTurnAudioLeft),
                Triple("right", edTurnVoiceRight, tvTurnAudioRight)
            )) {
                val want = CarStateVoice.turnVoiceText(appCtx, dir)
                if (et.text.toString() != want) et.setText(want)
                applyField(
                    et, selector,
                    CarStateVoice.turnVoiceMode(appCtx, dir),
                    CarStateVoice.turnAudioLabel(appCtx, dir)
                )
            }
            val ttsDown = ttsAvailable == false
            findViewById<TextView>(R.id.tvGearVoiceHint)?.text = context.getString(
                if (ttsDown) R.string.gear_voice_fallback_hint else R.string.gear_voice_hint
            )
            (findViewByTag("door_hint") as? TextView)?.text = context.getString(
                if (ttsDown) R.string.door_voice_fallback_hint else R.string.door_voice_hint
            )
            (findViewByTag("turn_hint") as? TextView)?.text = context.getString(
                R.string.turn_voice_hint
            )
            findViewById<TextView>(R.id.tvAutoHoldVoiceHint)?.text = context.getString(
                if (ttsDown) R.string.auto_hold_voice_fallback_hint else R.string.auto_hold_voice_hint
            )
        } finally {
            updatingCarVoiceUi = false
        }
    }

    private fun updateAutoHoldVoiceStatus() {
        val appCtx = context.applicationContext
        val on = CarStateVoice.isAutoHoldVoiceEnabled(appCtx)
        tvAutoHoldVoiceStatus.text = context.getString(
            if (on) R.string.auto_hold_voice_on else R.string.auto_hold_voice_off
        )
    }

    /** 档位语音文字输入框：加载已保存值，编辑即保存（清空即不播报） */
    private fun bindGearVoiceField(viewId: Int, gear: String): EditText {
        val appCtx = context.applicationContext
        val et = findViewById<EditText>(viewId)
        et.setText(CarStateVoice.gearVoiceText(appCtx, gear))
        et.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (updatingCarVoiceUi) return
                CarStateVoice.setGearVoiceText(appCtx, gear, s?.toString().orEmpty())
            }
        })
        return et
    }

    /** 转向语音文字输入框：加载已保存值，编辑即保存（默认空串，留空不播报） */
    private fun bindTurnVoiceField(tag: String, direction: String): EditText {
        val appCtx = context.applicationContext
        val et = findViewByTag(tag) as? EditText
            ?: error("missing view tag: $tag")
        et.setText(CarStateVoice.turnVoiceText(appCtx, direction))
        et.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (updatingCarVoiceUi) return
                CarStateVoice.setTurnVoiceText(appCtx, direction, s?.toString().orEmpty())
            }
        })
        return et
    }

    /** 车门语音文字输入框：加载已保存值，编辑即保存（清空即不播报） */
    private fun bindDoorVoiceField(et: EditText, id: String) {
        val appCtx = context.applicationContext
        et.setText(CarStateVoice.doorVoiceText(appCtx, id))
        et.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (updatingCarVoiceUi) return
                CarStateVoice.setDoorVoiceText(appCtx, id, s?.toString().orEmpty())
            }
        })
    }

    private fun updateAutoCloseWindowsStatus() {
        val on = CarProps.isAutoCloseWindowsEnabled(context.applicationContext)
        tvAutoCloseWindowsStatus.text = context.getString(
            if (on) R.string.auto_close_windows_on else R.string.auto_close_windows_off
        )
    }

    /** 重启 NUI 桌面：清任务栈重新拉起进程 */
    private fun restartDesktop() {
        dismiss()
        val i = context.packageManager.getLaunchIntentForPackage(context.packageName)
        i?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (i != null) context.startActivity(i)
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /** 加载夏天模式下降次数、1→0 延时、每次间隔 */
    private fun renderSummerDelay() {
        val app = context.applicationContext
        edSummerSteps.setText(CarProps.summerSteps(app).toString())
        edSummerHold.setText(CarProps.summerHoldMs(app).toString())
        edSummerGap.setText(CarProps.summerGapMs(app).toString())
    }

    /** 保存夏天模式三个参数；非法/空值回退各自默认，并钳制到允许范围 */
    private fun saveSummerConfig() {
        val app = context.applicationContext
        val steps = (edSummerSteps.text.toString().trim().toIntOrNull() ?: CarProps.DEFAULT_SUMMER_STEPS)
        val savedSteps = CarProps.setSummerSteps(app, steps)
        if (edSummerSteps.text.toString() != savedSteps.toString()) {
            edSummerSteps.setText(savedSteps.toString())
        }
        val hold = (edSummerHold.text.toString().trim().toIntOrNull() ?: CarProps.DEFAULT_SUMMER_HOLD_MS)
        val savedHold = CarProps.setSummerHoldMs(app, hold)
        if (edSummerHold.text.toString() != savedHold.toString()) {
            edSummerHold.setText(savedHold.toString())
        }
        val gap = (edSummerGap.text.toString().trim().toIntOrNull() ?: CarProps.DEFAULT_SUMMER_GAP_MS)
        val savedGap = CarProps.setSummerGapMs(app, gap)
        if (edSummerGap.text.toString() != savedGap.toString()) {
            edSummerGap.setText(savedGap.toString())
        }
    }

    private fun renderMap() {
        tvMapAppValue.text = mapLabelProvider?.invoke().orEmpty()
        edMapLaunch.setText(UiTheme.mapLaunchDelaySec(context).toString())
        edMapReturn.setText(UiTheme.mapReturnDelaySec(context).toString())
        updateCarplayAutoUsbStatus()
    }

    private fun updateCarplayAutoUsbStatus() {
        val on = UsbPhoneAutoPower.isEnabled(context.applicationContext)
        tvCarplayAutoUsbStatus.text = context.getString(
            if (on) R.string.carplay_auto_usb_power_on else R.string.carplay_auto_usb_power_off
        )
    }

    /** 更换绑定地图后刷新面板显示 */
    fun refreshMap() = renderMap()

    /** 保存输入框中的地图延迟配置 */
    private fun saveMapConfig() {
        val launch = edMapLaunch.text.toString().toIntOrNull()
        val ret = edMapReturn.text.toString().toIntOrNull()
        if (launch != null) UiTheme.setMapLaunchDelaySec(context, launch)
        if (ret != null) UiTheme.setMapReturnDelaySec(context, ret)
    }

    /** 保存输入框中的音乐自动启动/返回时刻配置 */
    private fun saveMusicConfig() {
        val sec = edMusicLaunch.text.toString().toIntOrNull()
        val ret = edMusicReturn.text.toString().toIntOrNull()
        if (sec != null) UiTheme.setMusicAutoLaunchDelaySec(context, sec)
        if (ret != null) UiTheme.setMusicAutoReturnDelaySec(context, ret)
    }

    /**
     * 设置面板的窗口几何与圆角跟随 Dock 形态（外观设置里的"悬浮 / 贴边"）：
     * - 悬浮：面板四边各留 8dp（与 dock 栏的上/下边距一致），24dp 圆角；
     * - 贴边：面板上下右齐平、直角，与贯穿式 dock 风格一致。
     * 左缘始终与 dock 栏保持 12dp 间距（口径与桌面地图卡片/应用网格一致）。
     */
    private fun applyPanelShape() {
        val dm = context.resources.displayMetrics
        val edge = UiTheme.dockStyle(context) == UiTheme.DockStyle.EDGE
        // 贴边形态 dock 占 96dp；圆角悬浮形态另有 8dp 左边距，否则面板会压住 dock 栏
        val dockRightDp = if (edge) 96f + 12 else 8f + 96f + 12
        window?.setLayout(
            dm.widthPixels - (dockRightDp * dm.density).toInt(),
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        val inset = if (edge) 0 else (8 * dm.density).toInt()
        findViewById<View>(R.id.settingsRoot).let { root ->
            val lp = (root.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            lp.setMargins(0, inset, inset, inset)
            root.layoutParams = lp
        }
        applyPanelBackground(UiTheme.isDark(context))
    }

    /** 面板底色 + 圆角：悬浮形态 24dp 圆角，贴边形态直角（深浅外观切换时也要保持） */
    private fun applyPanelBackground(dark: Boolean) {
        val dp = context.resources.displayMetrics.density
        val edge = UiTheme.dockStyle(context) == UiTheme.DockStyle.EDGE
        val p = UiTheme.settingsPalette(dark)
        findViewById<View>(R.id.settingsRoot).background = GradientDrawable().apply {
            setColor(p.bg)
            cornerRadius = if (edge) 0f else 24 * dp
        }
    }

    private fun applySettingsTheme() = applySettingsTheme(UiTheme.isDark(context))

    /** 车机昼夜属性变化（跟随系统模式）时，同步刷新已打开的设置弹窗 */
    fun refreshThemeFromSystem() {
        if (!isShowing) return
        applySettingsTheme()
        renderAppearance()
    }

    private fun applySettingsTheme(dark: Boolean) {
        val p = UiTheme.settingsPalette(dark)
        val dp = context.resources.displayMetrics.density
        // 背景带圆角：跟随 Dock 形态（贴边直角 / 悬浮 24dp）
        applyPanelBackground(dark)
        findViewById<TextView>(R.id.titleSettings).setTextColor(p.label)
        findViewById<ImageButton>(R.id.btnBack).imageTintList = ColorStateList.valueOf(p.label)
        findViewById<View>(R.id.contentCard).background = GradientDrawable().apply {
            setColor(p.card); cornerRadius = 14 * dp
        }
        findViewById<TextView>(R.id.groupTitleMusic).setTextColor(p.value)
        findViewById<TextView>(R.id.tvMusicStyleTitle).setTextColor(p.value)
        findViewById<TextView>(R.id.groupTitleSteering).setTextColor(p.value)
        findViewById<TextView>(R.id.groupTitleAppearance).setTextColor(p.value)
        findViewById<View>(R.id.dividerMusic).setBackgroundColor(p.divider)
        findViewById<View>(R.id.dividerSteering).setBackgroundColor(p.divider)
        findViewById<View>(R.id.dividerAdd).setBackgroundColor(p.divider)
        findViewById<View>(R.id.dividerAppearance).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvLyricAlphaValue).setTextColor(p.value)
        findViewById<TextView>(R.id.lyricHint).setTextColor(p.value)
        tvLyricTitle.setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptMusicClassic).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptMusicVinyl).setTextColor(p.label)
        findViewById<TextView>(R.id.checkMusicClassic).setTextColor(p.accent)
        findViewById<TextView>(R.id.checkMusicVinyl).setTextColor(p.accent)
        findViewById<TextView>(R.id.tvOptMusicFloat).setTextColor(p.label)
        findViewById<TextView>(R.id.checkMusicFloat).setTextColor(p.accent)
        findViewById<TextView>(R.id.tvOptDesktopLyric).setTextColor(p.label)
        findViewById<TextView>(R.id.checkDesktopLyric).setTextColor(p.accent)
        findViewById<TextView>(R.id.desktopLyricHint).setTextColor(p.value)
        findViewById<TextView>(R.id.tvLyricStyleTitle).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptLyricStyleDay).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptLyricStyleNight).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptLyricStyleFollow).setTextColor(p.label)
        findViewById<TextView>(R.id.checkLyricStyleDay).setTextColor(p.accent)
        findViewById<TextView>(R.id.checkLyricStyleNight).setTextColor(p.accent)
        findViewById<TextView>(R.id.checkLyricStyleFollow).setTextColor(p.accent)
        findViewById<TextView>(R.id.lyricStyleHint).setTextColor(p.value)
        findViewById<TextView>(R.id.musicFloatHint).setTextColor(p.value)
        findViewById<TextView>(R.id.tvOptMusicAutoLaunch).setTextColor(p.label)
        findViewById<TextView>(R.id.checkMusicAutoLaunch).setTextColor(p.accent)
        findViewById<TextView>(R.id.tvMusicLaunchDelay).setTextColor(p.label)
        findViewById<TextView>(R.id.musicAutoLaunchHint).setTextColor(p.value)
        tvOptSystem.setTextColor(p.label)
        tvOptDark.setTextColor(p.label)
        tvOptLight.setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptFollowMap).setTextColor(p.label)
        findViewById<TextView>(R.id.groupTitleWeatherSource).setTextColor(p.value)
        findViewById<View>(R.id.dividerWeatherSource).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvOptWeatherSourceCar).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptWeatherSourceNui).setTextColor(p.label)
        findViewById<TextView>(R.id.checkWeatherSourceCar).setTextColor(p.accent)
        findViewById<TextView>(R.id.checkWeatherSourceNui).setTextColor(p.accent)
        findViewById<TextView>(R.id.tvWeatherSourceHint).setTextColor(p.value)
        tvOptDockEdge.setTextColor(p.label)
        tvOptDockFloat.setTextColor(p.label)
        tvOptStatusBar.setTextColor(p.label)
        checkStatusBar.setTextColor(p.accent)
        tvOptSystemDock.setTextColor(p.label)
        checkSystemDock.setTextColor(p.accent)
        tvSystemDockHint.setTextColor(p.value)
        tvDockIconTitle.setTextColor(p.label)
        tvAppIconTitle.setTextColor(p.label)
        findViewById<TextView>(R.id.groupTitleDock).setTextColor(p.value)
        findViewById<View>(R.id.dividerDock).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.groupTitleVoice).setTextColor(p.value)
        findViewById<View>(R.id.dividerVoice).setBackgroundColor(p.divider)
        tvOptVoiceFemale.setTextColor(p.label)
        // 地图
        findViewById<TextView>(R.id.groupTitleMap).setTextColor(p.value)
        findViewById<View>(R.id.dividerMap).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvOptMapAutoLaunch).setTextColor(p.label)
        findViewById<TextView>(R.id.checkMapAutoLaunch).setTextColor(p.accent)
        findViewById<TextView>(R.id.tvMapLaunch).setTextColor(p.label)
        findViewById<TextView>(R.id.tvMapReturn).setTextColor(p.label)
        findViewById<TextView>(R.id.tvMapAppTitle).setTextColor(p.label)
        tvMapAppValue.setTextColor(p.value)
        findViewById<TextView>(R.id.tvMapAppHint).setTextColor(p.value)
        findViewById<TextView>(R.id.tvMapHint).setTextColor(p.value)
        findViewById<TextView>(R.id.tvCarplayAutoUsbLabel).setTextColor(p.label)
        tvCarplayAutoUsbStatus.setTextColor(p.value)
        findViewById<TextView>(R.id.tvCarplayAutoUsbHint).setTextColor(p.value)
        edMapLaunch.setTextColor(p.label)
        edMapReturn.setTextColor(p.label)
        // 输入框背景跟随深浅色（浅色=浅灰底深字，深色=深灰底白字，否则深色下看不清）
        val editBg = GradientDrawable().apply {
            setColor(p.btnBg); cornerRadius = 8 * dp
        }
        edMapLaunch.background = editBg
        edMapReturn.background = editBg
        edMusicLaunch.setTextColor(p.label)
        edMusicLaunch.background = editBg
        edMusicReturn.setTextColor(p.label)
        edMusicReturn.background = editBg
        for (labelId in listOf(
            R.id.tvSummerStepsLabel, R.id.tvSummerHoldLabel, R.id.tvSummerGapLabel
        )) findViewById<TextView>(labelId).setTextColor(p.label)
        findViewById<TextView>(R.id.tvSummerDelayHint).setTextColor(p.value)
        for (et in listOf(edSummerSteps, edSummerHold, edSummerGap)) {
            et.setTextColor(p.label)
            et.background = editBg
        }
        findViewById<TextView>(R.id.btnResetGearVoice).setTextColor(p.value)
        findViewById<TextView>(R.id.btnResetAutoHoldVoice).setTextColor(p.value)
        (findViewByTag("turn_reset") as? TextView)?.setTextColor(p.value)
        (findViewByTag("turn_title") as? TextView)?.setTextColor(p.label)
        (findViewByTag("turn_toggle") as? TextView)?.setTextColor(p.value)
        (findViewByTag("turn_hint") as? TextView)?.setTextColor(p.value)
        (findViewByTag("turn_enable_label") as? TextView)?.setTextColor(p.label)
        (findViewByTag("turn_status") as? TextView)?.setTextColor(p.value)
        (findViewByTag("turn_left_label") as? TextView)?.setTextColor(p.label)
        (findViewByTag("turn_right_label") as? TextView)?.setTextColor(p.label)
        for (et in listOf(edTurnVoiceLeft, edTurnVoiceRight)) {
            et.setTextColor(p.label)
            et.background = editBg
        }
        findViewById<TextView>(R.id.groupTitleGearVoice).setTextColor(p.label)
        findViewById<TextView>(R.id.tvGearVoiceHint).setTextColor(p.value)
        styleVoiceModeButtons()
        for (tv in listOf(tvTurnAudioLeft, tvTurnAudioRight)) {
            tv.setTextColor(p.label)
            tv.background = editBg
        }
        for (labelId in listOf(
            R.id.tvGearVoicePLabel, R.id.tvGearVoiceDLabel,
            R.id.tvGearVoiceNLabel, R.id.tvGearVoiceRLabel
        )) findViewById<TextView>(labelId).setTextColor(p.label)
        for (et in listOf(edGearVoiceP, edGearVoiceD, edGearVoiceN, edGearVoiceR)) {
            et.setTextColor(p.label)
            et.background = editBg
        }
        for (tv in listOf(tvGearAudioP, tvGearAudioD, tvGearAudioN, tvGearAudioR)) {
            tv.setTextColor(p.label)
            tv.background = editBg
        }
        findViewById<TextView>(R.id.tvAutoHoldVoiceLabel).setTextColor(p.label)
        tvAutoHoldVoiceStatus.setTextColor(p.value)
        findViewById<TextView>(R.id.tvAutoHoldVoiceTextLabel).setTextColor(p.label)
        findViewById<TextView>(R.id.tvAutoHoldVoiceHint).setTextColor(p.value)
        edAutoHoldVoiceText.setTextColor(p.label)
        edAutoHoldVoiceText.background = editBg
        tvAutoHoldAudio.setTextColor(p.label)
        tvAutoHoldAudio.background = editBg
        (findViewByTag("door_reset") as? TextView)?.setTextColor(p.value)
        (findViewByTag("door_title") as? TextView)?.setTextColor(p.label)
        (findViewByTag("door_hint") as? TextView)?.setTextColor(p.value)
        (findViewByTag("door_toggle") as? TextView)?.setTextColor(p.value)
        (findViewByTag("gear_toggle") as? TextView)?.setTextColor(p.value)
        for (f in doorVoiceViews) {
            f.label.setTextColor(p.label)
            f.edit.setTextColor(p.label)
            f.edit.background = editBg
            f.selector.setTextColor(p.label)
            f.selector.background = editBg
        }
        // 关于
        findViewById<TextView>(R.id.groupTitleAbout).setTextColor(p.value)
        findViewById<View>(R.id.dividerAbout).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvAboutAuthorLabel).setTextColor(p.label)
        findViewById<TextView>(R.id.tvAboutVersionLabel).setTextColor(p.label)
        findViewById<TextView>(R.id.tvAboutPinLabel).setTextColor(p.label)
        findViewById<TextView>(R.id.tvAboutSnLabel).setTextColor(p.label)
        findViewById<TextView>(R.id.tvAboutAuthor).setTextColor(p.value)
        findViewById<TextView>(R.id.tvAboutVersion).setTextColor(p.value)
        findViewById<TextView>(R.id.tvAboutPin).setTextColor(p.value)
        findViewById<TextView>(R.id.tvAboutSn).setTextColor(p.value)
        findViewById<TextView>(R.id.tvAutoCloseWindowsLabel).setTextColor(p.label)
        tvAutoCloseWindowsStatus.setTextColor(p.value)
        findViewById<TextView>(R.id.tvOptRestart).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptFuelAnalysis).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptFuelAnalysisValue).setTextColor(p.value)
        updateLeftMenuFade()
        updateRightPanelFade()
        // 应用
        findViewById<TextView>(R.id.groupTitleApps).setTextColor(p.value)
        findViewById<View>(R.id.dividerApps).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvOptHiddenApps).setTextColor(p.label)
        tvOptVoiceFemale.setTextColor(if (voiceSystemAvailable == false) p.value else p.label)
        findViewById<View>(R.id.optVoiceFemale).isEnabled = voiceSystemAvailable != false
        findViewById<View>(R.id.optVoiceFemale).alpha = if (voiceSystemAvailable == false) 0.4f else 1f
        tvOptVoiceMale.setTextColor(if (voiceSystemAvailable == false || voiceMaleSupported == false) p.value else p.label)
        findViewById<View>(R.id.optVoiceMale).isEnabled = voiceSystemAvailable != false && voiceMaleSupported != false
        findViewById<View>(R.id.optVoiceMale).alpha = if (voiceSystemAvailable == false || voiceMaleSupported == false) 0.4f else 1f
        findViewById<TextView>(R.id.tvVoiceUnavailable).visibility =
            if (voiceSystemAvailable == false) View.VISIBLE else View.GONE
        // 外观 → 壁纸
        findViewById<TextView>(R.id.groupTitleWallpaper).setTextColor(p.value)
        findViewById<View>(R.id.dividerWallpaper).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvOptWallpaperDay).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptWallpaperNight).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptWallpaperMinusDay).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptWallpaperMinusNight).setTextColor(p.label)
        tvWallpaperDayStatus.setTextColor(p.value)
        tvWallpaperNightStatus.setTextColor(p.value)
        tvWallpaperMinusDayStatus.setTextColor(p.value)
        tvWallpaperMinusRandomStatus.setTextColor(p.value)
        tvWallpaperMinusNightStatus.setTextColor(p.value)
        tvWallpaperHint.setTextColor(p.value)
        // 负一屏分组（新增项：大号时钟 / 闲置自动进入 / 等待时间）
        findViewById<TextView>(R.id.groupTitleMinus).setTextColor(p.value)
        findViewById<View>(R.id.dividerMinus1).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvOptAutoMinus).setTextColor(p.label)
        findViewById<TextView>(R.id.checkAutoMinus).setTextColor(p.accent)
        findViewById<View>(R.id.dividerMinus3).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvOptIdleMinutes).setTextColor(p.label)
        findViewById<TextView>(R.id.tvAutoMinusMinutesValue).setTextColor(p.value)
        findViewById<TextView>(R.id.tvMinusIdleHint).setTextColor(p.value)
        checkVoiceFemale.setTextColor(p.accent)
        checkVoiceMale.setTextColor(p.accent)
        checkSystem.setTextColor(p.accent)
        checkDark.setTextColor(p.accent)
        checkLight.setTextColor(p.accent)
        checkDockEdge.setTextColor(p.accent)
        checkDockFloat.setTextColor(p.accent)
        seekLyricAlpha.progressTintList = ColorStateList.valueOf(p.accent)
        seekLyricAlpha.thumbTintList = ColorStateList.valueOf(p.accent)
        seekDockIcon.progressTintList = ColorStateList.valueOf(p.accent)
        seekDockIcon.thumbTintList = ColorStateList.valueOf(p.accent)
        seekAppIcon.progressTintList = ColorStateList.valueOf(p.accent)
        seekAppIcon.thumbTintList = ColorStateList.valueOf(p.accent)
        seekUiDpi.progressTintList = ColorStateList.valueOf(p.accent)
        seekUiDpi.thumbTintList = ColorStateList.valueOf(p.accent)
        findViewById<Button>(R.id.btnAdd).background = RippleDrawable(
            ColorStateList.valueOf(p.ripple), null,
            GradientDrawable().apply { setColor(p.accent); cornerRadius = 12 * dp },
        )
        selectTab(currentTab, dark)
        render(dark)
    }

    private fun renderAppearance() {
        val m = UiTheme.mode(context)
        checkSystem.visibility = if (m == UiTheme.Mode.SYSTEM) View.VISIBLE else View.GONE
        checkDark.visibility = if (m == UiTheme.Mode.DARK) View.VISIBLE else View.GONE
        checkLight.visibility = if (m == UiTheme.Mode.LIGHT) View.VISIBLE else View.GONE
        findViewById<View>(R.id.checkFollowMap).visibility = if (m == UiTheme.Mode.FOLLOW_MAP) View.VISIBLE else View.GONE
        val ds = UiTheme.dockStyle(context)
        checkDockEdge.visibility = if (ds == UiTheme.DockStyle.EDGE) View.VISIBLE else View.GONE
        checkDockFloat.visibility = if (ds == UiTheme.DockStyle.FLOAT) View.VISIBLE else View.GONE
        findViewById<View>(R.id.checkStatusBar).visibility = if (UiTheme.showStatusBar(context)) View.VISIBLE else View.GONE
        checkSystemDock.visibility = if (UiTheme.showSystemDock(context)) View.VISIBLE else View.GONE
        val ws = WeatherFetcher.Source.current(context)
        findViewById<View>(R.id.checkWeatherSourceCar).visibility =
            if (ws == WeatherFetcher.Source.CAR) View.VISIBLE else View.GONE
        findViewById<View>(R.id.checkWeatherSourceNui).visibility =
            if (ws == WeatherFetcher.Source.OPEN_METEO) View.VISIBLE else View.GONE
    }

    private fun renderVoice() {
        val g = NuiTts.voiceGender(context)
        checkVoiceFemale.visibility = if (g == NuiTts.VOICE_FEMALE) View.VISIBLE else View.GONE
        checkVoiceMale.visibility = if (g == NuiTts.VOICE_MALE) View.VISIBLE else View.GONE
    }

    /** 语音感知：隐藏悬浮地图开关 + 无障碍服务是否已开启 */
    /** 调试：无障碍最近读到的文字（停在「声音」页时定时刷新） */
    private fun renderVoiceDebug() {
        val tv = findViewById<TextView>(R.id.tvVoiceLastText) ?: return
        val text = com.nui.launcher.voice.VoiceAssistBus.lastVoiceText
        val at = com.nui.launcher.voice.VoiceAssistBus.lastVoiceTextAt
        tv.text = if (text.isNullOrBlank()) {
            context.getString(R.string.voice_debug_empty)
        } else {
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date(at))
            "$time\n${text.trim()}"
        }
    }

    private fun renderVoiceAssist() {
        val commands = com.nui.launcher.voice.VoiceAssist.commandEnabled(context)
        val serviceOn = com.nui.launcher.voice.VoiceAssist.isServiceEnabled(context)
        findViewById<View>(R.id.checkVoiceCommands).visibility = if (commands) View.VISIBLE else View.GONE
        val state = findViewById<TextView>(R.id.tvVoiceAccessState)
        state.text = context.getString(
            if (serviceOn) R.string.voice_access_service_on else R.string.voice_access_service_off,
        )
        // 服务未开启时强调一下（点这一行会跳到系统无障碍设置）
        state.alpha = if (serviceOn) 0.6f else 1f
        state.setTextColor(
            if (serviceOn) UiTheme.settingsPalette(UiTheme.isDark(context)).value
            else androidx.core.content.ContextCompat.getColor(context, R.color.settings_btn_text),
        )
    }

    private fun renderMusicStyle() {
        val s = MusicHost.musicStyle(context)
        findViewById<View>(R.id.checkMusicClassic).visibility =
            if (s == MusicHost.MusicStyle.CLASSIC) View.VISIBLE else View.GONE
        findViewById<View>(R.id.checkMusicVinyl).visibility =
            if (s == MusicHost.MusicStyle.VINYL) View.VISIBLE else View.GONE
    }

    /** 音乐悬浮显示开关状态（勾选框） */
    private fun renderMusicFloat() {
        findViewById<View>(R.id.checkMusicFloat).visibility =
            if (MusicHost.floatEnabled(context)) View.VISIBLE else View.GONE
    }

    /** 桌面歌词样式选中状态（白天 / 晚上 / 跟随桌面外观） */
    private fun renderLyricStyle() {
        val style = MusicHost.lyricStyle(context)
        findViewById<View>(R.id.checkLyricStyleDay).visibility =
            if (style == MusicHost.LYRIC_STYLE_DAY) View.VISIBLE else View.GONE
        findViewById<View>(R.id.checkLyricStyleNight).visibility =
            if (style == MusicHost.LYRIC_STYLE_NIGHT) View.VISIBLE else View.GONE
        findViewById<View>(R.id.checkLyricStyleFollow).visibility =
            if (style == MusicHost.LYRIC_STYLE_FOLLOW) View.VISIBLE else View.GONE
    }

    /** 显示桌面歌词开关状态（勾选框） */
    private fun renderDesktopLyric() {
        findViewById<View>(R.id.checkDesktopLyric).visibility =
            if (MusicHost.desktopLyricEnabled(context)) View.VISIBLE else View.GONE
    }

    /** 自动启动地图开关状态 */
    private fun renderMapAutoLaunch() {
        findViewById<View>(R.id.checkMapAutoLaunch).visibility =
            if (UiTheme.mapAutoLaunchEnabled(context)) View.VISIBLE else View.GONE
    }

    /** 自动启动音乐开关状态 + 启动/返回时刻输入框 */
    private fun renderMusicAutoLaunch() {
        findViewById<View>(R.id.checkMusicAutoLaunch).visibility =
            if (UiTheme.musicAutoLaunchEnabled(context)) View.VISIBLE else View.GONE
        edMusicLaunch.setText(UiTheme.musicAutoLaunchDelaySec(context).toString())
        edMusicReturn.setText(UiTheme.musicAutoReturnDelaySec(context).toString())
    }

    /** 男声能力检测：系统 TTS 无男声音色时置灰不可点；若当前已选男声则回退女声（不播报）。
     *  引擎不可用（无 TTS 引擎/绑定失败）时男女声都置灰并显示提示。 */
    private fun refreshVoiceSupport() {
        val available = NuiTts(context).isSystemAvailable()
        voiceSystemAvailable = available
        applyCarVoiceAvailability()
        val optFemale = findViewById<View>(R.id.optVoiceFemale)
        val tvFemale = findViewById<TextView>(R.id.tvOptVoiceFemale)
        val optMale = findViewById<View>(R.id.optVoiceMale)
        val tvMale = findViewById<TextView>(R.id.tvOptVoiceMale)
        val tvUnavailable = findViewById<TextView>(R.id.tvVoiceUnavailable)
        val sp = UiTheme.settingsPalette(UiTheme.isDark(context))

        when (available) {
            // 引擎不可用：男女声全部置灰 + 红色提示
            false -> {
                voiceMaleSupported = false
                optFemale.isEnabled = false; optFemale.alpha = 0.4f
                tvFemale.setTextColor(sp.value)
                optMale.isEnabled = false; optMale.alpha = 0.4f
                tvMale.setTextColor(sp.value)
                tvUnavailable.visibility = View.VISIBLE
                if (NuiTts.voiceGender(context) == NuiTts.VOICE_MALE) {
                    NuiTts.setVoiceGender(context, NuiTts.VOICE_FEMALE)
                }
                renderVoice()
            }
            // 引擎初始化中：暂不置灰，轮询等待（最多 ~6s），超时按不可用处理
            null -> {
                if (voiceSupportRetries++ < 12) {
                    findViewById<View>(R.id.optVoiceMale).postDelayed({ refreshVoiceSupport() }, 500)
                } else {
                    voiceMaleSupported = false
                    optFemale.isEnabled = false; optFemale.alpha = 0.4f
                    tvFemale.setTextColor(sp.value)
                    optMale.isEnabled = false; optMale.alpha = 0.4f
                    tvMale.setTextColor(sp.value)
                    tvUnavailable.visibility = View.VISIBLE
                }
            }
            // 引擎可用：按音色支持情况置灰男声
            true -> {
                voiceMaleSupported = NuiTts(context).supportsVoice(NuiTts.VOICE_MALE)
                tvUnavailable.visibility = View.GONE
                optFemale.isEnabled = true; optFemale.alpha = 1f
                tvFemale.setTextColor(sp.label)
                if (voiceMaleSupported == false) {
                    optMale.isEnabled = false; optMale.alpha = 0.4f
                    tvMale.setTextColor(sp.value)
                    if (NuiTts.voiceGender(context) == NuiTts.VOICE_MALE) {
                        NuiTts.setVoiceGender(context, NuiTts.VOICE_FEMALE)
                        renderVoice()
                    }
                } else {
                    optMale.isEnabled = true; optMale.alpha = 1f
                    tvMale.setTextColor(sp.label)
                }
            }
        }
    }

    /** 刷新壁纸槽位状态文字（默认/已设置），宿主选图返回后调用 */
    /** 刷新负一屏分组：闲置自动进入勾选态、等待时间值与可点态 */
    private fun renderMinus() {
        if (!::optAutoMinus.isInitialized) return
        checkAutoMinus.visibility =
            if (UiTheme.autoMinus(context)) View.VISIBLE else View.GONE
        tvAutoMinusMinutesValue.text = UiTheme.formatAutoMinus(UiTheme.autoMinusSeconds(context))
        val enabled = UiTheme.autoMinus(context)
        optAutoMinusMinutes.isEnabled = enabled
        optAutoMinusMinutes.alpha = if (enabled) 1f else 0.4f
    }

    fun refreshWallpaper() {
        tvWallpaperDayStatus.text = wallpaperDisplayName?.invoke(com.nui.launcher.WallpaperController.Slot.DAY)
            ?: context.getString(R.string.wallpaper_default)
        tvWallpaperNightStatus.text = wallpaperDisplayName?.invoke(com.nui.launcher.WallpaperController.Slot.NIGHT)
            ?: context.getString(R.string.wallpaper_default)
        tvWallpaperMinusDayStatus.text = minusWallpaperStatus?.invoke(true) ?: "跟随桌面"
        tvWallpaperMinusNightStatus.text = minusWallpaperStatus?.invoke(false) ?: "跟随桌面"
        tvWallpaperMinusRandomStatus.text = minusRandomStatus?.invoke() ?: "未启用"
    }

    private fun render() = render(UiTheme.isDark(context))

    private fun render(dark: Boolean) {
        val p = UiTheme.settingsPalette(dark)
        val dp = context.resources.displayMetrics.density
        recordList.removeAllViews()
        val records = KeyMapConfig.load(context)
        if (records.isEmpty()) {
            val empty = TextView(context).apply {
                text = "暂无映射，点击下方按钮添加"
                setTextColor(p.value)
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, dp(16))
            }
            recordList.addView(empty)
        }
        records.forEach { rec ->
            val v = LayoutInflater.from(context).inflate(R.layout.item_keymap, recordList, false)
            v.findViewById<TextView>(R.id.tvKeyCode).apply {
                text = "KeyCode: ${rec.keyCode}"
                setTextColor(p.label)
            }
            v.findViewById<TextView>(R.id.tvAction).apply {
                text = KeyMapConfig.actionName(rec.action)
                setTextColor(p.accent)
            }
            v.findViewById<View>(R.id.btnEdit).apply {
                background = RippleDrawable(
                    ColorStateList.valueOf(p.ripple), null,
                    GradientDrawable().apply { setColor(p.btnBg); cornerRadius = 12 * dp },
                )
                setOnClickListener { startEdit(rec) }
            }
            v.findViewById<View>(R.id.btnDelete).apply {
                background = RippleDrawable(
                    ColorStateList.valueOf(p.ripple), null,
                    GradientDrawable().apply { setColor(p.btnBg); cornerRadius = 12 * dp },
                )
                setOnClickListener {
                    KeyMapConfig.remove(context, rec)
                    render()
                }
            }
            recordList.addView(v)
        }
    }

    private fun startEdit(existing: KeyMapRecord?) {
        var keyCode = existing?.keyCode ?: -1
        var action = existing?.action

        val dp = context.resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val p = UiTheme.settingsPalette(context)
        // 每行独立 RippleDrawable 实例：共享同一实例会导致点击波纹状态互相串（点 keycode 行效果显示在操作行）
        fun fieldBg() = RippleDrawable(
            ColorStateList.valueOf(p.ripple), null,
            GradientDrawable().apply { setColor(p.btnBg); cornerRadius = 12 * dp },
        )
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad * 2, pad, pad * 2, pad)
        }
        val tvKey = TextView(context).apply {
            textSize = 18f
            setTextColor(p.label)
            background = fieldBg()
            setPadding(pad, pad, pad, pad)
        }
        val tvAction = TextView(context).apply {
            textSize = 18f
            setTextColor(p.label)
            background = fieldBg()
            setPadding(pad, pad, pad, pad)
        }
        fun refreshTexts() {
            tvKey.text = context.getString(R.string.key_code) +
                (if (keyCode >= 0) "：$keyCode" else "")
            tvAction.text = context.getString(R.string.action_to_run) +
                (action?.let { "：" + KeyMapConfig.actionName(it) } ?: "")
        }
        refreshTexts()
        tvKey.setOnClickListener {
            showKeyCodeInput(keyCode) { code -> keyCode = code; refreshTexts() }
        }
        tvAction.setOnClickListener {
            val names = KeyMapConfig.ACTIONS.values.toList()
            val ids = KeyMapConfig.ACTIONS.keys.toList()
            dialogBuilder()
                .setTitle(R.string.select_action)
                .setItems(names.toTypedArray()) { _, which ->
                    action = ids[which]
                    refreshTexts()
                }
                .let { showDialog(it) }
        }
        root.addView(tvKey)
        root.addView(tvAction, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = pad })

        dialogBuilder()
            .setTitle(if (existing == null) R.string.add_key_mapping else R.string.edit)
            .setView(root)
            .setPositiveButton(R.string.save) { _, _ ->
                if (keyCode >= 0 && action != null) {
                    KeyMapConfig.add(context, KeyMapRecord(keyCode, action!!))
                    render()
                }
            }
            .setNegativeButton(R.string.back, null)
            .let { showDialog(it) }
    }

    private fun dialogBuilder(): AlertDialog.Builder = AlertDialog.Builder(
        context,
        if (UiTheme.isDark(context)) android.R.style.Theme_Material_Dialog
        else android.R.style.Theme_Material_Light_Dialog,
    )

    private fun showKeyCodeInput(current: Int, onKey: (Int) -> Unit) {
        val dp = context.resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val p = UiTheme.settingsPalette(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val et = android.widget.EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "如 88 / 87 / 275"
            setText(if (current >= 0) current.toString() else "")
            setTextColor(p.label)
            setHintTextColor(p.value)
        }
        root.addView(et)
        dialogBuilder()
            .setTitle(R.string.key_code)
            .setView(root)
            .setNeutralButton(R.string.listening_key) { _, _ ->
                listenKey(onKey)
            }
            .setPositiveButton(R.string.save) { _, _ ->
                et.text.toString().trim().toIntOrNull()?.let(onKey)
            }
            .setNegativeButton(R.string.back, null)
            .let { showDialog(it) }
        et.requestFocus()
    }

    /** 统一弹窗显示：显式设置按钮/标题文字颜色（浅色=深字、深色=浅字），
     *  避免车机 ROM / Force Dark 覆盖系统主题导致浅色模式下按钮文字发浅看不清。 */
    private fun showDialog(builder: android.app.AlertDialog.Builder) {
        val dlg = builder.show()
        val dark = UiTheme.isDark(context)
        val btnColor = if (dark) 0xFFF2F2F7.toInt() else 0xFF1C1C1E.toInt()
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(btnColor)
        dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(btnColor)
        dlg.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.setTextColor(btnColor)
    }

    private fun listenKey(onKey: (Int) -> Unit) {
        val p = UiTheme.settingsPalette(context)
        // 主题必须跟随 NUI 深浅色（车机系统 UI 常为深色，用系统默认主题会深底深字看不清）
        val dlg = object : Dialog(
            context,
            if (UiTheme.isDark(context)) android.R.style.Theme_Material_Dialog
            else android.R.style.Theme_Material_Light_Dialog,
        ) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    dismiss()
                    onKey(event.keyCode)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        val tv = TextView(context).apply {
            text = context.getString(R.string.listening_key)
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(p.label)
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        dlg.setContentView(tv)
        dlg.setCancelable(true)
        dlg.show()
    }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    /** 捕获对话框内所有触摸事件，通知宿主重置闲置计时（DOWN/MOVE 各限流一次） */
    private var lastTouchResetMs = 0L

    /** 无动画立即关闭（用于自动进入负一屏等场景，避免浅色背景淡出动画透到负一屏形成白雾） */
    fun dismissImmediate() {
        window?.setWindowAnimations(0)
        dismiss()
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action == android.view.MotionEvent.ACTION_DOWN ||
            (action == android.view.MotionEvent.ACTION_MOVE &&
             android.os.SystemClock.uptimeMillis() - lastTouchResetMs > 2_000L)) {
            lastTouchResetMs = android.os.SystemClock.uptimeMillis()
            onUserTouch?.invoke()
        }
        return super.dispatchTouchEvent(ev)
    }
}
