package com.nui.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView

/**
 * 白底黑边文字：先按字形轮廓描一圈黑边，再原位填字色。
 * 负一屏底栏风速数字使用（贴在任意壁纸上都清晰，不依赖主题文字色）。
 */
class StrokeTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AppCompatTextView(context, attrs, defStyleAttr) {

    /** 描边宽度（px） */
    var strokeWidthPx: Float = 2f * resources.displayMetrics.density
        set(value) {
            field = value
            invalidate()
        }

    /** 描边颜色（默认黑） */
    var strokeColor: Int = 0xFF000000.toInt()

    override fun onDraw(canvas: Canvas) {
        val p = paint
        val oldStyle = p.style
        val oldColor = p.color
        val oldStrokeWidth = p.strokeWidth
        val oldJoin = p.strokeJoin
        // 第一遍：描黑边；第二遍：原位填字色（白）
        p.style = Paint.Style.STROKE
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = strokeWidthPx
        p.color = strokeColor
        super.onDraw(canvas)
        p.style = oldStyle
        p.color = oldColor
        p.strokeWidth = oldStrokeWidth
        p.strokeJoin = oldJoin
        super.onDraw(canvas)
    }
}