package com.nui.launcher.fuel

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import androidx.appcompat.app.AppCompatActivity
import com.nui.launcher.R
import com.nui.launcher.UiTheme
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 油耗分析页：
 * - 与天气页一致的右侧面板（左侧让出桌面 Dock），悬浮形态跟随 Dock 圆角；
 * - 左侧：当前油量环形仪表 + 综合平均油耗统计 + 上次加油后累计；
 * - 右侧：每次加油区间油耗趋势图 + 自动识别出的加油记录时间线；
 * - 数据全部来自 FuelRepository（每次 NUI 启动/回桌面读取车辆油量、里程），无需用户手动输入。
 */
class FuelAnalysisActivity : AppCompatActivity() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(UiTheme.overrideFuelUiScale(base))
    }

    private lateinit var gauge: FuelGaugeView
    private lateinit var chart: FuelTrendChartView
    private lateinit var tvUpdated: TextView
    private lateinit var tvCapacity: TextView
    private lateinit var tvLiters: TextView
    private lateinit var tvRange: TextView
    private lateinit var tvAvg: TextView
    private lateinit var tvAvgUnit: TextView
    private lateinit var tvLatest: TextView
    private lateinit var tvSegments: TextView
    private lateinit var tvTotalDistance: TextView
    private lateinit var tvTotalConsumed: TextView
    private lateinit var tvSinceTitle: TextView
    private lateinit var tvSinceTime: TextView
    private lateinit var tvSinceKm: TextView
    private lateinit var tvSinceLiters: TextView
    private lateinit var tvSinceAvg: TextView
    private lateinit var historyColumn: LinearLayout
    private lateinit var tvHistoryCount: TextView

    // 右侧分段页：油耗趋势 / 月度统计 / 加油记录
    private lateinit var trendPage: View
    private lateinit var monthlyPage: View
    private lateinit var historyPage: View
    private lateinit var advancedPage: View
    private lateinit var tabButtons: List<TextView>
    private lateinit var tvAdvancedRaw: TextView
    private lateinit var tvAdvancedScale: TextView
    private var selectedRightTab = 0
    /** 油耗页放大到较高比例时窗口宽度不足，自动切为上下单列布局 */
    private var narrowLayout = false
    private lateinit var mainScroll: NestedScrollView
    private var pendingScrollY = 0

    private lateinit var tvTrendBest: TextView
    private lateinit var tvTrendWorst: TextView
    private lateinit var tvTrendSpread: TextView

    private lateinit var monthlyChart: FuelMonthlyChartView
    private lateinit var tvMonthCount: TextView
    private lateinit var tvMonthLiters: TextView
    private lateinit var tvMonthAvgEach: TextView
    private lateinit var tvMonthAvgMonth: TextView
    private lateinit var tvMonthRange: TextView
    private lateinit var monthRangeChips: List<TextView>
    private var monthlyRange = 0
    private var recordsSnapshot: List<RefuelRecord> = emptyList()

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dpf(v: Float): Float = v * density

    private val accentAmber = 0xFFFFC857.toInt()
    private val accentTeal = 0xFF4DD0E1.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedRightTab = savedInstanceState?.getInt(STATE_RIGHT_TAB, 0) ?: 0
        pendingScrollY = savedInstanceState?.getInt(STATE_SCROLL_Y, 0) ?: 0
        // 窗口形态与天气页一致：右侧面板，左侧让出 Dock；背景透明，Dock 始终可见
        // 窗口留白按全局界面 DPI 计算，避免油耗页独立缩放时覆盖 Dock
        val baseDm = UiTheme.overrideUiDpi(applicationContext).resources.displayMetrics
        val edge = UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE
        val dockRightDp = if (edge) 96f + 12 else 8f + 96f + 12
        window.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setGravity(Gravity.END or Gravity.BOTTOM)
            setLayout(
                baseDm.widthPixels - (dockRightDp * baseDm.density).toInt(),
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        setContentView(buildUi())
        if (pendingScrollY > 0) {
            mainScroll.post { mainScroll.scrollTo(0, pendingScrollY) }
        }
        FuelTracker.maybeRequestCarEnergyPermission(this)
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_RIGHT_TAB, selectedRightTab)
        if (::mainScroll.isInitialized) outState.putInt(STATE_SCROLL_Y, mainScroll.scrollY)
    }

    override fun onResume() {
        super.onResume()
        reload()
        FuelTracker.sampleAsync(this) {
            if (isFinishing || isDestroyed) return@sampleAsync
            reload()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == FuelTracker.REQ_CAR_ENERGY) {
            FuelTracker.sampleAsync(this) {
                if (isFinishing || isDestroyed) return@sampleAsync
                reload()
            }
        }
    }

    // ===================== UI 构建 =====================

    private fun buildUi(): View {
        val edge = UiTheme.dockStyle(this) == UiTheme.DockStyle.EDGE
        val inset = if (edge) 0 else dp(8)
        val radius = if (edge) 0f else dpf(24f)
        val dockRightDp = if (edge) 96f + 12 else 8f + 96f + 12
        val baseDm = UiTheme.overrideUiDpi(applicationContext).resources.displayMetrics
        val windowWidthDp = (baseDm.widthPixels - (dockRightDp * baseDm.density).toInt()) / density
        narrowLayout = windowWidthDp < 620f

        val outer = FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        val root = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(0xFF071421.toInt())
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

        root.addView(FuelBackdropView(this), FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(14))
        }
        root.addView(column, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        column.addView(buildTopBar())

        // 主内容区在高 DPI 下会超过可用高度，放进可滚动容器；DPI 正常时仍铺满剩余空间
        mainScroll = NestedScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        column.addView(mainScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })

        val main = LinearLayout(this).apply {
            orientation = if (narrowLayout) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        mainScroll.addView(main, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            if (narrowLayout) FrameLayout.LayoutParams.WRAP_CONTENT else dp(590)))

        // 左列：油量 + 综合统计 + 上次加油后
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (narrowLayout) {
            main.addView(left, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        } else {
            main.addView(left, LinearLayout.LayoutParams(dp(300), LinearLayout.LayoutParams.MATCH_PARENT))
        }
        left.addView(buildGaugeCard(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(248)))
        left.addView(buildSummaryCard(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(164)).apply { topMargin = dp(10) })
        left.addView(buildSinceLastCard(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(158)).apply { topMargin = dp(10) })

        // 右列：分段切换（油耗趋势 / 月度统计 / 加油记录 / 高级）
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (narrowLayout) {
            main.addView(right, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(590)).apply { topMargin = dp(12) })
        } else {
            main.addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(14)
            })
        }
        right.addView(buildRightTabs(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(40)))
        val rightContent = FrameLayout(this)
        right.addView(rightContent, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })

        trendPage = buildTrendCard()
        monthlyPage = buildMonthlyCard()
        historyPage = buildHistoryCard()
        advancedPage = buildAdvancedCard()
        val pages = listOf(trendPage, monthlyPage, historyPage, advancedPage)
        for ((i, page) in pages.withIndex()) {
            rightContent.addView(page, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            page.visibility = if (i == selectedRightTab) View.VISIBLE else View.GONE
        }
        selectRightTab(selectedRightTab)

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

    private fun roundedBg(color: Int, radius: Int, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
            if (strokeColor != 0) setStroke(dp(1).coerceAtLeast(1), strokeColor)
        }

    private fun glassCard(radiusDp: Int = 22): GradientDrawable =
        roundedBg(0x14FFFFFF, dp(radiusDp), 0x24FFFFFF)

    private fun buildTopBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54))
        }
        val back = ImageButton(this).apply {
            setImageResource(R.drawable.ic_back)
            contentDescription = "返回"
            background = roundedBg(0x22FFFFFF, dp(15), 0x20FFFFFF)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            setOnClickListener { finish() }
        }
        bar.addView(back, LinearLayout.LayoutParams(dp(44), dp(44)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        titleCol.addView(textView(getString(R.string.fuel_analysis_title), 21.5f, Color.WHITE, bold = true))
        if (!narrowLayout) {
            titleCol.addView(textView("自动识别加油 · 根据油量变化估算", 11f, 0xA6FFFFFF.toInt()),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                })
        }
        bar.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        tvUpdated = textView("等待首次油量读数", 11.5f, 0xB3FFFFFF.toInt(), gravity = Gravity.END)
        if (!narrowLayout) {
            bar.addView(tvUpdated, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            })
        }

        val refresh = TextView(this).apply {
            text = "↻ 刷新"
            textSize = 12.5f
            setTextColor(0xFFEAF8FF.toInt())
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = roundedBg(0x22FFFFFF, dp(17), 0x2AFFFFFF)
            setOnClickListener { refreshNow() }
        }
        bar.addView(refresh, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return bar
    }

    private fun buildGaugeCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = glassCard()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("当前油量", 14f, 0xD9FFFFFF.toInt(), bold = true))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        tvCapacity = textView("油箱 47.0 L", 11.5f, 0x8CFFFFFF.toInt(), gravity = Gravity.END)
        header.addView(tvCapacity)
        card.addView(header)

        gauge = FuelGaugeView(this)
        card.addView(gauge, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(2) })

        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val leftInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        leftInfo.addView(textView("估算余油", 10.5f, 0x8CFFFFFF.toInt()))
        tvLiters = textView("-- L", 17f, Color.WHITE, bold = true)
        leftInfo.addView(tvLiters, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        infoRow.addView(leftInfo, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        infoRow.addView(View(this).apply { setBackgroundColor(0x24FFFFFF) },
            LinearLayout.LayoutParams(dp(1), dp(28)).apply {
                marginStart = dp(8)
                marginEnd = dp(12)
            })

        val rightInfo = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        rightInfo.addView(textView("续航里程", 10.5f, 0x8CFFFFFF.toInt(), gravity = Gravity.END))
        tvRange = textView("-- km", 17f, Color.WHITE, bold = true, gravity = Gravity.END)
        rightInfo.addView(tvRange, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        infoRow.addView(rightInfo, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(infoRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        return card
    }

    private fun buildSummaryCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            background = glassCard()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("综合平均油耗", 13f, 0xCCFFFFFF.toInt(), bold = true))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        tvSegments = textView("0 次加油", 11f, 0x8CFFFFFF.toInt(), gravity = Gravity.END)
        header.addView(tvSegments)
        card.addView(header)

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, dp(4), 0, 0)
        }
        tvAvg = textView("--", 40f, accentAmber, bold = true)
        hero.addView(tvAvg, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        tvAvgUnit = textView("L/100km", 13.5f, 0xCCFFFFFF.toInt())
        hero.addView(tvAvgUnit, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
            bottomMargin = dp(6)
        })
        card.addView(hero)

        card.addView(View(this).apply { setBackgroundColor(0x1FFFFFFF) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            })

        val miniRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val col1 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col1.addView(textView("累计行驶", 10.5f, 0x8CFFFFFF.toInt()))
        tvTotalDistance = textView("-- km", 13.5f, Color.WHITE, bold = true)
        col1.addView(tvTotalDistance, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        miniRow.addView(col1, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f))

        val col2 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col2.addView(textView("累计耗油", 10.5f, 0x8CFFFFFF.toInt()))
        tvTotalConsumed = textView("-- L", 13.5f, Color.WHITE, bold = true)
        col2.addView(tvTotalConsumed, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        miniRow.addView(col2, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val col3 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        col3.addView(textView("最近区间", 10.5f, 0x8CFFFFFF.toInt(), gravity = Gravity.END))
        tvLatest = textView("--", 13.5f, accentTeal, bold = true, gravity = Gravity.END)
        col3.addView(tvLatest, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        miniRow.addView(col3, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f))
        card.addView(miniRow)
        return card
    }

    private fun buildSinceLastCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = glassCard()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvSinceTitle = textView("上次加油后", 13f, 0xCCFFFFFF.toInt(), bold = true)
        header.addView(tvSinceTitle)
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        tvSinceTime = textView("", 11f, 0x8CFFFFFF.toInt(), gravity = Gravity.END)
        header.addView(tvSinceTime)
        card.addView(header)

        val metrics = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val m1 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        m1.addView(textView("已行驶", 10.5f, 0x8CFFFFFF.toInt()))
        tvSinceKm = textView("--", 25f, Color.WHITE, bold = true)
        m1.addView(tvSinceKm, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        metrics.addView(m1, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val m2 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        m2.addView(textView("估算耗油", 10.5f, 0x8CFFFFFF.toInt()))
        tvSinceLiters = textView("--", 25f, Color.WHITE, bold = true)
        m2.addView(tvSinceLiters, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        metrics.addView(m2, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(metrics)

        tvSinceAvg = textView("完成首次加油后开始统计", 11.5f, accentTeal)
        card.addView(tvSinceAvg, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        return card
    }

    private fun buildRightTabs(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(0x12FFFFFF, dp(20), 0x22FFFFFF)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val titles = listOf("油耗趋势", "月度统计", "加油记录", "高级")
        tabButtons = titles.mapIndexed { index, title ->
            AppCompatTextView(this).apply {
                text = title
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                setOnClickListener { selectRightTab(index) }
            }.also { tv ->
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    tv, 8, 12, 1, TypedValue.COMPLEX_UNIT_SP)
                bar.addView(tv, LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            }
        }
        titles.indices.forEach { styleTabButton(it) }
        return bar
    }

    private fun styleTabButton(index: Int) {
        val tv = tabButtons.getOrNull(index) ?: return
        val selected = index == selectedRightTab
        tv.setTextColor(if (selected) Color.WHITE else 0x8CFFFFFF.toInt())
        tv.typeface = android.graphics.Typeface.create(
            "sans-serif", if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        tv.background = if (selected) roundedBg(0x334DD0E1, dp(16), 0x994DD0E1.toInt()) else null
    }

    private fun selectRightTab(index: Int) {
        if (!::trendPage.isInitialized) return
        selectedRightTab = index.coerceIn(0, 3)
        trendPage.visibility = if (selectedRightTab == 0) View.VISIBLE else View.GONE
        monthlyPage.visibility = if (selectedRightTab == 1) View.VISIBLE else View.GONE
        historyPage.visibility = if (selectedRightTab == 2) View.VISIBLE else View.GONE
        advancedPage.visibility = if (selectedRightTab == 3) View.VISIBLE else View.GONE
        tabButtons.indices.forEach { styleTabButton(it) }
        if (selectedRightTab == 1) renderMonthly()
        if (selectedRightTab == 3) renderAdvanced()
    }

    private fun buildAdvancedCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = glassCard()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("高级 · 原始数据", 14f, 0xD9FFFFFF.toInt(), bold = true))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        tvAdvancedScale = textView("", 11.5f, accentTeal, bold = true, gravity = Gravity.END)
        header.addView(tvAdvancedScale)
        card.addView(header)

        fun scaleButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 11.5f
            setTextColor(0xFFEAF8FF.toInt())
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(0x22FFFFFF, dp(14), 0x2AFFFFFF)
            setOnClickListener { onClick() }
        }

        val scaleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scaleRow.addView(scaleButton("缩小") { changeFuelScale(-0.05f) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        scaleRow.addView(scaleButton("放大") { changeFuelScale(0.05f) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            })
        scaleRow.addView(scaleButton("重置") { resetFuelScale() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            })
        card.addView(scaleRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        card.addView(textView("仅调整油耗页大小，不影响桌面和其他应用", 10.5f, 0x80FFFFFF.toInt()),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })

        val scroll = NestedScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        tvAdvancedRaw = textView("", 11.5f, 0xCCFFFFFF.toInt()).apply {
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.NORMAL)
            setLineSpacing(dp(2).toFloat(), 1f)
            // 让原始数据区域优先消费纵向滑动，避免被外层页面滚动抢走
            setOnTouchListener { v, _ ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
        }
        val rawBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedBg(0x10FFFFFF, dp(12), 0x16FFFFFF)
        }
        rawBox.addView(tvAdvancedRaw, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        scroll.addView(rawBox, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        card.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
        return card
    }

    private fun changeFuelScale(delta: Float) {
        val current = UiTheme.fuelUiScale(this)
        val next = ((current + delta) * 20f).roundToInt() / 20f
        applyFuelScale(next)
    }

    private fun resetFuelScale() {
        applyFuelScale(1f)
    }

    private fun applyFuelScale(scale: Float) {
        val target = scale.coerceIn(0.40f, 2.00f)
        if (kotlin.math.abs(target - UiTheme.fuelUiScale(this)) < 0.001f) return
        UiTheme.setFuelUiScale(this, target)
        recreate()
    }

    private fun buildMonthlyCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(8))
            background = glassCard()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("月度加油统计", 14f, 0xD9FFFFFF.toInt(), bold = true))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        val chipWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(0x10FFFFFF, dp(15), 0x20FFFFFF)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val names = listOf("6个月", "今年", "全部")
        monthRangeChips = names.mapIndexed { idx, name ->
            TextView(this).apply {
                text = name
                textSize = 11f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener { setMonthlyRange(idx) }
            }.also { tv ->
                chipWrap.addView(tv, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
        }
        header.addView(chipWrap)
        card.addView(header)
        monthRangeChips.indices.forEach { styleRangeChip(it) }

        val kpiRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fun kpi(label: String): Pair<LinearLayout, TextView> {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = roundedBg(0x10FFFFFF, dp(12))
            }
            col.addView(textView(label, 10.5f, 0x8CFFFFFF.toInt()))
            val value = textView("--", 17f, Color.WHITE, bold = true)
            col.addView(value, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
            return col to value
        }
        val k1 = kpi("加油次数")
        tvMonthCount = k1.second
        kpiRow.addView(k1.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val k2 = kpi("合计加油")
        tvMonthLiters = k2.second
        kpiRow.addView(k2.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        val k3 = kpi("平均每次")
        tvMonthAvgEach = k3.second
        kpiRow.addView(k3.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        val k4 = kpi("月均加油")
        tvMonthAvgMonth = k4.second
        kpiRow.addView(k4.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        card.addView(kpiRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        val captionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvMonthRange = textView("", 11f, 0x99FFFFFF.toInt())
        captionRow.addView(tvMonthRange)
        captionRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        captionRow.addView(textView("柱高：加油量(L) · 柱顶：次数", 10.5f, 0x75FFFFFF.toInt(), gravity = Gravity.END))
        card.addView(captionRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(9)
        })

        monthlyChart = FuelMonthlyChartView(this)
        card.addView(monthlyChart, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(2) })
        return card
    }

    private fun styleRangeChip(index: Int) {
        val tv = monthRangeChips.getOrNull(index) ?: return
        val selected = index == monthlyRange
        tv.setTextColor(if (selected) Color.WHITE else 0x99FFFFFF.toInt())
        tv.typeface = android.graphics.Typeface.create(
            "sans-serif", if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        tv.background = if (selected) roundedBg(0x334DD0E1, dp(12), 0x804DD0E1.toInt()) else null
    }

    private fun setMonthlyRange(index: Int) {
        monthlyRange = index.coerceIn(0, 2)
        monthRangeChips.indices.forEach { styleRangeChip(it) }
        renderMonthly()
    }

    private fun renderMonthly() {
        if (!::monthlyChart.isInitialized) return
        val now = Calendar.getInstance()
        val nowYm = now.get(Calendar.YEAR) * 12 + now.get(Calendar.MONTH)
        val recs = recordsSnapshot
        val earliestYm = recs.minOfOrNull { ymOf(it.timeMs) }
        val startYm: Int
        val endYm: Int
        val rangeName: String
        when (monthlyRange) {
            0 -> {
                startYm = nowYm - 5
                endYm = nowYm
                rangeName = "近6个月"
            }
            1 -> {
                startYm = now.get(Calendar.YEAR) * 12
                endYm = nowYm
                rangeName = "${now.get(Calendar.YEAR)}年"
            }
            else -> {
                var st = earliestYm ?: nowYm
                var en = nowYm
                if (en < st) en = st
                if (en - st + 1 > 24) st = en - 23
                startYm = st
                endYm = en
                rangeName = "全部"
            }
        }
        val months = endYm - startYm + 1
        val sums = FloatArray(months)
        val counts = IntArray(months)
        for (r in recs) {
            val ym = ymOf(r.timeMs)
            if (ym in startYm..endYm) {
                val idx = ym - startYm
                sums[idx] += r.addedLiters
                counts[idx]++
            }
        }
        val bars = (0 until months).map { idx ->
            val ym = startYm + idx
            FuelMonthlyChartView.MonthBar(
                label = "${ym % 12 + 1}月",
                liters = sums[idx],
                count = counts[idx],
                isCurrentMonth = ym == nowYm,
            )
        }
        monthlyChart.setBars(bars)
        val totalCount = counts.sum()
        val totalL = sums.sum()
        tvMonthCount.text = "$totalCount 次"
        tvMonthLiters.text = if (totalCount > 0) "${fmt1(totalL)} L" else "--"
        tvMonthAvgEach.text = if (totalCount > 0) "${fmt1(totalL / totalCount)} L" else "--"
        tvMonthAvgMonth.text = if (totalCount > 0) "${fmt1(totalL / months)} L/月" else "--"
        tvMonthRange.text = "$rangeName · ${formatYmRange(startYm, endYm)}"
    }

    private fun ymOf(ms: Long): Int {
        val c = Calendar.getInstance().apply { timeInMillis = ms }
        return c.get(Calendar.YEAR) * 12 + c.get(Calendar.MONTH)
    }

    private fun formatYmRange(start: Int, end: Int): String {
        val sy = start / 12
        val sm = start % 12 + 1
        val ey = end / 12
        val em = end % 12 + 1
        return if (sy == ey) "${sy}年${sm}月 - ${em}月" else "${sy}年${sm}月 - ${ey}年${em}月"
    }

    private fun buildTrendCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(8))
            background = glassCard()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("区间油耗趋势", 14f, 0xD9FFFFFF.toInt(), bold = true))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(textView("L/100km · 每次加油区间", 10.5f, 0x80FFFFFF.toInt(), gravity = Gravity.END))
        card.addView(header)

        chart = FuelTrendChartView(this)
        card.addView(chart, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(2) })

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fun metricBox(title: String, color: Int): Pair<LinearLayout, TextView> {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = roundedBg(0x10FFFFFF, dp(12))
            }
            box.addView(textView(title, 10.5f, 0x8CFFFFFF.toInt()))
            val value = textView("--", 14.5f, color, bold = true)
            box.addView(value, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            })
            return box to value
        }
        val b1 = metricBox("最佳区间油耗", accentTeal)
        tvTrendBest = b1.second
        footer.addView(b1.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val b2 = metricBox("最高区间油耗", accentAmber)
        tvTrendWorst = b2.second
        footer.addView(b2.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        val b3 = metricBox("区间波动", Color.WHITE)
        tvTrendSpread = b3.second
        footer.addView(b3.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        card.addView(footer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        return card
    }

    private fun buildHistoryCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(8))
            background = glassCard()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("加油记录", 14f, 0xD9FFFFFF.toInt(), bold = true))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        tvHistoryCount = textView("共 0 次", 10.5f, 0x80FFFFFF.toInt(), gravity = Gravity.END)
        header.addView(tvHistoryCount)
        card.addView(header)

        val scroll = NestedScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        historyColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        scroll.addView(historyColumn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        card.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(2) })
        return card
    }

    // ===================== 数据渲染 =====================

    private fun reload() {
        if (!::gauge.isInitialized) return
        render(FuelRepository.load(this))
    }

    private fun render(snapshot: FuelSnapshot) {
        val cap = snapshot.capacityL
        val level = snapshot.currentLevelPct
        gauge.levelPct = level
        tvCapacity.text = "油箱 ${fmt1(cap)} L"
        tvLiters.text = level?.let { "约 ${fmt1(it / 100f * cap)} L" } ?: "-- L"
        tvRange.text = snapshot.rangeKm?.takeIf { it > 0 }?.let { "$it km" } ?: "-- km"

        val stats = snapshot.stats
        tvAvg.text = stats.avgLPer100?.let { fmt1(it) } ?: "--"
        tvLatest.text = stats.latestLPer100?.let { fmt1(it) } ?: "--"
        val intervalCount = snapshot.records.count { it.intervalLPer100 != null }
        tvSegments.text = if (stats.refuelCount > 0) "${stats.refuelCount} 次加油 · $intervalCount 个区间" else "0 次加油"
        tvTotalDistance.text = if (stats.totalDistanceKm > 0f) "${fmtKm(stats.totalDistanceKm)} km" else "-- km"
        tvTotalConsumed.text = if (stats.totalConsumedLiters > 0f) "${fmt1(stats.totalConsumedLiters)} L" else "-- L"

        val last = snapshot.records.lastOrNull()
        if (last == null) {
            tvSinceTime.text = ""
            tvSinceKm.text = "--"
            tvSinceLiters.text = "--"
            tvSinceAvg.text = "完成首次加油后开始统计"
        } else {
            tvSinceTime.text = "${fmtMonthDay(last.timeMs)} 加油"
            tvSinceKm.text = stats.sinceLastKm?.let { "${fmtKm(it)} km" } ?: "--"
            tvSinceLiters.text = stats.sinceLastLiters?.let { "${fmt1(it)} L" } ?: "--"
            val avg = stats.sinceLastLPer100
            tvSinceAvg.text = when {
                avg != null -> "本箱油估算油耗 ${fmt1(avg)} L/100km"
                stats.sinceLastKm != null && stats.sinceLastKm < 5f -> "刚加完油，开始累计本箱里程"
                else -> "里程不足，暂不计算本箱油耗"
            }
        }

        val points = snapshot.records.mapNotNull { rec ->
            rec.intervalLPer100?.let { FuelTrendChartView.Point(fmtShortDate(rec.timeMs), it) }
        }
        chart.setPoints(points)
        val vals = points.map { it.value }
        if (vals.isNotEmpty()) {
            val best = vals.min()
            val worst = vals.max()
            tvTrendBest.text = "${fmt1(best)} L/100km"
            tvTrendWorst.text = "${fmt1(worst)} L/100km"
            tvTrendSpread.text = "${fmt1(worst - best)} L/100km"
        } else {
            tvTrendBest.text = "--"
            tvTrendWorst.text = "--"
            tvTrendSpread.text = "--"
        }

        recordsSnapshot = snapshot.records
        renderMonthly()

        tvUpdated.text = if (snapshot.sampledAt > 0L) {
            "最近更新 ${fmtFullDate(snapshot.sampledAt)}"
        } else {
            "等待首次油量读数"
        }

        renderHistory(snapshot.records)
        renderAdvanced()
    }

    private fun renderAdvanced() {
        if (!::tvAdvancedRaw.isInitialized) return
        val pct = (UiTheme.fuelUiScale(this) * 100f).roundToInt()
        tvAdvancedScale.text = "界面大小 $pct%"
        val sections = ArrayList<String>(3)
        FuelTracker.lastError?.takeIf { it.isNotBlank() }?.let { sections.add("【错误】\n$it") }
        FuelTracker.lastDebugNotice?.takeIf { it.isNotBlank() }?.let { sections.add("【调试提示】\n$it") }
        FuelTracker.lastInfo?.takeIf { it.isNotBlank() }?.let { sections.add("【读取结果】\n$it") }
        if (sections.isEmpty()) sections.add("暂无原始数据，可点右上角“刷新”重新读取车辆数据。")
        tvAdvancedRaw.text = sections.joinToString("\n\n")
    }

    private fun renderHistory(records: List<RefuelRecord>) {
        historyColumn.removeAllViews()
        tvHistoryCount.text = "共 ${records.size} 次"
        if (records.isEmpty()) {
            historyColumn.addView(buildHistoryEmpty())
            return
        }
        val newestFirst = records.asReversed()
        for ((pos, rec) in newestFirst.withIndex()) {
            val index = records.size - pos
            val isOldest = pos == newestFirst.lastIndex
            historyColumn.addView(buildHistoryRow(rec, index, isOldest, pos == 0))
        }
    }

    private fun buildHistoryEmpty(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(26), dp(20), dp(26))
        }
        box.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_fuel_analysis)
            alpha = 0.85f
        }, LinearLayout.LayoutParams(dp(46), dp(46)))
        box.addView(textView("还没有加油记录", 15f, Color.WHITE, bold = true, gravity = Gravity.CENTER),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            })
        box.addView(textView(
            "NUI 每次启动会自动读取油量，发现油量明显上升时记一笔加油，无需手动记账。\n首次加油作为统计起点，第二次起显示耗油量、行驶里程与区间油耗。",
            12f, 0x99FFFFFF.toInt(), gravity = Gravity.CENTER).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        return box
    }

    private fun buildHistoryRow(rec: RefuelRecord, index: Int, isOldest: Boolean, isNewest: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(84))
        }
        // 左侧时间线
        val timeline = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isNewest) accentAmber else accentTeal)
            }
        }
        timeline.addView(dot, LinearLayout.LayoutParams(dp(9), dp(9)).apply { topMargin = dp(13) })
        if (!isOldest) {
            val line = View(this).apply {
                background = GradientDrawable().apply {
                    setColor(0x33FFFFFF)
                    cornerRadius = dpf(1f)
                }
            }
            timeline.addView(line, LinearLayout.LayoutParams(dp(2), 0, 1f).apply { topMargin = dp(4) })
        }
        row.addView(timeline, LinearLayout.LayoutParams(dp(18), LinearLayout.LayoutParams.MATCH_PARENT))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(6))
            background = roundedBg(0x12FFFFFF, dp(14), 0x16FFFFFF)
        }
        row.addView(card, LinearLayout.LayoutParams(0, dp(76), 1f).apply {
            marginStart = dp(2)
            bottomMargin = dp(8)
        })

        val line1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line1.addView(textView(fmtRecordDate(rec.timeMs), 13.5f, Color.WHITE, bold = true))
        val badge = TextView(this).apply {
            text = "第 $index 次"
            textSize = 10.5f
            setTextColor(0xFFFFE2A8.toInt())
            includeFontPadding = false
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = roundedBg(0x24FFC857, dp(8))
        }
        line1.addView(badge, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
        line1.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        line1.addView(textView("约 +${fmt1(rec.addedLiters)} L", 15f, accentAmber, bold = true))
        card.addView(line1)

        val line2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line2.addView(textView("里程 ${fmtKm(rec.odometerKm)} km", 11.5f, 0x99FFFFFF.toInt()))
        line2.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        line2.addView(textView("加油后 ${fmt0(rec.levelAfterPct)}%", 11.5f, 0x99FFFFFF.toInt()))
        card.addView(line2, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(3)
        })

        val intervalText = when {
            rec.intervalKm != null && rec.intervalLiters != null && rec.intervalLPer100 != null ->
                "较上次 ${fmtKm(rec.intervalKm)} km · 耗油 ${fmt1(rec.intervalLiters)} L · ${fmt1(rec.intervalLPer100)} L/100km"
            rec.intervalKm != null && rec.intervalLiters != null ->
                "较上次 ${fmtKm(rec.intervalKm)} km · 耗油 ${fmt1(rec.intervalLiters)} L"
            rec.intervalKm == null && rec.intervalLiters == null ->
                "首次记录 · 作为后续区间统计起点"
            else -> "距上次里程较短，未计算区间油耗"
        }
        val intervalColor = if (rec.intervalLPer100 != null) 0xFF8BE9E0.toInt() else 0x80FFFFFF.toInt()
        card.addView(textView(intervalText, 11.5f, intervalColor, bold = rec.intervalLPer100 != null).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(3)
        })
        return row
    }

    private fun refreshNow() {
        tvUpdated.text = "正在读取车辆油量…"
        FuelTracker.sampleAsync(this) {
            if (isFinishing || isDestroyed) return@sampleAsync
            reload()
        }
    }

    // ===================== 格式化 =====================

    private fun fmt1(v: Float): String = String.format(Locale.US, "%.1f", v)
    private fun fmt0(v: Float): String = String.format(Locale.US, "%.0f", v)
    private fun fmtKm(v: Float): String = String.format(Locale.US, "%,.0f", v)

    private fun fmtMonthDay(ms: Long): String =
        SimpleDateFormat("M月d日", Locale.CHINA).format(java.util.Date(ms))

    private fun fmtRecordDate(ms: Long): String {
        val d = java.util.Date(ms)
        val year = Calendar.getInstance().apply { time = d }.get(Calendar.YEAR)
        val nowYear = Calendar.getInstance().get(Calendar.YEAR)
        val pattern = if (year == nowYear) "M月d日 HH:mm" else "yyyy年M月d日 HH:mm"
        return SimpleDateFormat(pattern, Locale.CHINA).format(d)
    }

    private fun fmtFullDate(ms: Long): String =
        SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(java.util.Date(ms))

    private fun fmtShortDate(ms: Long): String =
        SimpleDateFormat("M/d", Locale.CHINA).format(java.util.Date(ms))

    companion object {
        private const val STATE_RIGHT_TAB = "fuel_right_tab"
        private const val STATE_SCROLL_Y = "fuel_scroll_y"
    }
}
