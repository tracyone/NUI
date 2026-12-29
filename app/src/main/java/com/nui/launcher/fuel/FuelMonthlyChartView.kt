package com.nui.launcher.fuel

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** 月度加油柱状图：柱高 = 月加油量（L），柱顶标注当月加油次数 */
class FuelMonthlyChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    densityScale: Float = 1f,
) : View(context, attrs) {

    data class MonthBar(
        val label: String,
        val liters: Float,
        val count: Int,
        val isCurrentMonth: Boolean = false,
    )

    private var bars: List<MonthBar> = emptyList()
    private val density = resources.displayMetrics.density * densityScale
    private fun dp(v: Float) = v * density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x14FFFFFF
        strokeWidth = dp(1f)
    }
    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        textSize = dp(10.5f)
    }
    private val countTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x80FFFFFF.toInt()
        textSize = dp(13f)
        textAlign = Paint.Align.CENTER
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun setBars(data: List<MonthBar>) {
        bars = data
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val totalCount = bars.sumOf { it.count }
        if (bars.isEmpty() || totalCount == 0) {
            canvas.drawText("完成首次加油后开始统计月度加油量", w / 2f, h / 2f + dp(4f), emptyPaint)
            return
        }

        val left = dp(40f)
        val right = w - dp(10f)
        val top = dp(24f)
        val bottom = h - dp(24f)
        val plotW = max(1f, right - left)
        val plotH = max(1f, bottom - top)

        val maxValue = bars.maxOf { it.liters }.coerceAtLeast(1f)
        val step = niceStep(maxValue / 3f)
        val yMax = step * 3f

        // 横向网格 + 左侧升数刻度
        for (i in 0..3) {
            val v = step * i
            val y = bottom - v / yMax * plotH
            canvas.drawLine(left, y, right, y, gridPaint)
            val label = if (step >= 1f) String.format(Locale.US, "%.0f", v)
            else String.format(Locale.US, "%.1f", v)
            axisTextPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(label, left - dp(6f), y + dp(3.5f), axisTextPaint)
        }
        axisTextPaint.textAlign = Paint.Align.CENTER

        val n = bars.size
        val slot = plotW / n
        val barW = min(dp(30f), slot * 0.56f)
        val labelStep = when {
            n <= 12 -> 1
            else -> ceil(n / 10f).toInt()
        }

        for (i in bars.indices) {
            val bar = bars[i]
            val centerX = left + slot * (i + 0.5f)
            val x0 = centerX - barW / 2f
            val x1 = centerX + barW / 2f
            if (bar.liters > 0f) {
                val barH = max(dp(4f), bar.liters / yMax * plotH)
                val barTop = bottom - barH
                val path = Path()
                val r = min(dp(7f), barW / 2f)
                path.addRoundRect(
                    RectF(x0, barTop, x1, bottom),
                    floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f),
                    Path.Direction.CW,
                )
                val topColor = if (bar.isCurrentMonth) 0xFFFFE08A.toInt() else 0xFFFFC857.toInt()
                val bottomColor = if (bar.isCurrentMonth) 0xFFF0A83E.toInt() else 0xFFE0943E.toInt()
                barPaint.shader = LinearGradient(
                    0f, barTop, 0f, bottom,
                    intArrayOf(topColor, bottomColor),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawPath(path, barPaint)
                barPaint.shader = null

                // 柱顶次数：空间足够放柱顶，否则放到柱内顶部
                val label = "${bar.count}次"
                val labelY = if (barTop - dp(7f) >= top) barTop - dp(7f)
                else (barTop + dp(15f)).coerceAtMost(bottom - dp(6f))
                canvas.drawText(label, centerX, labelY, countTextPaint)
            }
            if (i % labelStep == 0 || i == n - 1) {
                axisTextPaint.color = if (bar.isCurrentMonth) 0xE6FFFFFF.toInt() else 0x99FFFFFF.toInt()
                axisTextPaint.typeface = Typeface.create(
                    "sans-serif",
                    if (bar.isCurrentMonth) Typeface.BOLD else Typeface.NORMAL,
                )
                canvas.drawText(bar.label, centerX, h - dp(6f), axisTextPaint)
                axisTextPaint.typeface = Typeface.DEFAULT
                axisTextPaint.color = 0x99FFFFFF.toInt()
            }
        }
    }

    private fun niceStep(raw: Float): Float {
        if (raw <= 0f || !raw.isFinite()) return 10f
        val exp = floor(kotlin.math.log10(raw.toDouble())).toInt()
        val base = 10.0.pow(exp).toFloat()
        val f = raw / base
        val nf = when {
            f <= 1f -> 1f
            f <= 1.5f -> 1.5f
            f <= 2f -> 2f
            f <= 2.5f -> 2.5f
            f <= 3f -> 3f
            f <= 4f -> 4f
            f <= 5f -> 5f
            f <= 6f -> 6f
            f <= 8f -> 8f
            else -> 10f
        }
        return nf * base
    }
}