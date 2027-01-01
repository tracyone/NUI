package com.nui.launcher.nav

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import com.nui.launcher.voice.NuiTts

/**
 * 高德 → NUI 的“续航不足以到达目的地”提示通道。
 *
 * 高德 9.1 在每次开始导航时读车机 DTE（剩余续航 km），若 DTE*1000 < 路线总距离(m)，
 * 发定向广播给 NUI（高德导航界面盖在桌面之上，自己弹不出来），由 NUI 用
 * TYPE_APPLICATION_OVERLAY 悬浮卡片盖在高德导航界面上提示。
 *
 * 协议（高德侧 `com.carbridge.RouteReach.sendAlert`）：
 * ```
 * action = com.nui.amap.RANGE_ALERT
 * package = com.nui.launcher
 * extra dte_km   = 当前剩余续航（整数 km）
 * extra route_m  = 本次导航全程总距离（米）
 * extra route_km = 全程公里数（四舍五入）
 * extra text     = “当前油量可预计行驶X公里，无法到达目的地”
 * extra src      = "amap"
 * extra ts       = 发送时刻（毫秒）
 * ```
 */
object AmapRangeAlert {
    private const val TAG = "AmapRangeAlert"

    const val ACTION = "com.nui.amap.RANGE_ALERT"
    private const val DEDUPE_MS = 3000L
    private const val AUTO_DISMISS_MS = 20000L

    private var lastDte = -1
    private var lastRouteM = -1L
    private var lastAt = 0L

    private var overlayView: View? = null
    private var overlayHandler: Handler? = null
    private var dismissRunnable: Runnable? = null

    fun filter(): IntentFilter = IntentFilter(ACTION)

    fun onReceive(
        context: Context,
        intent: Intent?,
        onNavigateGasStation: (() -> Unit)? = null
    ): Boolean {
        if (intent == null || intent.action != ACTION) return false
        val dte = intent.getIntExtra("dte_km", -1)
        var routeM = intent.getLongExtra("route_m", 0L)
        if (routeM <= 0) {
            val routeKm = intent.getIntExtra("route_km", 0)
            if (routeKm > 0) routeM = routeKm * 1000L
        }
        if (dte < 0 || routeM <= 0) {
            Log.w(TAG, "ignore bad payload dte=$dte routeM=$routeM")
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (dte == lastDte && routeM == lastRouteM && now - lastAt < DEDUPE_MS) {
            Log.i(TAG, "dedupe dte=$dte routeM=$routeM")
            return false
        }
        lastDte = dte
        lastRouteM = routeM
        lastAt = now

        val app = context.applicationContext
        val title = "无法到达目的地"
        val text = intent.getStringExtra("text")?.takeIf { it.isNotBlank() }
            ?: "当前油量可预计行驶${dte}公里，无法到达目的地"
        val routeKm = if (routeM >= 1000L) (routeM + 500L) / 1000L else 1L
        val detail = "本次导航全程约 ${routeKm} 公里，请注意油量或沿途加油。"
        Log.i(TAG, "show alert: dte=${dte}km routeM=$routeM text=$text")
        runCatching { NuiTts(app).speak("当前油量不足，请加油。") }
            .onFailure { Log.w(TAG, "tts fail", it) }
        Handler(Looper.getMainLooper()).post {
            showOverlay(app, title, text, detail, onNavigateGasStation)
        }
        return true
    }

    /** 移除当前提示（重复收到新提示前会先移除旧提示） */
    fun dismiss() {
        Handler(Looper.getMainLooper()).post { removeOverlay() }
    }

    private fun showOverlay(
        context: Context,
        title: String,
        text: String,
        detail: String,
        onNavigateGasStation: (() -> Unit)?
    ) {
        if (com.nui.launcher.car.CarStateVoice.isReverseGear() ||
            com.nui.launcher.car.CarTurnCamera.currentSignal() != com.nui.launcher.car.CarTurnCamera.NONE
        ) {
            Log.i(TAG, "关键场景（R档/转向摄像头）期间跳过续航不足悬浮提示")
            return
        }
        removeOverlay()
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            Toast.makeText(context, "$text\n$detail", Toast.LENGTH_LONG).show()
            return
        }
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.argb(242, 28, 30, 36))
                setStroke(dp(1), Color.argb(90, 255, 255, 255))
            }
            elevation = dp(8).toFloat()
        }

        val titleView = TextView(context).apply {
            this.text = title
            textSize = 20f
            setTextColor(Color.rgb(255, 196, 0))
            paint.isFakeBoldText = true
        }
        root.addView(titleView)

        val textView = TextView(context).apply {
            this.text = text
            textSize = 17f
            setTextColor(Color.WHITE)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(textView)

        val detailView = TextView(context).apply {
            this.text = detail
            textSize = 14f
            setTextColor(Color.rgb(200, 204, 212))
            setPadding(0, dp(6), 0, 0)
        }
        root.addView(detailView)

        fun makeButton(label: String, primary: Boolean, onClick: () -> Unit): TextView {
            return TextView(context).apply {
                this.text = label
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(10), dp(18), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(if (primary) Color.rgb(255, 149, 0) else Color.rgb(80, 84, 94))
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        val knowButton = makeButton("知道了", false) { removeOverlay() }
        val navButton = makeButton("导航到加油站", true) {
            removeOverlay()
            onNavigateGasStation?.invoke()
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14), 0, 0)
            addView(knowButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) })
            addView(navButton)
        }
        root.addView(btnRow)

        val screenW = context.resources.displayMetrics.widthPixels
        val width = minOf(dp(440), (screenW - dp(48)).coerceAtLeast(dp(260)))
        val lp = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }

        val added = runCatching {
            wm.addView(root, lp)
        }.onFailure {
            Log.w(TAG, "addView fail（可能无 SYSTEM_ALERT_WINDOW 权限）", it)
        }.isSuccess
        if (!added) {
            Toast.makeText(context, "$text\n$detail", Toast.LENGTH_LONG).show()
            return
        }
        overlayView = root
        val handler = Handler(Looper.getMainLooper())
        val r = Runnable { removeOverlay() }
        overlayHandler = handler
        dismissRunnable = r
        handler.postDelayed(r, AUTO_DISMISS_MS)
    }

    private fun removeOverlay() {
        overlayHandler?.let { h -> dismissRunnable?.let { h.removeCallbacks(it) } }
        dismissRunnable = null
        overlayHandler = null
        val v = overlayView ?: return
        overlayView = null
        val wm = v.context.applicationContext
            .getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        runCatching { wm.removeViewImmediate(v) }
    }
}