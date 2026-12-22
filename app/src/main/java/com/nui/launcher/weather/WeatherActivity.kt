package com.nui.launcher.weather

import android.Manifest
import android.content.Context
import com.nui.launcher.UiTheme
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.nui.launcher.NuiToast
import com.nui.launcher.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 全屏天气页：
 * - 全屏动态天气背景（[WeatherSurfaceView] 绘制晴/雨/雪/云/雷/雾动画）
 * - 当前实况（大温度 + 天气 + 体感/湿度/风）+ 逐小时 + 逐日预报
 * - 重大天气预警横幅
 * - 语音播报（TTS）：首次成功获取到天气后自动播报；后续刷新发现新的重大天气突发时自动播报
 */
class WeatherActivity : AppCompatActivity() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(UiTheme.overrideUiDpi(base))
    }

    private lateinit var surface: WeatherSurfaceView
    private lateinit var weatherFetcher: WeatherFetcher
    private lateinit var voice: WeatherVoice

    private var tvCity: TextView? = null
    private var tvDate: TextView? = null
    private var tvTemp: TextView? = null
    private var tvDesc: TextView? = null
    private var tvMeta: TextView? = null
    private var alertBanner: LinearLayout? = null
    private var alertText: TextView? = null
    private var hourlyRow: LinearLayout? = null
    private var hourlyTitle: TextView? = null
    private var hourlyScroll: HorizontalScrollView? = null
    private var dailyCol: LinearLayout? = null
    private var tvStatus: TextView? = null

    private var lastInfo: WeatherFetcher.WeatherInfo? = null

    private val handler = Handler(Looper.getMainLooper())
    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock()
            handler.postDelayed(this, 1000L)
        }
    }

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private fun dpf(v: Int) = v * density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 窗口属性：右侧面板，宽度占除 dock 栏外的区域，背景透明，dock 栏始终可见。
        // 面板形状（贴边直角 / 悬浮圆角）跟随桌面设置里的 Dock 形态，口径与 SettingsDialog 一致。
        val dm = resources.displayMetrics
        val edge = isEdgeStyle()
        val dockRightDp = if (edge) 96f + 12 else 8f + 96f + 12
        window.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setGravity(Gravity.END or Gravity.BOTTOM)
            setLayout(dm.widthPixels - (dockRightDp * dm.density).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
        }
        setContentView(buildUi())

        voice = WeatherVoice(this)

        weatherFetcher = WeatherFetcher(this)
        weatherFetcher.onWeatherReady = { info ->
            lastInfo = info
            render(info)
            voice.onWeather(info)
        }
        loadLocationAndFetch()
    }

    // ===================== UI 构建 =====================

    /** 桌面 Dock 形态是"贴边"（直角）还是"悬浮"（圆角）；天气面板跟随同一设置 */
    private fun isEdgeStyle() = UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE

    private fun buildUi(): View {
        val edge = isEdgeStyle()
        val inset = if (edge) 0 else dp(8)          // 悬浮形态：四边各留 8dp，与桌面卡片一致
        val radius = if (edge) 0f else dpf(24)      // 悬浮形态：24dp 圆角；贴边形态：直角

        // 外层：只负责给内容留边距（贴边形态为 0，铺满）
        val outer = FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) }

        // 内层：真正的内容容器，圆角 + 裁剪（天气动画层也会被裁进圆角里）
        val root = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = radius
            }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    if (radius <= 0f) outline.setRect(0, 0, view.width, view.height)
                    else outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
        }
        outer.addView(root, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT).apply {
            setMargins(0, inset, inset, inset)
        })

        // 全屏特效背景
        surface = WeatherSurfaceView(this)
        surface.effect = "clear"
        surface.isDay = true
        root.addView(surface, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // 顶部渐变遮罩，保证顶部文字可读
        val topScrim = View(this)
        topScrim.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x66000000.toInt(), 0x00000000.toInt())
        )
        root.addView(topScrim, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(120),
            Gravity.TOP))

        // 底部渐变遮罩，保证预报区可读
        val bottomScrim = View(this)
        bottomScrim.background = GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(0x99000000.toInt(), 0x00000000.toInt())
        )
        root.addView(bottomScrim, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(300),
            Gravity.BOTTOM))

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(18), dp(28), dp(18))
        }
        root.addView(column, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        column.addView(buildTopBar())
        column.addView(buildAlertBanner())
        column.addView(buildCurrent(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.85f))
        column.addView(buildForecast(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.15f))

        return outer
    }

    private fun textView(
        text: String,
        sizeSp: Float,
        color: Int = Color.WHITE,
        bold: Boolean = false,
        gravity: Int = Gravity.START,
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        typeface = android.graphics.Typeface.create(
            "sans-serif", if (bold) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        this.gravity = gravity
        includeFontPadding = false
    }

    private fun topButton(iconRes: Int, contentDesc: String, onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageResource(iconRes)
            contentDescription = contentDesc
            background = roundedBg(0x33000000.toInt(), dp(16))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { onClick() }
        }

    private fun roundedBg(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
            setStroke(1, 0x22FFFFFF.toInt())
        }

    private fun buildTopBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bar.addView(topButton(R.drawable.ic_back, "返回") { finish() },
            LinearLayout.LayoutParams(dp(52), dp(52)))

        val loc = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        tvCity = textView("定位中…", 26f, bold = true)
        tvDate = textView("", 15f, 0xCCFFFFFF.toInt())
        loc.addView(tvCity)
        loc.addView(tvDate, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })
        bar.addView(loc, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // 语音播报按钮：文字圆角按钮
        val voiceBtn = TextView(this).apply {
            text = "🔊 播报"
            textSize = 18f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = roundedBg(0x33000000.toInt(), dp(24))
            setOnClickListener { replayVoice() }
        }
        bar.addView(voiceBtn)
        return bar
    }

    private fun buildAlertBanner(): LinearLayout {
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = roundedBg(0xCCB3261E.toInt(), dp(16))
            visibility = View.GONE
        }
        val tag = textView("⚠", 22f, bold = true)
        banner.addView(tag)
        alertText = textView("", 17f, bold = true).apply {
            setPadding(dp(12), 0, 0, 0)
        }
        banner.addView(alertText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        alertBanner = banner
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(10)
        banner.layoutParams = lp
        return banner
    }

    private fun buildCurrent(): LinearLayout {
        // 实况区加一层淡色底 + 文字投影：云/雨粒子飘过时白字不会糊在白云里
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(20), dp(24), dp(20))
            background = roundedBg(0x260B1426, dp(28))
        }
        tvTemp = textView("--°", 104f, bold = true, gravity = Gravity.CENTER).apply {
            setShadowLayer(dp(10).toFloat(), 0f, dp(3).toFloat(), 0x77000000)
        }
        tvDesc = textView("正在获取天气…", 34f, gravity = Gravity.CENTER).apply {
            setTextColor(0xF2FFFFFF.toInt())
            setShadowLayer(dp(8).toFloat(), 0f, dp(2).toFloat(), 0x77000000)
        }
        tvMeta = textView("", 19f, 0xE6FFFFFF.toInt(), gravity = Gravity.CENTER).apply {
            setShadowLayer(dp(6).toFloat(), 0f, dp(2).toFloat(), 0x77000000)
        }
        tvStatus = textView("首次获取成功后将自动语音播报天气", 14f, 0x99FFFFFF.toInt(), gravity = Gravity.CENTER)

        box.addView(tvTemp)
        box.addView(tvDesc, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        box.addView(tvMeta, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        box.addView(tvStatus, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        return box
    }

    private fun buildForecast(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(12))
            background = roundedBg(0x4D0B1426.toInt(), dp(20))
        }

        val title = textView("逐小时预报", 17f, 0xE6FFFFFF.toInt(), bold = true)
        hourlyTitle = title
        panel.addView(title)

        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        hourlyScroll = scroll
        val hRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        hourlyRow = hRow
        scroll.addView(hRow, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })

        val title2 = textView("未来 5 天", 17f, 0xE6FFFFFF.toInt(), bold = true)
        panel.addView(title2, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })

        dailyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        panel.addView(dailyCol, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(6) })

        return panel
    }

    private fun renderHourly(info: WeatherFetcher.WeatherInfo) {
        val row = hourlyRow ?: return
        row.removeAllViews()
        // 车机百度车载接口不提供逐小时数据：整块隐藏，免得留一大片空面板
        if (info.hourly.isEmpty()) {
            hourlyTitle?.visibility = View.GONE
            hourlyScroll?.visibility = View.GONE
            return
        }
        hourlyTitle?.visibility = View.VISIBLE
        hourlyScroll?.visibility = View.VISIBLE
        info.hourly.take(12).forEach { p ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
            item.addView(textView(p.time, 15f, 0xD9FFFFFF.toInt(), gravity = Gravity.CENTER))
            item.addView(textView(weatherFetcher.codeToIcon(p.weatherCode), 26f, gravity = Gravity.CENTER),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
            item.addView(textView("${p.temperature.toInt()}°", 19f, bold = true, gravity = Gravity.CENTER),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
            if (p.precipProb >= 30) {
                item.addView(textView("${p.precipProb}%", 12f, 0xFF9AD6FF.toInt(), gravity = Gravity.CENTER),
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(1) })
            }
            row.addView(item)
        }
    }

    private fun renderDaily(info: WeatherFetcher.WeatherInfo) {
        val col = dailyCol ?: return
        col.removeAllViews()
        val weekdayFmt = SimpleDateFormat("EEEE", Locale.CHINA)
        info.daily.forEachIndexed { index, d ->
            val label = if (index == 0) "今天" else weekdayName(weekdayFmt, d.date, index)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            // 左对齐成一列：日期 → 图标 → 降水概率，温度靠右；中间留白用 weight 撑开
            val day = textView(label, 19f, bold = index == 0)
            row.addView(day, LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT))

            val icon = textView(weatherFetcher.codeToIcon(d.weatherCode), 24f, gravity = Gravity.CENTER)
            row.addView(icon, LinearLayout.LayoutParams(dp(46), LinearLayout.LayoutParams.WRAP_CONTENT))

            val prob = textView(if (d.precipProb >= 30) "${d.precipProb}%" else "", 15f, 0xFF9AD6FF.toInt())
            row.addView(prob, LinearLayout.LayoutParams(dp(56), LinearLayout.LayoutParams.WRAP_CONTENT))

            row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

            val temps = textView("${d.minTemp.toInt()}° / ${d.maxTemp.toInt()}°", 19f, bold = index == 0, gravity = Gravity.END)
            row.addView(temps, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            row.gravity = Gravity.CENTER_VERTICAL
            // 行高按权重均分剩余空间，5 行铺满面板，不会在底部堆一大片空白
            col.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun weekdayName(fmt: SimpleDateFormat, dateStr: String, index: Int): String {
        return runCatching {
            val d = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dateStr) ?: return "周${index + 1}"
            fmt.format(d)
        }.getOrDefault("周${index + 1}")
    }

    // ===================== 数据渲染 =====================

    private fun render(info: WeatherFetcher.WeatherInfo) {
        tvCity?.text = info.city
        tvTemp?.text = "${info.temperature.toInt()}°"
        tvDesc?.text = "${info.icon}  ${info.description}"
        val windDir = weatherFetcher.windDirectionText(info.windDirection)
        val pmText = if (info.pm25 >= 0) "   ·   PM2.5 ${info.pm25} ${info.pm25Level}" else ""
        tvMeta?.text = "体感 ${info.apparentTemperature.toInt()}°   ·   湿度 ${info.humidity}%   ·   ${windDir}风 ${windLevel(info.windSpeed)}级$pmText"
        tvStatus?.text = if (info.severe) "检测到 ${info.alerts.size} 项天气预警" else "天气正常 · 无预警"
        tvStatus?.setTextColor(if (info.severe) 0xFFFFD0B0.toInt() else 0x99FFFFFF.toInt())

        // 预警横幅
        val banner = alertBanner
        val atv = alertText
        if (info.severe) {
            banner?.visibility = View.VISIBLE
            atv?.text = info.alerts.joinToString("；") { "${it.title}：${it.message}" }
        } else {
            banner?.visibility = View.GONE
        }

        // 特效背景
        surface.effect = WeatherSurfaceView.effectFor(info.weatherCode)
        surface.isDay = info.isDay == 1

        renderHourly(info)
        renderDaily(info)
        updateClock()
    }

    private fun windLevel(speed: Float): Int {
        var level = 0
        val thresholds = floatArrayOf(0.3f, 1.6f, 3.4f, 5.5f, 8f, 10.8f, 13.9f, 17.2f, 20.8f, 24.5f, 28.5f, 32.7f)
        for (t in thresholds) if (speed >= t) level++ else break
        return level
    }

    private fun updateClock() {
        val c = Calendar.getInstance()
        val dateFmt = SimpleDateFormat("M月d日 EEEE HH:mm", Locale.CHINA)
        tvDate?.text = dateFmt.format(c.time)
    }

    // ===================== 语音播报（复用 WeatherVoice） =====================

    private fun replayVoice() {
        val info = lastInfo ?: run {
            NuiToast.show(this, "天气数据尚未获取")
            return
        }
        voice.speakSummary(info)
    }

    // ===================== 定位 / 生命周期 =====================

    private fun loadLocationAndFetch() {
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            applyLastLocation()
        } else {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), 1001)
        }
        // 无权限时也先按默认城市（珠海）拉一次
        weatherFetcher.fetch(force = true)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            applyLastLocation()
        }
    }

    private fun applyLastLocation() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        val location = runCatching {
            lm.getProviders(true).asSequence()
                .mapNotNull { lm.getLastKnownLocation(it) }
                .maxByOrNull { it.time }
        }.getOrNull()
        if (location != null) {
            val lat = location.latitude
            val lon = location.longitude
            val city = weatherFetcher.nearestCity(lat, lon)
            weatherFetcher.setLocation(lat, lon, city)
            weatherFetcher.fetch(force = true)
        }
    }

    override fun onResume() {
        super.onResume()
        weatherFetcher.start()
        handler.post(clockRunnable)
        if (::surface.isInitialized) surface.resumeAnimation()
    }

    override fun onPause() {
        super.onPause()
        weatherFetcher.stop()
        handler.removeCallbacks(clockRunnable)
        surface.pauseAnimation()
    }

    override fun onDestroy() {
        weatherFetcher.stop()
        handler.removeCallbacks(clockRunnable)
        if (::voice.isInitialized) voice.shutdown()
        super.onDestroy()
    }
}
