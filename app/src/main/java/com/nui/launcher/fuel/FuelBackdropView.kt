package com.nui.launcher.fuel

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View

/** 油耗分析页背景：深蓝绿渐变 + 右上暖光 + 左下青色柔光 + 细网格 */
class FuelBackdropView(context: Context, densityScale: Float = 1f) : View(context) {
    private val density = resources.displayMetrics.density * densityScale
    private val bgPaint = Paint()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x0DFFFFFF
        strokeWidth = density
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        bgPaint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(0xFF071421.toInt(), 0xFF0B1F2E.toInt(), 0xFF06181E.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // 右上暖橙色光晕（呼应油量/燃油主题）
        glowPaint.shader = RadialGradient(
            w * 0.88f, h * 0.04f, w * 0.48f,
            intArrayOf(0x38FF9F43, 0x14FF9F43, 0x00FF9F43),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        // 左下青色光晕
        glowPaint.shader = RadialGradient(
            w * 0.10f, h * 1.02f, w * 0.52f,
            intArrayOf(0x2A2AD4C8, 0x0F2AD4C8, 0x002AD4C8),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        // 极淡的横向速度线，增加仪表盘氛围
        val step = 46f * density
        var y = step
        while (y < h) {
            canvas.drawLine(0f, y, w, y, linePaint)
            y += step
        }
    }
}