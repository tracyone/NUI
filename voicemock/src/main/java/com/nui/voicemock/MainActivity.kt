package com.nui.voicemock

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 模拟车机语音助手（百度 CoDriver）的界面：包名与真机一致（com.baidu.che.codriver）。
 *
 * 打开后把一句话逐字"说"出来（每个字刷新一次界面，产生 TYPE_WINDOW_CONTENT_CHANGED），
 * 用来验证 NUI 的无障碍识别：读到文字 → 解析成指令 → 执行导航 / 打开应用。
 *
 * 底部按钮可以切换不同的模拟语句，方便一条条测。
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var tvText: TextView
    private var typing: Runnable? = null

    private val scenarios = listOf(
        "导航到北京南站",
        "导航到附近加油站",
        "导航到附近停车场",
        "导航回家",
        "导航去公司",
        "打开酷我音乐",
        "打开设置",
        "我要听歌", // 不该触发任何动作（反例）
        "你好，今天天气怎么样", // 天气查询（NUI 侧待接入）
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101418"))
            setPadding(dp(40), dp(28), dp(40), dp(20))
        }

        // 顶部标题（模拟语音助手的标题栏文案）
        root.addView(TextView(this).apply {
            text = "语音助手（测试）"
            setTextColor(Color.parseColor("#7F8C99"))
            textSize = 16f
        })

        // 中间"识别结果"
        tvText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        root.addView(tvText)

        // 底部场景按钮
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        scenarios.forEach { s ->
            row.addView(Button(this).apply {
                text = s
                textSize = 13f
                isAllCaps = false
                setOnClickListener { play(s) }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(40),
                ).apply { marginEnd = dp(8) }
            })
        }
        row.addView(Button(this).apply {
            text = "关闭"
            textSize = 13f
            isAllCaps = false
            setOnClickListener { finish() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(40),
            )
        })
        scroll.addView(row)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        setContentView(root)

        // 打开后 800ms 自动"说"第一句，方便直接看效果；也可以通过 --es text "…" 指定要模拟的话
        val preset = intent?.getStringExtra("text")
        if (preset != null) {
            handler.postDelayed({ play(preset) }, 300L)
        } else {
            handler.postDelayed({ play(scenarios.first()) }, 800L)
        }
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        intent?.getStringExtra("text")?.let { play(it) }
    }

    /** 逐字显示一句话，模拟语音识别的吐字过程 */
    private fun play(text: String) {
        typing?.let { handler.removeCallbacks(it) }
        tvText.text = ""
        var i = 0
        val r = object : Runnable {
            override fun run() {
                i++
                tvText.text = text.substring(0, i)
                if (i < text.length) {
                    handler.postDelayed(this, 110L)
                }
            }
        }
        typing = r
        handler.post(r)
    }

    override fun onDestroy() {
        typing?.let { handler.removeCallbacks(it) }
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    @Suppress("unused")
    private fun hideSystemBars(v: View) {
        v.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }
}