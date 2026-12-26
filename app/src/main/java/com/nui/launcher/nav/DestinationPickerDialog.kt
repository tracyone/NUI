package com.nui.launcher.nav

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.nui.launcher.R
import com.nui.launcher.UiTheme

/**
 * 语音导航候选地点选择界面：
 * - 收藏夹匹配结果在前，全局搜索结果在后；
 * - 默认选中第一项；
 * - 方向盘 274/275（上一首/下一首按键）上下选择；
 * - 可滑动、点击；当前选中项 5 秒未变化则自动发起导航。
 */
class DestinationPickerDialog(
    context: Context,
    private val keyword: String,
    private val onPick: (NavPoi) -> Unit,
    private val onCancel: () -> Unit,
) : Dialog(context, android.R.style.Theme_Material_Dialog_NoActionBar) {

    companion object {
        private const val KEY_PREV = 274
        private const val KEY_NEXT = 275
        private const val AUTO_NAV_MS = 5000L
        private const val TICK_MS = 200L
        private const val NO_RESULT_DISMISS_MS = 1800L
        private val FAVORITE_YELLOW = 0xFFFFC107.toInt()
    }

    private sealed class Row {
        data class Header(val title: String) : Row()
        data class Poi(val poi: NavPoi) : Row()
    }

    private val dark = UiTheme.isDark(context)
    private val palette = UiTheme.palette(dark)
    private val density = context.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())

    private val textPrimary = if (dark) 0xFFECEFF1.toInt() else 0xFF1C1C1E.toInt()
    private val textSecondary = if (dark) 0xFF9AA0A6.toInt() else 0xFF6E6E73.toInt()
    private val accent = if (dark) 0xFF00C5D3.toInt() else 0xFF007AFF.toInt()
    private val divider = if (dark) 0x33FFFFFF.toInt() else 0x1F000000.toInt()
    private val panelBg = if (dark) 0xFF1A1F26.toInt() else 0xFFF2F2F7.toInt()
    private val itemBg = if (dark) 0x14FFFFFF else 0xFFFFFFFF.toInt()
    private val selectedBg = if (dark) 0x3300C5D3 else 0x1A007AFF

    private val rows = ArrayList<Row>()
    private var favorites: List<NavPoi> = emptyList()
    private var global: List<NavPoi> = emptyList()
    private var selectedPoi: NavPoi? = null
    private var searchFinished = false
    private var chosen = false
    private var deadlineMs = 0L
    private var lastShownSeconds = -1

    private lateinit var titleView: TextView
    private lateinit var keywordView: TextView
    private lateinit var countdownView: TextView
    private lateinit var statusView: TextView
    private lateinit var listView: RecyclerView
    private val adapter = PickerAdapter()
    private val layoutManager = LinearLayoutManager(context)

    init {
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(false)
        setContentView(buildRoot())
        setOnCancelListener {
            if (!chosen) {
                cleanup()
                onCancel()
            }
        }
        listView.layoutManager = layoutManager
        listView.adapter = adapter
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (chosen) return
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> pauseCountdownForTouch()
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        val centered = findCenteredPoi()
                        if (centered != null) {
                            selectPoi(centered, userAction = true, scrollTo = false)
                        }
                    }
                }
            }
        })
        refreshUi()
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    private fun buildRoot(): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(panelBg)
                setStroke(dp(1), divider)
            }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleView = TextView(context).apply {
            text = "选择目的地"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
        }
        keywordView = TextView(context).apply {
            text = "“$keyword”"
            textSize = 14f
            setTextColor(textSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(titleView)
        titleCol.addView(keywordView)
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        countdownView = TextView(context).apply {
            textSize = 15f
            setTextColor(accent)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.END
            setPadding(dp(12), 0, 0, 0)
        }
        header.addView(countdownView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(header)

        val content = FrameLayout(context)
        listView = RecyclerView(context).apply {
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        content.addView(listView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        statusView = TextView(context).apply {
            text = "正在搜索收藏夹和全局地点…"
            textSize = 16f
            setTextColor(textSecondary)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(40), dp(16), dp(40))
        }
        content.addView(statusView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
        root.addView(content, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val footer = TextView(context).apply {
            text = "方向盘 274 / 275 选择 · 返回键确认导航 · 滑动/点击直达"
            textSize = 13f
            setTextColor(textSecondary)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        root.addView(footer)
        return root
    }

    override fun show() {
        val dm = context.resources.displayMetrics
        val width = (dm.widthPixels * 0.82f).toInt().coerceIn(dp(520), dp(980))
        val height = (dm.heightPixels * 0.78f).toInt().coerceAtLeast(dp(360))
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.55f)
            setGravity(Gravity.CENTER)
            setLayout(width, height)
        }
        super.show()
    }

    // ---------------- 搜索结果更新 ----------------

    fun updateFavorites(items: List<NavPoi>) {
        if (chosen) return
        favorites = items
        rebuildRows()
    }

    fun updateGlobal(items: List<NavPoi>) {
        if (chosen) return
        global = items
        rebuildRows()
    }

    /** 搜索结束：有候选则启动 5 秒自动导航倒计时；没有则短暂提示后自动返回。 */
    fun finishSearch(hasAny: Boolean) {
        if (chosen) return
        searchFinished = true
        if (rows.any { it is Row.Poi }) {
            if (selectedPoi == null) {
                val first = rows.firstOrNull { it is Row.Poi } as? Row.Poi
                selectedPoi = first?.poi
                adapter.notifyDataSetChanged()
                scrollToPoi(selectedPoi, force = true)
            }
            startCountdown()
        } else {
            listView.visibility = View.GONE
            statusView.visibility = View.VISIBLE
            statusView.text = "未找到相关地点"
            countdownView.text = "即将返回"
            handler.removeCallbacks(tickRunnable)
            handler.postDelayed({
                if (!chosen) cancel()
            }, NO_RESULT_DISMISS_MS)
        }
        refreshUi()
    }

    private fun rebuildRows() {
        if (chosen) return
        val oldKey = selectedPoi?.stableKey
        rows.clear()
        if (favorites.isNotEmpty()) {
            rows.add(Row.Header("收藏夹"))
            favorites.forEach { rows.add(Row.Poi(it)) }
        }
        val uniqueGlobal = global.filter { g ->
            favorites.none { f ->
                f.name == g.name && (
                    f.address == g.address ||
                        (Math.abs(f.latitude - g.latitude) < 0.0006 &&
                            Math.abs(f.longitude - g.longitude) < 0.0006)
                    )
            }
        }
        if (uniqueGlobal.isNotEmpty()) {
            rows.add(Row.Header(if (favorites.isNotEmpty()) "全局搜索结果" else "搜索结果"))
            uniqueGlobal.forEach { rows.add(Row.Poi(it)) }
        }

        val keep = oldKey?.let { key ->
            rows.filterIsInstance<Row.Poi>().firstOrNull { it.poi.stableKey == key }?.poi
        }
        selectedPoi = keep ?: rows.firstOrNull { it is Row.Poi }?.let { (it as Row.Poi).poi }
        adapter.notifyDataSetChanged()
        if (selectedPoi != null) {
            scrollToPoi(selectedPoi, force = oldKey == null)
        }
        refreshUi()
    }

    private fun refreshUi() {
        val hasRows = rows.any { it is Row.Poi }
        listView.visibility = if (hasRows) View.VISIBLE else View.GONE
        statusView.visibility = if (hasRows) View.GONE else View.VISIBLE
        if (!hasRows) {
            statusView.text = if (searchFinished) "未找到相关地点" else "正在搜索收藏夹和全局地点…"
        }
        if (!searchFinished) {
            countdownView.text = "正在搜索…"
        } else if (countdownView.text.isNullOrEmpty() && selectedPoi != null) {
            countdownView.text = "5 秒后自动导航"
        }
    }

    // ---------------- 选择与倒计时 ----------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Android 返回键是 KEYCODE_BACK=4（82 是 KEYCODE_MENU）；仅在本候选界面生效：
        // 按返回键立刻确认当前选中地点并发起导航，不等 5 秒倒计时。
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !chosen) {
                chooseSelected()
            }
            return true
        }
        if (event.keyCode == KEY_PREV || event.keyCode == KEY_NEXT) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !chosen) {
                moveSelection(if (event.keyCode == KEY_NEXT) 1 else -1)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun moveSelection(delta: Int) {
        val poiPositions = rows.indices.filter { rows[it] is Row.Poi }
        if (poiPositions.isEmpty()) return
        val curPos = rows.indexOfFirst { it is Row.Poi && it.poi.stableKey == selectedPoi?.stableKey }
        val curIndex = poiPositions.indexOf(curPos)
        val nextIndex = if (curIndex < 0) {
            if (delta >= 0) 0 else poiPositions.size - 1
        } else {
            (curIndex + delta).coerceIn(0, poiPositions.size - 1)
        }
        val nextPoi = (rows[poiPositions[nextIndex]] as Row.Poi).poi
        selectPoi(nextPoi, userAction = true, scrollTo = true)
    }

    private fun selectPoi(poi: NavPoi, userAction: Boolean, scrollTo: Boolean) {
        if (chosen) return
        val old = selectedPoi
        selectedPoi = poi
        adapter.notifyDataSetChanged()
        if (scrollTo) scrollToPoi(poi, force = false)
        if (userAction && searchFinished) {
            startCountdown()
        }
    }

    private fun scrollToPoi(poi: NavPoi?, force: Boolean) {
        if (poi == null) return
        val pos = rows.indexOfFirst { it is Row.Poi && it.poi.stableKey == poi.stableKey }
        if (pos < 0) return
        listView.post {
            if (chosen || listView.visibility != View.VISIBLE) return@post
            val view = layoutManager.findViewByPosition(pos)
            val needsScroll = force || view == null || view.top < 0 || view.bottom > listView.height
            if (needsScroll) {
                layoutManager.scrollToPositionWithOffset(pos, (listView.height * 0.24f).toInt())
            }
        }
    }

    private fun findCenteredPoi(): NavPoi? {
        if (rows.isEmpty()) return null
        val centerY = listView.height / 2
        var bestPoi: NavPoi? = null
        var bestDist = Int.MAX_VALUE
        for (i in 0 until layoutManager.childCount) {
            val child = layoutManager.getChildAt(i) ?: continue
            val pos = layoutManager.getPosition(child)
            val row = rows.getOrNull(pos) as? Row.Poi ?: continue
            val cy = (child.top + child.bottom) / 2
            val d = Math.abs(cy - centerY)
            if (d < bestDist) {
                bestDist = d
                bestPoi = row.poi
            }
        }
        return bestPoi
    }

    private fun startCountdown() {
        if (chosen || !searchFinished || selectedPoi == null) return
        handler.removeCallbacks(tickRunnable)
        deadlineMs = SystemClock.uptimeMillis() + AUTO_NAV_MS
        lastShownSeconds = -1
        updateCountdown()
        handler.postDelayed(tickRunnable, TICK_MS)
    }

    private fun pauseCountdownForTouch() {
        handler.removeCallbacks(tickRunnable)
        if (searchFinished && selectedPoi != null && !chosen) {
            countdownView.text = "滑动选择中…"
        }
    }

    private fun updateCountdown() {
        if (chosen) return
        val remain = deadlineMs - SystemClock.uptimeMillis()
        if (remain <= 0L) {
            chooseSelected()
            return
        }
        val secs = ((remain + 999L) / 1000L).toInt().coerceAtLeast(1)
        if (secs != lastShownSeconds) {
            lastShownSeconds = secs
            countdownView.text = "${secs} 秒后自动导航"
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (chosen) return
            updateCountdown()
            if (!chosen) handler.postDelayed(this, TICK_MS)
        }
    }

    private fun chooseSelected() {
        if (chosen) return
        val poi = selectedPoi ?: return
        chosen = true
        cleanup()
        dismiss()
        onPick(poi)
    }

    override fun onBackPressed() {
        // 系统手势/其它返回路径同样立即确认当前选中项，不再取消界面
        if (chosen) return
        chooseSelected()
    }

    override fun dismiss() {
        cleanup()
        super.dismiss()
    }

    private fun cleanup() {
        handler.removeCallbacksAndMessages(null)
    }

    private inner class PickerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Header -> 0
            is Row.Poi -> 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                val tv = TextView(parent.context).apply {
                    setPadding(dp(4), dp(10), dp(4), dp(6))
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(textSecondary)
                }
                object : RecyclerView.ViewHolder(tv) {}
            } else {
                val wrap = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    isClickable = true
                }
                val top = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val favIcon = ImageView(parent.context).apply {
                    id = android.R.id.icon
                    setImageResource(R.drawable.ic_nav_favorite)
                    imageTintList = ColorStateList.valueOf(FAVORITE_YELLOW)
                    contentDescription = "收藏夹"
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                        marginEnd = dp(6)
                    }
                }
                top.addView(favIcon)
                val name = TextView(parent.context).apply {
                    textSize = 19f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(textPrimary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    id = android.R.id.text1
                }
                val dist = TextView(parent.context).apply {
                    textSize = 15f
                    setTextColor(accent)
                    setPadding(dp(12), 0, 0, 0)
                    id = android.R.id.text2
                }
                top.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                top.addView(dist, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                val addr = TextView(parent.context).apply {
                    textSize = 14f
                    setTextColor(textSecondary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                    id = android.R.id.summary
                }
                wrap.addView(top)
                wrap.addView(addr)
                val lp = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                wrap.layoutParams = lp
                object : RecyclerView.ViewHolder(wrap) {}
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            if (row is Row.Header) {
                (holder.itemView as TextView).text = row.title
                return
            }
            val poiRow = row as Row.Poi
            val poi = poiRow.poi
            val wrap = holder.itemView as LinearLayout
            val top = wrap.getChildAt(0) as LinearLayout
            val favIcon = top.findViewById<ImageView>(android.R.id.icon)
            val name = top.findViewById<TextView>(android.R.id.text1)
            val dist = top.findViewById<TextView>(android.R.id.text2)
            val addr = wrap.findViewById<TextView>(android.R.id.summary)
            favIcon.visibility = if (poi.source == PoiSource.FAVORITE) View.VISIBLE else View.GONE
            name.text = poi.name
            dist.text = poi.distanceText()
            addr.text = poi.addressText()

            val isSelected = selectedPoi?.stableKey == poi.stableKey
            wrap.background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (isSelected) selectedBg else itemBg)
                setStroke(dp(if (isSelected) 2 else 1), if (isSelected) accent else divider)
            }
            wrap.setOnClickListener {
                if (chosen) return@setOnClickListener
                selectedPoi = poi
                adapter.notifyDataSetChanged()
                chooseSelected()
            }
        }
    }
}