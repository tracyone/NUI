package com.nui.launcher.climate

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 左右边缘上下滑调空调时显示的半透明浮层。
 *
 * 左侧 = 风速，右侧 = 温度。浮层只做展示（触摸由 MainActivity.dispatchTouchEvent 接管）：
 *  - 全屏轻微压暗；
 *  - 贴边扇形表盘，外弧带刻度、数值标签和蓝色进度弧；
 *  - 大号当前值显示在扇形内部，手指在贴边区域滑动不会被遮挡。
 */
class ClimateSwipeOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val d = resources.displayMetrics.density
    private val sd = resources.displayMetrics.scaledDensity

    private var leftSide = true
    private var title = ""
    private var value = ""
    private var minValue = 0f
    private var maxValue = 1f
    private var suffix = ""
    private var majorTicks = 7
    private var minorPerMajor = 2
    private var progress = 0f

    private val scrimPaint = Paint().apply { color = 0x26000000 }
    private val wedgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wedgeEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
        color = 0x40FFFFFF
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }
    private val arcGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0x440A84FF
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 4.5f * d
        color = 0xFF0A84FF.toInt()
    }
    private val dotGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x660A84FF }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * d
        color = 0xFF0A84FF.toInt()
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val rangePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3FFFFFF.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(8f * d, 0f, 3f * d, 0x99000000.toInt())
    }
    private val wedgePath = Path()
    private val progressPath = Path()

    fun show(
        left: Boolean,
        title: String,
        minValue: Float,
        maxValue: Float,
        suffix: String,
        majorTicks: Int,
        minorPerMajor: Int,
        value: String,
        progress: Float,
    ) {
        this.leftSide = left
        this.title = title
        this.minValue = minValue
        this.maxValue = maxValue
        this.suffix = suffix
        this.majorTicks = majorTicks.coerceAtLeast(1)
        this.minorPerMajor = minorPerMajor.coerceAtLeast(1)
        this.value = value
        this.progress = progress.coerceIn(0f, 1f)
        visibility = VISIBLE
        invalidate()
    }

    fun update(value: String, progress: Float) {
        this.value = value
        this.progress = progress.coerceIn(0f, 1f)
        if (visibility == VISIBLE) invalidate()
    }

    fun hide() {
        visibility = GONE
    }

    private fun point(px: Float, py: Float, angleDeg: Float, radius: Float): Pair<Float, Float> {
        val a = Math.toRadians(angleDeg.toDouble())
        val dx = (cos(a) * radius).toFloat()
        val dy = (sin(a) * radius).toFloat()
        return (if (leftSide) px + dx else px - dx) to (py + dy)
    }

    private fun drawCenteredText(canvas: Canvas, text: String, cx: Float, cy: Float, paint: Paint) {
        val fm = paint.fontMetrics
        canvas.drawText(text, cx, cy - (fm.ascent + fm.descent) / 2f, paint)
    }

    private fun formatTick(v: Float): String {
        val s = if (abs(v - v.toInt()) < 0.01f) v.toInt().toString()
        else String.format(Locale.US, "%.1f", v)
        return s + suffix
    }

    override fun onDraw(canvas: Canvas) {
        if (visibility != VISIBLE) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, scrimPaint)

        // 扇形表盘：以屏幕侧边中点为圆心，向屏幕内展开 140°
        val radius = min(h * 0.40f, 300f * d)
        if (radius <= 0f) return
        val u = radius / (300f * d)          // 不同分辨率下统一缩放
        val px = if (leftSide) 0f else w
        val py = h * 0.5f
        val startAngle = 70f                  // 最小值在下方
        val sweep = 140f                      // 最大值在上方

        val segs = 48
        wedgePath.reset()
        wedgePath.moveTo(px, py)
        for (i in 0..segs) {
            val angle = startAngle - sweep * i / segs
            val (x, y) = point(px, py, angle, radius)
            wedgePath.lineTo(x, y)
        }
        wedgePath.close()
        wedgePaint.shader = RadialGradient(
            px, py, radius,
            intArrayOf(0xE60B1628.toInt(), 0xCC0B1628.toInt(), 0x9908111D.toInt()),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawPath(wedgePath, wedgePaint)
        canvas.drawPath(wedgePath, wedgeEdgePaint)

        // 刻度线和刻度数字
        val totalTicks = majorTicks * minorPerMajor
        val majorLen = 15f * u
        val minorLen = 8f * u
        val arcRadius = radius - 2f * d
        tickPaint.strokeWidth = 2.2f * d
        for (i in 0..totalTicks) {
            val frac = i.toFloat() / totalTicks
            val angle = startAngle - sweep * frac
            val major = i % minorPerMajor == 0
            val len = if (major) majorLen else minorLen
            val (ox, oy) = point(px, py, angle, arcRadius)
            val (ix, iy) = point(px, py, angle, arcRadius - len)
            tickPaint.color = if (frac <= progress + 0.001f) 0xFF0A84FF.toInt() else 0x66FFFFFF
            tickPaint.strokeWidth = (if (major) 2.2f else 1.2f) * d
            canvas.drawLine(ix, iy, ox, oy, tickPaint)
        }

        val rangeTextSize = 13f * sd * u
        rangePaint.textSize = rangeTextSize
        val labelRadius = radius - 36f * u
        for (j in 0..majorTicks) {
            val frac = j.toFloat() / majorTicks
            val angle = startAngle - sweep * frac
            val v = minValue + (maxValue - minValue) * frac
            val (tx, ty) = point(px, py, angle, labelRadius)
            drawCenteredText(canvas, formatTick(v), tx, ty, rangePaint)
        }

        // 蓝色进度弧 + 当前值指示点
        if (progress > 0.001f) {
            progressPath.reset()
            val steps = (segs * progress).toInt().coerceAtLeast(2)
            for (i in 0..steps) {
                val frac = progress * i / steps
                val angle = startAngle - sweep * frac
                val (x, y) = point(px, py, angle, arcRadius)
                if (i == 0) progressPath.moveTo(x, y) else progressPath.lineTo(x, y)
            }
            arcGlowPaint.strokeWidth = 12f * d
            canvas.drawPath(progressPath, arcGlowPaint)
            arcPaint.strokeWidth = 4.5f * d
            canvas.drawPath(progressPath, arcPaint)
        }
        val curAngle = startAngle - sweep * progress
        val (cxDot, cyDot) = point(px, py, curAngle, arcRadius)
        canvas.drawCircle(cxDot, cyDot, 16f * d, dotGlowPaint)
        canvas.drawCircle(cxDot, cyDot, 8f * d, dotPaint)
        canvas.drawCircle(cxDot, cyDot, 8f * d, dotRingPaint)

        // 标题和大号当前值（位于扇形内部，靠近屏幕内侧，避让贴边手指）
        val textCx = px + (if (leftSide) 1f else -1f) * radius * 0.44f
        titlePaint.textSize = 22f * sd * u
        drawCenteredText(canvas, title, textCx, py - 72f * u, titlePaint)
        valuePaint.textSize = 54f * sd * u
        drawCenteredText(canvas, value, textCx, py + 12f * u, valuePaint)
    }
}
