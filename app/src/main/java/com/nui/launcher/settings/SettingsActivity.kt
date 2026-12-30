package com.nui.launcher.settings

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.nui.launcher.R
import com.nui.launcher.UiTheme
import com.nui.launcher.music.MusicHost
import com.nui.launcher.voice.NuiTts

/** 桌面设置：左侧分类（音乐 / 方向盘 / 外观）+ 右侧详情（iOS 风格） */
class SettingsActivity : AppCompatActivity() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(UiTheme.overrideUiDpi(base))
    }

    private lateinit var recordList: LinearLayout
    // 缓存 view 引用，避免回调中重复 findViewById（拖动滑块时可能返回 null）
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
    private lateinit var tvWallpaperMinusDayStatus: TextView
    private lateinit var tvWallpaperMinusRandomStatus: TextView
    private lateinit var tvWallpaperMinusNightStatus: TextView
    private lateinit var tvWallpaperDayStatus: TextView
    private lateinit var tvWallpaperNightStatus: TextView
    private lateinit var tvWallpaperHint: TextView
    private lateinit var wallpaper: com.nui.launcher.WallpaperController
    private var currentTab = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        applySystemDock()

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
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
        findViewById<View>(R.id.optRestart).setOnClickListener { restartDesktop() }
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

        // 左侧分类切换
        tabMusic.setOnClickListener { selectTab(0) }
        tabSteering.setOnClickListener { selectTab(1) }
        tabAppearance.setOnClickListener { selectTab(2) }
        tabWallpaper.setOnClickListener { selectTab(3) }
        tabVoice.setOnClickListener { selectTab(4) }
        tabMap.setOnClickListener { selectTab(5) }
        tabApps.setOnClickListener { selectTab(6) }
        tabAbout.setOnClickListener { selectTab(7) }
        selectTab(0)

        // 地图：自动启动开关 + 两个延迟配置，输入即时保存
        findViewById<View>(R.id.optMapAutoLaunch).setOnClickListener {
            UiTheme.setMapAutoLaunchEnabled(this, !UiTheme.mapAutoLaunchEnabled(this))
            renderMapAutoLaunch()
        }
        renderMapAutoLaunch()
        edMapLaunch.setOnEditorActionListener { _, _, _ -> saveMapConfig(); true }
        edMapLaunch.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveMapConfig() }
        edMapReturn.setOnEditorActionListener { _, _, _ -> saveMapConfig(); true }
        edMapReturn.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveMapConfig() }
        // 音乐：自动启动延迟配置，输入即时保存
        edMusicLaunch.setOnEditorActionListener { _, _, _ -> saveMusicConfig(); true }
        edMusicLaunch.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveMusicConfig() }
        edMusicReturn.setOnEditorActionListener { _, _, _ -> saveMusicConfig(); true }
        edMusicReturn.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveMusicConfig() }

        // 外观：跟随系统 / 深色 / 浅色（切换后立即整页刷新配色）
        findViewById<View>(R.id.optSystem).setOnClickListener {
            UiTheme.setMode(this, UiTheme.Mode.SYSTEM)
            renderAppearance()
            applySettingsTheme()
        }
        findViewById<View>(R.id.optDark).setOnClickListener {
            UiTheme.setMode(this, UiTheme.Mode.DARK)
            renderAppearance()
            applySettingsTheme()
        }
        findViewById<View>(R.id.optLight).setOnClickListener {
            UiTheme.setMode(this, UiTheme.Mode.LIGHT)
            renderAppearance()
            applySettingsTheme()
        }
        findViewById<View>(R.id.optFollowMap).setOnClickListener {
            UiTheme.setMode(this, UiTheme.Mode.FOLLOW_MAP)
            renderAppearance()
            applySettingsTheme()
        }
        // Dock 形态：贴边（矩形）/ 悬浮（圆角）
        findViewById<View>(R.id.optDockEdge).setOnClickListener {
            UiTheme.setDockStyle(this, UiTheme.DockStyle.EDGE)
            renderAppearance()
        }
        findViewById<View>(R.id.optDockFloat).setOnClickListener {
            UiTheme.setDockStyle(this, UiTheme.DockStyle.FLOAT)
            renderAppearance()
        }
        // 显示顶部状态栏（独立开关）
        optStatusBar.setOnClickListener {
            UiTheme.setShowStatusBar(this, !UiTheme.showStatusBar(this))
            renderAppearance()
            applySettingsTheme()
        }
        // 显示系统 Dock（底部导航栏，独立开关）
        optSystemDock.setOnClickListener {
            UiTheme.setShowSystemDock(this, !UiTheme.showSystemDock(this))
            renderAppearance()
            applySettingsTheme()
        }
        // 语音：女声 / 男声（通用离线语音服务，零下载）
        findViewById<View>(R.id.optVoiceFemale).setOnClickListener {
            android.util.Log.i("NuiTts", "switch_click gender=female")
            NuiTts.setVoiceGender(this, NuiTts.VOICE_FEMALE)
            NuiTts(this).switchVoice(NuiTts.VOICE_FEMALE)
            renderVoice()
        }
        findViewById<View>(R.id.optVoiceMale).setOnClickListener {
            android.util.Log.i("NuiTts", "switch_click gender=male")
            NuiTts.setVoiceGender(this, NuiTts.VOICE_MALE)
            NuiTts(this).switchVoice(NuiTts.VOICE_MALE)
            renderVoice()
        }
        // 男声能力检测：引擎未就绪时先预热，就绪后刷新可用性
        NuiTts(this).warmUp()
        refreshVoiceSupport()
        renderVoice()
        // 外观 → 壁纸：白天 / 晚上（本 Activity 自持控制器，应用于自身根视图做预览）
        wallpaper = com.nui.launcher.WallpaperController(this, findViewById(R.id.settingsRoot))
        wallpaper.applyOnStart()
        optWallpaperDay.setOnClickListener { wallpaper.showMenu(com.nui.launcher.WallpaperController.Slot.DAY) }
        optWallpaperNight.setOnClickListener { wallpaper.showMenu(com.nui.launcher.WallpaperController.Slot.NIGHT) }
        optWallpaperMinusDay.setOnClickListener { wallpaper.showMinusMenu(true) }
        optWallpaperMinusNight.setOnClickListener { wallpaper.showMinusMenu(false) }
        optWallpaperMinusRandom.setOnClickListener { wallpaper.showMinusRandomMenu() }
        refreshWallpaper()
        // 应用 → 管理隐藏应用：点击弹出隐藏列表，可恢复显示
        findViewById<View>(R.id.optHiddenApps).setOnClickListener { showHiddenAppsDialog() }
        // Dock 图标大小：0.6~1.4，默认 1.0（100%），拖动实时保存
        tvDockIconValue.text = "${(UiTheme.dockIconScale(this) * 100).toInt()}%"
        seekDockIcon.apply {
            progress = ((UiTheme.dockIconScale(this@SettingsActivity) - 0.6f) / 0.8f * 80).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val scale = 0.6f + progress / 80f * 0.8f
                        UiTheme.setDockIconScale(this@SettingsActivity, scale)
                        tvDockIconValue.text = "${(scale * 100).toInt()}%"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        // 应用列表图标大小：0.6~1.4，默认 1.0（100%），拖动实时保存
        tvAppIconValue.text = "${(UiTheme.appIconScale(this) * 100).toInt()}%"
        seekAppIcon.apply {
            progress = ((UiTheme.appIconScale(this@SettingsActivity) - 0.6f) / 0.8f * 80).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val scale = 0.6f + progress / 80f * 0.8f
                        UiTheme.setAppIconScale(this@SettingsActivity, scale)
                        tvAppIconValue.text = "${(scale * 100).toInt()}%"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        // 界面 DPI：0=跟随系统；1~200 映射 160~359。改动写入后提示重启生效
        fun updateUiDpiLabel(dpi: Int) {
            tvUiDpiValue.text = if (dpi <= 0) getString(R.string.ui_dpi_follow_system) else "$dpi dpi"
        }
        updateUiDpiLabel(UiTheme.uiDpi(this))
        seekUiDpi.apply {
            max = 200
            progress = UiTheme.uiDpi(this@SettingsActivity).let { if (it <= 0) 0 else it - 159 }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val dpi = if (progress <= 0) 0 else progress + 159
                    UiTheme.setUiDpi(this@SettingsActivity, dpi)
                    updateUiDpiLabel(dpi)
                    if (dpi > 0) {
                        com.nui.launcher.NuiToast.show(this@SettingsActivity, "重启桌面后生效", Toast.LENGTH_SHORT)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        renderAppearance()
        applySettingsTheme()
        // 悬浮歌词背景不透明度（0-100，默认 20，拖动实时保存）
        tvLyricAlphaValue.text = "${MusicHost.lyricBgAlpha(this)}%"
        seekLyricAlpha.apply {
            max = 100
            progress = MusicHost.lyricBgAlpha(this@SettingsActivity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        MusicHost.setLyricBgAlpha(this@SettingsActivity, progress)
                        tvLyricAlphaValue.text = "$progress%"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        // 音乐外观：经典 / 黑胶唱片
        findViewById<View>(R.id.optMusicClassic).setOnClickListener {
            MusicHost.setMusicStyle(this, MusicHost.MusicStyle.CLASSIC)
            renderMusicStyle()
        }
        findViewById<View>(R.id.optMusicVinyl).setOnClickListener {
            MusicHost.setMusicStyle(this, MusicHost.MusicStyle.VINYL)
            renderMusicStyle()
        }
        renderMusicStyle()
        // 显示桌面歌词：播放中无歌词时是否仍显示歌词框（与桌面设置面板同一个偏好）
        findViewById<View>(R.id.optDesktopLyric).setOnClickListener {
            MusicHost.setDesktopLyricEnabled(this, !MusicHost.desktopLyricEnabled(this))
            renderDesktopLyric()
        }
        renderDesktopLyric()
        // 桌面歌词样式：白天 / 晚上 / 跟随桌面外观
        findViewById<View>(R.id.optLyricStyleDay).setOnClickListener {
            MusicHost.setLyricStyle(this, MusicHost.LYRIC_STYLE_DAY)
            renderLyricStyle()
        }
        findViewById<View>(R.id.optLyricStyleNight).setOnClickListener {
            MusicHost.setLyricStyle(this, MusicHost.LYRIC_STYLE_NIGHT)
            renderLyricStyle()
        }
        findViewById<View>(R.id.optLyricStyleFollow).setOnClickListener {
            MusicHost.setLyricStyle(this, MusicHost.LYRIC_STYLE_FOLLOW)
            renderLyricStyle()
        }
        renderLyricStyle()
        // 启动桌面后自动启动音乐：开关 + 延迟秒数
        findViewById<View>(R.id.optMusicAutoLaunch).setOnClickListener {
            UiTheme.setMusicAutoLaunchEnabled(this, !UiTheme.musicAutoLaunchEnabled(this))
            renderMusicAutoLaunch()
        }
        renderMusicAutoLaunch()
    }

    /** 桌面歌词样式选中状态（白天 / 晚上 / 跟随桌面外观） */
    private fun renderLyricStyle() {
        val style = MusicHost.lyricStyle(this)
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
            if (MusicHost.desktopLyricEnabled(this)) View.VISIBLE else View.GONE
    }

    /** 自动启动地图开关状态 */
    private fun renderMapAutoLaunch() {
        findViewById<View>(R.id.checkMapAutoLaunch).visibility =
            if (UiTheme.mapAutoLaunchEnabled(this)) View.VISIBLE else View.GONE
    }

    /** 自动启动音乐开关状态 + 延迟输入框 */
    private fun renderMusicAutoLaunch() {
        findViewById<View>(R.id.checkMusicAutoLaunch).visibility =
            if (UiTheme.musicAutoLaunchEnabled(this)) View.VISIBLE else View.GONE
        edMusicLaunch.setText(UiTheme.musicAutoLaunchDelaySec(this).toString())
        edMusicReturn.setText(UiTheme.musicAutoReturnDelaySec(this).toString())
    }

    /** 切换分类：0=音乐，1=方向盘，2=外观 */
    private fun selectTab(index: Int) = selectTab(index, UiTheme.isDark(this))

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
    }

    /** 应用管理：列出已隐藏的应用，点击恢复显示 */
    private fun renderApps() {
        val hidden = com.nui.launcher.HiddenApps.hiddenSet(this)
        findViewById<View>(R.id.optHiddenApps).visibility = View.VISIBLE
        if (hidden.isEmpty()) {
            com.nui.launcher.NuiToast.show(this, getString(R.string.no_hidden_apps), Toast.LENGTH_SHORT)
        }
    }

    /** 弹出已隐藏应用列表，点击恢复 */
    private fun showHiddenAppsDialog() {
        val hidden = com.nui.launcher.HiddenApps.hiddenSet(this).toMutableList()
        if (hidden.isEmpty()) {
            com.nui.launcher.NuiToast.show(this, getString(R.string.no_hidden_apps), Toast.LENGTH_SHORT)
            return
        }
        val pm = packageManager
        val items = hidden.mapNotNull { pkg ->
            runCatching {
                val label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                label to pkg
            }.getOrNull()
        }
        if (items.isEmpty()) {
            com.nui.launcher.NuiToast.show(this, getString(R.string.no_hidden_apps), Toast.LENGTH_SHORT)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.manage_hidden_apps)
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                val pkg = items[which].second
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.restore_confirm_title, items[which].first))
                    .setMessage(R.string.restore)
                    .setPositiveButton(R.string.restore) { _, _ ->
                        com.nui.launcher.HiddenApps.unhide(this, pkg)
                        com.nui.launcher.NuiToast.show(
                            this, getString(R.string.restore_done, items[which].first), Toast.LENGTH_SHORT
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
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: ""
        findViewById<TextView>(R.id.tvAboutVersion).text = ver
    }

    /** 左侧菜单底部渐隐：内容超出可视区（可向下滚动）时显示，提示还有更多分类 */
    private fun updateLeftMenuFade() {
        val scroll = findViewById<android.widget.ScrollView>(R.id.leftMenuScroll) ?: return
        val fade = findViewById<View>(R.id.leftMenuFade) ?: return
        val p = UiTheme.settingsPalette(UiTheme.isDark(this))
        fade.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, p.bg)
        )
        findViewById<TextView>(R.id.leftMenuFadeArrow)?.setTextColor(p.label)
        scroll.post {
            fade.visibility = if (scroll.canScrollVertically(1)) View.VISIBLE else View.GONE
        }
    }

    /** 右侧面板底部渐隐+箭头：内容超出可视区（可向下滚动）时显示 */
    private fun updateRightPanelFade() {
        val scroll = findViewById<android.widget.ScrollView>(R.id.rightPanelScroll) ?: return
        val fade = findViewById<View>(R.id.rightPanelFade) ?: return
        val p = UiTheme.settingsPalette(UiTheme.isDark(this))
        fade.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, p.bg)
        )
        findViewById<TextView>(R.id.rightPanelFadeArrow)?.setTextColor(p.label)
        scroll.post {
            fade.visibility = if (scroll.canScrollVertically(1)) View.VISIBLE else View.GONE
        }
    }

    /** 重启 NUI 桌面：清任务栈重新拉起进程 */
    private fun restartDesktop() {
        val i = packageManager.getLaunchIntentForPackage(packageName)
        i?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (i != null) startActivity(i)
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /** 读取地图延迟配置填充输入框 */
    private fun renderMap() {
        edMapLaunch.setText(UiTheme.mapLaunchDelaySec(this).toString())
        edMapReturn.setText(UiTheme.mapReturnDelaySec(this).toString())
    }

    /** 保存输入框中的地图延迟配置 */
    private fun saveMapConfig() {
        val launch = edMapLaunch.text.toString().toIntOrNull()
        val ret = edMapReturn.text.toString().toIntOrNull()
        if (launch != null) UiTheme.setMapLaunchDelaySec(this, launch)
        if (ret != null) UiTheme.setMapReturnDelaySec(this, ret)
    }

    /** 保存输入框中的音乐自动启动/返回时刻配置 */
    private fun saveMusicConfig() {
        val sec = edMusicLaunch.text.toString().toIntOrNull()
        val ret = edMusicReturn.text.toString().toIntOrNull()
        if (sec != null) UiTheme.setMusicAutoLaunchDelaySec(this, sec)
        if (ret != null) UiTheme.setMusicAutoReturnDelaySec(this, ret)
    }

    /** 设置页跟随深浅模式：整页配色动态应用（系统切深浅时自动跟随） */
    private fun applySettingsTheme() = applySettingsTheme(UiTheme.isDark(this))

    private fun applySettingsTheme(dark: Boolean) {
        val p = UiTheme.settingsPalette(dark)
        val dp = resources.displayMetrics.density
        findViewById<View>(R.id.settingsRoot).setBackgroundColor(p.bg)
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
        findViewById<TextView>(R.id.tvOptMusicClassic).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptMusicVinyl).setTextColor(p.label)
        findViewById<TextView>(R.id.checkMusicClassic).setTextColor(p.accent)
        findViewById<TextView>(R.id.checkMusicVinyl).setTextColor(p.accent)
        findViewById<TextView>(R.id.lyricHint).setTextColor(p.value)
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
        findViewById<TextView>(R.id.tvOptMusicAutoLaunch).setTextColor(p.label)
        findViewById<TextView>(R.id.checkMusicAutoLaunch).setTextColor(p.accent)
        findViewById<TextView>(R.id.tvMusicLaunchDelay).setTextColor(p.label)
        findViewById<TextView>(R.id.musicAutoLaunchHint).setTextColor(p.value)
        tvLyricTitle.setTextColor(p.label)
        tvOptSystem.setTextColor(p.label)
        tvOptDark.setTextColor(p.label)
        tvOptLight.setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptFollowMap).setTextColor(p.label)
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
        tvOptVoiceFemale.setTextColor(if (voiceSystemAvailable == false) p.value else p.label)
        findViewById<View>(R.id.optVoiceFemale).isEnabled = voiceSystemAvailable != false
        findViewById<View>(R.id.optVoiceFemale).alpha = if (voiceSystemAvailable == false) 0.4f else 1f
        tvOptVoiceMale.setTextColor(if (voiceSystemAvailable == false || voiceMaleSupported == false) p.value else p.label)
        findViewById<View>(R.id.optVoiceMale).isEnabled = voiceSystemAvailable != false && voiceMaleSupported != false
        findViewById<View>(R.id.optVoiceMale).alpha = if (voiceSystemAvailable == false || voiceMaleSupported == false) 0.4f else 1f
        findViewById<TextView>(R.id.tvVoiceUnavailable).visibility =
            if (voiceSystemAvailable == false) View.VISIBLE else View.GONE
        // 地图
        findViewById<TextView>(R.id.groupTitleMap).setTextColor(p.value)
        findViewById<View>(R.id.dividerMap).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvOptMapAutoLaunch).setTextColor(p.label)
        findViewById<TextView>(R.id.checkMapAutoLaunch).setTextColor(p.accent)
        findViewById<TextView>(R.id.tvMapLaunch).setTextColor(p.label)
        findViewById<TextView>(R.id.tvMapReturn).setTextColor(p.label)
        findViewById<TextView>(R.id.tvMapHint).setTextColor(p.value)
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
        // 关于
        findViewById<TextView>(R.id.groupTitleAbout).setTextColor(p.value)
        findViewById<View>(R.id.dividerAbout).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvAboutAuthorLabel).setTextColor(p.label)
        findViewById<TextView>(R.id.tvAboutVersionLabel).setTextColor(p.label)
        findViewById<TextView>(R.id.tvAboutAuthor).setTextColor(p.value)
        findViewById<TextView>(R.id.tvAboutVersion).setTextColor(p.value)
        findViewById<TextView>(R.id.tvOptRestart).setTextColor(p.label)
        updateLeftMenuFade()
        updateRightPanelFade()
        // 应用
        findViewById<TextView>(R.id.groupTitleApps).setTextColor(p.value)
        findViewById<View>(R.id.dividerApps).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvOptHiddenApps).setTextColor(p.label)
        // 外观 → 壁纸
        findViewById<TextView>(R.id.groupTitleWallpaper).setTextColor(p.value)
        findViewById<View>(R.id.dividerWallpaper).setBackgroundColor(p.divider)
        findViewById<TextView>(R.id.tvOptWallpaperDay).setTextColor(p.label)
        findViewById<TextView>(R.id.tvOptWallpaperNight).setTextColor(p.label)
        tvWallpaperDayStatus.setTextColor(p.value)
        tvWallpaperNightStatus.setTextColor(p.value)
        tvWallpaperHint.setTextColor(p.value)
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
        // 刷新当前 tab 高亮/文字色
        selectTab(currentTab, dark)
        render(dark)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySettingsTheme(UiTheme.isDark(this, newConfig))
        renderAppearance()
    }

    /** 按当前外观模式 + Dock 形态刷新勾选 */
    private fun renderAppearance() {
        val m = UiTheme.mode(this)
        checkSystem.visibility = if (m == UiTheme.Mode.SYSTEM) View.VISIBLE else View.GONE
        checkDark.visibility = if (m == UiTheme.Mode.DARK) View.VISIBLE else View.GONE
        checkLight.visibility = if (m == UiTheme.Mode.LIGHT) View.VISIBLE else View.GONE
        findViewById<View>(R.id.checkFollowMap).visibility = if (m == UiTheme.Mode.FOLLOW_MAP) View.VISIBLE else View.GONE
        val ds = UiTheme.dockStyle(this)
        checkDockEdge.visibility = if (ds == UiTheme.DockStyle.EDGE) View.VISIBLE else View.GONE
        checkDockFloat.visibility = if (ds == UiTheme.DockStyle.FLOAT) View.VISIBLE else View.GONE
        checkStatusBar.visibility = if (UiTheme.showStatusBar(this)) View.VISIBLE else View.GONE
        checkSystemDock.visibility = if (UiTheme.showSystemDock(this)) View.VISIBLE else View.GONE
    }

    /** 按当前音色选择刷新勾选 */
    private fun renderVoice() {
        val g = NuiTts.voiceGender(this)
        checkVoiceFemale.visibility = if (g == NuiTts.VOICE_FEMALE) View.VISIBLE else View.GONE
        checkVoiceMale.visibility = if (g == NuiTts.VOICE_MALE) View.VISIBLE else View.GONE
    }

    /** 按当前音乐外观刷新勾选 */
    private fun renderMusicStyle() {
        val s = MusicHost.musicStyle(this)
        findViewById<View>(R.id.checkMusicClassic).visibility =
            if (s == MusicHost.MusicStyle.CLASSIC) View.VISIBLE else View.GONE
        findViewById<View>(R.id.checkMusicVinyl).visibility =
            if (s == MusicHost.MusicStyle.VINYL) View.VISIBLE else View.GONE
    }

    /** 男声能力检测：系统 TTS 无男声音色时置灰不可点；若当前已选男声则回退女声（不播报）。
     *  引擎不可用（无 TTS 引擎/绑定失败）时男女声都置灰并显示提示。 */
    private fun refreshVoiceSupport() {
        val available = NuiTts(this).isSystemAvailable()
        voiceSystemAvailable = available
        val optFemale = findViewById<View>(R.id.optVoiceFemale)
        val tvFemale = findViewById<TextView>(R.id.tvOptVoiceFemale)
        val optMale = findViewById<View>(R.id.optVoiceMale)
        val tvMale = findViewById<TextView>(R.id.tvOptVoiceMale)
        val tvUnavailable = findViewById<TextView>(R.id.tvVoiceUnavailable)
        val sp = UiTheme.settingsPalette(UiTheme.isDark(this))

        when (available) {
            false -> {
                voiceMaleSupported = false
                optFemale.isEnabled = false; optFemale.alpha = 0.4f
                tvFemale.setTextColor(sp.value)
                optMale.isEnabled = false; optMale.alpha = 0.4f
                tvMale.setTextColor(sp.value)
                tvUnavailable.visibility = View.VISIBLE
                if (NuiTts.voiceGender(this) == NuiTts.VOICE_MALE) {
                    NuiTts.setVoiceGender(this, NuiTts.VOICE_FEMALE)
                }
                renderVoice()
            }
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
            true -> {
                voiceMaleSupported = NuiTts(this).supportsVoice(NuiTts.VOICE_MALE)
                tvUnavailable.visibility = View.GONE
                optFemale.isEnabled = true; optFemale.alpha = 1f
                tvFemale.setTextColor(sp.label)
                if (voiceMaleSupported == false) {
                    optMale.isEnabled = false; optMale.alpha = 0.4f
                    tvMale.setTextColor(sp.value)
                    if (NuiTts.voiceGender(this) == NuiTts.VOICE_MALE) {
                        NuiTts.setVoiceGender(this, NuiTts.VOICE_FEMALE)
                        renderVoice()
                    }
                } else {
                    optMale.isEnabled = true; optMale.alpha = 1f
                    tvMale.setTextColor(sp.label)
                }
            }
        }
    }

    /** 刷新壁纸槽位状态文字（默认/文件名） */
    private fun refreshWallpaper() {
        tvWallpaperDayStatus.text = wallpaper.wallpaperDisplayName(com.nui.launcher.WallpaperController.Slot.DAY) ?: getString(R.string.wallpaper_default)
        tvWallpaperNightStatus.text = wallpaper.wallpaperDisplayName(com.nui.launcher.WallpaperController.Slot.NIGHT) ?: getString(R.string.wallpaper_default)
        // 负一屏白天/晚上壁纸：跟随桌面 / 文件名
        tvWallpaperMinusDayStatus.text = wallpaper.minusWallpaperDisplayName(true) ?: "跟随桌面"
        tvWallpaperMinusNightStatus.text = wallpaper.minusWallpaperDisplayName(false) ?: "跟随桌面"
        tvWallpaperMinusRandomStatus.text = wallpaper.minusRandomFolderName() ?: "未启用"
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val wc = com.nui.launcher.WallpaperController
        if (requestCode == wc.REQ_PICK) {
            if (::wallpaper.isInitialized) wallpaper.onActivityResult(requestCode, resultCode, data)
            refreshWallpaper()
        } else if (requestCode == wc.REQ_PICK_MINUS_DAY || requestCode == wc.REQ_PICK_MINUS_NIGHT) {
            if (::wallpaper.isInitialized) wallpaper.onMinusActivityResult(requestCode, resultCode, data)
            refreshWallpaper()
        } else if (requestCode == wc.REQ_PICK_MINUS_DIR) {
            // 随机壁纸：选了文件夹后立即抽一张并刷新状态文字
            if (::wallpaper.isInitialized) wallpaper.onMinusDirActivityResult(requestCode, resultCode, data)
            refreshWallpaper()
        }
    }

    override fun onResume() {
        super.onResume()
        render()
        renderAppearance()
        renderMap()
        renderAbout()
    }

    private fun render() = render(UiTheme.isDark(this))

    private fun render(dark: Boolean) {
        val p = UiTheme.settingsPalette(dark)
        val dp = resources.displayMetrics.density
        recordList.removeAllViews()
        val records = KeyMapConfig.load(this)
        if (records.isEmpty()) {
            val empty = TextView(this).apply {
                text = "暂无映射，点击下方按钮添加"
                setTextColor(p.value)
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, dp(16))
            }
            recordList.addView(empty)
        }
        records.forEach { rec ->
            val v = layoutInflater.inflate(R.layout.item_keymap, recordList, false)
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
                    KeyMapConfig.remove(this@SettingsActivity, rec)
                    render()
                }
            }
            recordList.addView(v)
        }
    }

    /** 编辑/新增映射：监听 keycode + 选择操作 + 保存 */
    private fun startEdit(existing: KeyMapRecord?) {
        var keyCode = existing?.keyCode ?: -1
        var action = existing?.action

        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val p = UiTheme.settingsPalette(this)
        // 两个字段必须各自独立 RippleDrawable：共享同一实例时 state 联动，
        // 点击上一行(keycode) ripple 会显示在下一行(操作)
        fun fieldBg() = RippleDrawable(
            ColorStateList.valueOf(p.ripple), null,
            GradientDrawable().apply { setColor(p.btnBg); cornerRadius = 12 * dp },
        )
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad * 2, pad, pad * 2, pad)
        }
        val tvKey = TextView(this).apply {
            textSize = 18f
            setTextColor(p.label)
            background = fieldBg()
            setPadding(pad, pad, pad, pad)
        }
        val tvAction = TextView(this).apply {
            textSize = 18f
            setTextColor(p.label)
            background = fieldBg()
            setPadding(pad, pad, pad, pad)
        }
        fun refreshTexts() {
            tvKey.text = getString(R.string.key_code) +
                (if (keyCode >= 0) "：$keyCode" else "")
            tvAction.text = getString(R.string.action_to_run) +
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
                    // 编辑已有映射：先移除原记录（可能改了 keyCode，add 只按新 keyCode 去重，
                    // 直接 add 会让旧 keyCode 记录残留 → 一条变两条）
                    if (existing != null) {
                        KeyMapConfig.remove(this, existing)
                    }
                    KeyMapConfig.add(this, KeyMapRecord(keyCode, action!!))
                    render()
                }
            }
            .setNegativeButton(R.string.back, null)
            .let { showDialog(it) }
    }

    /** 对话框跟随深浅模式 */
    private fun dialogBuilder(): AlertDialog.Builder = AlertDialog.Builder(
        this,
        if (UiTheme.isDark(this)) android.R.style.Theme_Material_Dialog
        else android.R.style.Theme_Material_Light_Dialog,
    )

    /** 统一弹窗显示：显式设置按钮/标题文字颜色（浅色=深字、深色=浅字），
     *  避免车机 ROM / Force Dark 覆盖系统主题导致浅色模式下按钮文字发浅看不清。 */
    private fun showDialog(builder: android.app.AlertDialog.Builder) {
        val dlg = builder.show()
        val dark = UiTheme.isDark(this)
        val btnColor = if (dark) 0xFFF2F2F7.toInt() else 0xFF1C1C1E.toInt()
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(btnColor)
        dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(btnColor)
        dlg.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.setTextColor(btnColor)
    }

    /** 手动输入 keycode，也可点"监听按键"物理捕获 */
    private fun showKeyCodeInput(current: Int, onKey: (Int) -> Unit) {
        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val p = UiTheme.settingsPalette(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val et = android.widget.EditText(this).apply {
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

    /** 监听物理按键：Dialog 拦截 dispatchKeyEvent */
    private fun listenKey(onKey: (Int) -> Unit) {
        val p = UiTheme.settingsPalette(this)
        // 主题必须跟随 NUI 深浅色（车机系统 UI 常为深色，用系统默认主题会深底深字看不清）
        val dlg = object : Dialog(
            this,
            if (UiTheme.isDark(this)) android.R.style.Theme_Material_Dialog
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
        val tv = TextView(this).apply {
            text = getString(R.string.listening_hint)
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(p.label)
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        dlg.setContentView(tv)
        dlg.setCancelable(true)
        dlg.show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /**
     * 与主桌面一致的系统栏显隐：跟随"显示状态栏 / 显示系统 Dock"两个开关，
     * 否则独立 Activity 打开时系统导航栏（车机底部 docker 栏）会强制显示。
     * 状态栏/Dock 显示时通过 insets 让位，内容不被遮挡。
     */
    private fun applySystemDock() {
        val showStatus = UiTheme.showStatusBar(this)
        val showDock = UiTheme.showSystemDock(this)
        if (showStatus) window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        else window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (!showStatus && !showDock) window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)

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

        // 系统栏显示时让位：顶部/底部加 inset padding（叠加布局本身的 24dp padding）
        findViewById<View>(R.id.settingsRoot)?.setOnApplyWindowInsetsListener { v, insets ->
            val base = dp(24)
            val top = if (UiTheme.showStatusBar(this)) insets.getSystemWindowInsetTop() else 0
            val bottom = if (UiTheme.showSystemDock(this)) insets.getSystemWindowInsetBottom() else 0
            v.setPadding(base, base + top, base, base + bottom)
            insets
        }
        findViewById<View>(R.id.settingsRoot)?.requestApplyInsets()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !UiTheme.showStatusBar(this) && !UiTheme.showSystemDock(this)) {
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }
}
