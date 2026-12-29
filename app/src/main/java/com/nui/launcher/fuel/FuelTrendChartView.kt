package com.nui.launcher.fuel

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** 区间油耗趋势图：平滑折线 + 渐变面积 + 平均虚线 + 数值标签 */
class FuelTrendChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    densityScale: Float = 1f,
) : View(context, attrs) {

    data class Point(val label: String, val value: Float)

    private var points: List<Point> = emptyList()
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
    private val valueTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x80FFFFFF.toInt()
        textSize = dp(13f)
        textAlign = Paint.Align.CENTER
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.6f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFFFFC857.toInt()
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x40FFC857
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
    }
    private val avgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = 0xAA4DD0E1.toInt()
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }

    fun setPoints(data: List<Point>) {
        points = data
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (points.isEmpty()) {
            canvas.drawText("完成两次加油后开始生成趋势", w / 2f, h / 2f + dp(4f), emptyPaint)
            return
        }

        val left = dp(38f)
        val right = w - dp(14f)
        val top = dp(20f)
        val bottom = h - dp(22f)
        val plotW = max(1f, right - left)
        val plotH = max(1f, bottom - top)

        val minValue = points.minOf { it.value }
        val maxValue = points.maxOf { it.value }
        var yMin = floor((minValue - 1.6f) * 2f) / 2f
        if (yMin < 0f) yMin = 0f
        var yMax = ceil((maxValue + 1.2f) * 2f) / 2f
        if (yMax - yMin < 3f) yMax = yMin + 3f
        val avgValue = points.map { it.value }.average().toFloat()

        // 横向网格 + Y 轴刻度
        val rows = 3
        for (i in 0..rows) {
            val v = yMin + (yMax - yMin) * i / rows
            val y = bottom - (v - yMin) / (yMax - yMin) * plotH
            canvas.drawLine(left, y, right, y, gridPaint)
            val label = if (i == rows) String.format(Locale.US, "%.1f", v) else String.format(Locale.US, "%.0f", v)
            canvas.drawText(label, left - dp(7f), y + dp(3.5f), axisTextPaint.apply { textAlign = Paint.Align.RIGHT })
        }
        axisTextPaint.textAlign = Paint.Align.CENTER

        // 平均值虚线
        val avgY = bottom - (avgValue - yMin) / (yMax - yMin) * plotH
        canvas.drawLine(left, avgY, right, avgY, avgPaint)
        axisTextPaint.color = 0xCC4DD0E1.toInt()
        // 平均线标签放在绘图区左上角空白处，避免压住最右侧数据点的数值/圆点
        canvas.drawText(String.format(Locale.US, "平均 %.1f", avgValue), left + dp(4f), top + dp(10f), axisTextPaint.apply { textAlign = Paint.Align.LEFT })
        axisTextPaint.textAlign = Paint.Align.CENTER
        axisTextPaint.color = 0x99FFFFFF.toInt()

        // 数据点坐标
        val pts = ArrayList<Pair<Float, Float>>(points.size)
        for (i in points.indices) {
            val x = if (points.size == 1) left + plotW / 2f
            else left + dp(10f) + (plotW - dp(20f)) * i / (points.size - 1)
            val y = bottom - (points[i].value - yMin) / (yMax - yMin) * plotH
            pts.add(x to y)
        }

        // 面积 + 平滑折线
        if (pts.size >= 2) {
            val line = Path()
            line.moveTo(pts[0].first, pts[0].second)
            for (i in 0 until pts.size - 1) {
                val p0 = pts[max(0, i - 1)]
                val p1 = pts[i]
                val p2 = pts[i + 1]
                val p3 = pts[min(pts.size - 1, i + 2)]
                val c1x = p1.first + (p2.first - p0.first) / 6f
                val c1y = (p1.second + (p2.second - p0.second) / 6f).coerceIn(top, bottom)
                val c2x = p2.first - (p3.first - p1.first) / 6f
                val c2y = (p2.second - (p3.second - p1.second) / 6f).coerceIn(top, bottom)
                line.cubicTo(c1x, c1y, c2x, c2y, p2.first, p2.second)
            }
            val fill = Path(line)
            fill.lineTo(pts.last().first, bottom)
            fill.lineTo(pts.first().first, bottom)
            fill.close()
            fillPaint.shader = LinearGradient(
                0f, top, 0f, bottom,
                intArrayOf(0x66FFC857, 0x22FF9D4D, 0x00FF9D4D),
                floatArrayOf(0f, 0.6f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawPath(fill, fillPaint)
            canvas.drawPath(line, linePaint)
        }

        // 数据点 + 顶部数值 + X 轴标签
        val labelStep = max(1, ceil(points.size / 6f).toInt())
        for (i in pts.indices) {
            val (x, y) = pts[i]
            canvas.drawCircle(x, y, dp(7f), dotGlowPaint)
            canvas.drawCircle(x, y, dp(4f), dotPaint)
            canvas.drawCircle(x, y, dp(4f), linePaint)
            val valueY = if (y - dp(11f) < top) y + dp(16f) else y - dp(10f)
            canvas.drawText(String.format(Locale.US, "%.1f", points[i].value), x, valueY, valueTextPaint)
            if (i % labelStep == 0 || i == pts.size - 1) {
                canvas.drawText(points[i].label, x, h - dp(6f), axisTextPaint)
            }
        }
    }
}