package com.nui.launcher.fuel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** 当前油量环形仪表：270° 弧 + 刻度 + 中央百分比 */
class FuelGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    densityScale: Float = 1f,
) : View(context, attrs) {

    var levelPct: Float? = null
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density * densityScale
    private fun dp(v: Float) = v * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0x26FFFFFF
        strokeWidth = dp(12f)
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(12f)
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        strokeCap = Paint.Cap.ROUND
        color = 0x55FFFFFF
    }
    private val bigTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
        color = 0xFFFFFFFF.toInt()
    }
    private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = 0xB3FFFFFF.toInt()
    }
    private val arcRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f + dp(2f)
        val radius = min(w, h) * 0.36f
        val stroke = trackPaint.strokeWidth
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        // 外圈刻度：每 10° 一格，每 45° 加长
        for (i in 0..27) {
            val deg = 135f + i * 10f
            val rad = Math.toRadians(deg.toDouble())
            val major = i % 3 == 0
            val inner = radius + stroke * 0.5f + dp(if (major) 6f else 9f)
            val outer = radius + stroke * 0.5f + dp(if (major) 13f else 13f)
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            tickPaint.alpha = if (major) 0x99 else 0x4D
            canvas.drawLine(cx + c * inner, cy + s * inner, cx + c * outer, cy + s * outer, tickPaint)
        }

        // 底轨
        canvas.drawArc(arcRect, 135f, 270f, false, trackPaint)

        val pct = levelPct?.coerceIn(0f, 100f)
        if (pct != null) {
            val sweep = 270f * (pct / 100f)
            if (sweep > 0.05f) {
                if (pct <= 15f) {
                    progressPaint.shader = null
                    progressPaint.color = 0xFFFF6B6B.toInt()
                } else {
                    progressPaint.color = 0xFFFFC857.toInt()
                    progressPaint.shader = SweepGradient(
                        cx, cy,
                        intArrayOf(
                            0xFF4DD0E1.toInt(),
                            0xFF66E3A8.toInt(),
                            0xFFFFD166.toInt(),
                            0xFFFF9D4D.toInt(),
                            0xFFFF9D4D.toInt(),
                        ),
                        floatArrayOf(0f, 0.28f, 0.50f, 0.72f, 1f),
                    )
                }
                canvas.save()
                canvas.rotate(135f, cx, cy)
                canvas.drawArc(arcRect, 0f, sweep, false, progressPaint)
                canvas.restore()
            }
        }

        // 中央百分比
        bigTextPaint.textSize = min(w, h) * 0.24f
        smallTextPaint.textSize = min(w, h) * 0.078f
        val centerText = if (pct != null) String.format(Locale.US, "%.0f%%", pct) else "--"
        val fm = bigTextPaint.fontMetrics
        val bigBaseline = cy - (fm.ascent + fm.descent) / 2f - dp(2f)
        canvas.drawText(centerText, cx, bigBaseline, bigTextPaint)
        canvas.drawText("油箱余量", cx, cy + dp(28f), smallTextPaint)
    }
}