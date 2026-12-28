package com.nui.launcher.nav

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import com.nui.launcher.voice.VoiceAssistBus
import org.json.JSONArray

/**
 * 语音「导航到XX」的高德广播链路。
 *
 * 流程：
 * 1. 同时发 `KEY_TYPE=11002` 查收藏夹、`KEY_TYPE=10023` 全局关键字搜索；
 *    - 收藏夹回 `11002`，`EXTRA_FAVORITE_DATA` 是 JSON 数组（最多 20 条，不含家/公司）；
 *    - 全局回 `10042`，`EXTRA_RESULT` 是 POI 数组 JSON。
 * 2. 搜索结果交给上层弹出候选列表（收藏夹优先、全局在后），由用户选择或 5 秒无操作自动选择。
 * 3. 选定后 `navigateTo(poi)`：把高德带到前台 → 预热 3s → 发 `KEY_TYPE=10007`
 *    进入路线规划（倒计时结束自动导航）→ 等 `10019 STATE=8` 或兜底超时后回调回桌面。
 *
 * 冷启动：高德没在跑时第一条广播只把进程唤起来，接收器还没注册，重发会被丢弃。
 * 超时后用 `12404` 探活，等高德回任意 `10019`（接收器就绪）再等一拍补发，仍不启动高德界面。
 */
class AmapKeywordNav(
    private val context: Context,
    private val handler: android.os.Handler,
    /** 导航真的起来了（收到 STATE=8 或倒计时兜底结束）：回调播报 + 回桌面 page0 */
    private val onNavigating: (name: String) -> Unit,
    /** 搜索/直达导航失败（搜不到 / 迟迟进不了导航态） */
    private val onFailed: (keyword: String) -> Unit,
    /** 把高德界面带到前台（10007 需要高德在前台才会进路线规划页） */
    private val launchMapUi: () -> Unit,
) {
    interface SearchListener {
        fun onFavorites(items: List<NavPoi>)
        fun onGlobal(items: List<NavPoi>)
        /** 本次搜索结束（两边都返回或超时）；hasAny 表示至少有一个候选地点。 */
        fun onComplete(hasAny: Boolean)
    }

    companion object {
        private const val TAG = "NuiAmapKeyword"
        private const val ACTION_RECV = "AUTONAVI_STANDARD_BROADCAST_RECV"
        private const val ACTION_SEND = "AUTONAVI_STANDARD_BROADCAST_SEND"
        private const val AMAP_AUTO_RECEIVER =
            "com.autonavi.amapauto.adapter.internal.AmapAutoBroadcastReceiver"
        const val APP_AMAP = "com.autonavi.amapauto"

        private const val KEY_TYPE_SEARCH = 10023
        private const val KEY_TYPE_SEARCH_RESULT = 10042
        private const val KEY_TYPE_FAVORITE = 11002
        private const val KEY_TYPE_NAVI_PLAN = 10007
        private const val KEY_TYPE_STATE = 10019
        private const val KEY_TYPE_QUERY_STATE = 12404
        private const val STATE_NAVIGATING = 8

        /** 进程级唯一 receiver 与处理回调 */
        private var globalReceiver: BroadcastReceiver? = null
        private var activeHandler: ((Intent) -> Unit)? = null

        private const val SEARCH_TIMEOUT_MS = 2500L
        private const val SEARCH_MAX_ATTEMPTS = 5
        private const val PROBE_INTERVAL_MS = 1500L
        private const val PROBE_MAX_ATTEMPTS = 6
        private const val READY_SETTLE_MS = 2500L
        private const val NAVI_DELAY_MS = 300L
        private const val NAVI_PREPARE_MS = 3000L
        private const val NAVI_FALLBACK_MS = 12000L
        /** 全局结果已到但收藏夹还没回：再等这么久，仍没有就按无收藏匹配处理 */
        private const val FAVORITE_GRACE_MS = 1000L
    }

    private var registeredHandler: ((Intent) -> Unit)? = null

    // 搜索会话
    private var searchId = 0
    private var searchKeyword: String? = null
    private var searchListener: SearchListener? = null
    private var searchAttempt = 0
    private var attemptToken = 0
    private var probedOnce = false
    private var awaitReady = false
    private var favoritesResult: List<NavPoi>? = null
    private var globalResult: List<NavPoi>? = null
    private var searchCompleted = false

    // 导航
    private var naviToken = 0
    private var pendingTarget: NavPoi? = null
    private var naviConfirmed = false

    fun start() {
        val h: (Intent) -> Unit = { i -> handleIntent(i) }
        registeredHandler = h
        activeHandler = h
        if (globalReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val i = intent ?: return
                activeHandler?.invoke(i)
            }
        }
        globalReceiver = r
        runCatching {
            context.applicationContext.registerReceiver(
                r, IntentFilter(ACTION_SEND), Context.RECEIVER_EXPORTED
            )
        }.onFailure { Log.w(TAG, "注册高德广播失败: ${it.message}") }
    }

    fun stop() {
        if (activeHandler != null && activeHandler === registeredHandler) activeHandler = null
        registeredHandler = null
        cancelSearch()
        cancelPendingNavigation()
    }

    // ---------------- 搜索会话 ----------------

    /** 语音关键词搜索入口：收藏夹 + 全局并行查询，回调给上层弹候选列表。 */
    fun search(keyword: String, listener: SearchListener) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        start()
        cancelSearchInternal()
        val id = ++searchId
        searchKeyword = kw
        searchListener = listener
        searchAttempt = 0
        attemptToken = 0
        probedOnce = false
        awaitReady = false
        favoritesResult = null
        globalResult = null
        searchCompleted = false
        sendSearchOnce(id, kw)
    }

    fun cancelSearch() {
        cancelSearchInternal()
    }

    private fun cancelSearchInternal() {
        searchId++
        searchKeyword = null
        searchListener = null
        searchAttempt = 0
        attemptToken++
        probedOnce = false
        awaitReady = false
        favoritesResult = null
        globalResult = null
        searchCompleted = false
    }

    private fun sendSearchOnce(id: Int, kw: String) {
        if (id != searchId || searchCompleted || searchKeyword != kw) return
        searchAttempt++
        val token = ++attemptToken
        Log.i(TAG, "关键字搜索(10023) 第${searchAttempt}次: $kw")
        sendSearch(kw)
        sendFavoriteQueryIfNeeded()
        handler.postDelayed({ onSearchTimeout(id, kw, token) }, SEARCH_TIMEOUT_MS)
    }

    private fun sendSearch(kw: String) {
        val i = Intent(ACTION_RECV).apply {
            component = ComponentName(APP_AMAP, AMAP_AUTO_RECEIVER)
            setPackage(APP_AMAP)
            putExtra("KEY_TYPE", KEY_TYPE_SEARCH)
            putExtra("EXTRA_SEARCHTYPE", 0)
            putExtra("EXTRA_KEYWORD", kw)
            putExtra("EXTRA_DEV", 0)
            putExtra("EXTRA_MAXCOUNT", 10)
            putExtra("SOURCE_APP", "NUI")
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        runCatching { context.sendBroadcast(i) }
            .onFailure { Log.w(TAG, "发送搜索广播失败: ${it.message}") }
    }

    private fun sendFavoriteQueryIfNeeded() {
        if (searchCompleted || favoritesResult != null) return
        val i = Intent(ACTION_RECV).apply {
            component = ComponentName(APP_AMAP, AMAP_AUTO_RECEIVER)
            setPackage(APP_AMAP)
            putExtra("KEY_TYPE", KEY_TYPE_FAVORITE)
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        runCatching { context.sendBroadcast(i) }
            .onFailure { Log.w(TAG, "发送收藏夹查询失败: ${it.message}") }
    }

    private fun onSearchTimeout(id: Int, kw: String, token: Int) {
        if (id != searchId || searchCompleted || searchKeyword != kw) return
        if (token != attemptToken) return
        if (globalResult != null) return

        if (searchAttempt >= SEARCH_MAX_ATTEMPTS) {
            Log.w(TAG, "关键字搜索${SEARCH_MAX_ATTEMPTS}次均无响应，结束: $kw")
            if (favoritesResult == null) {
                favoritesResult = emptyList()
                searchListener?.onFavorites(emptyList())
            }
            finishSearch(id, favoritesResult?.isNotEmpty() == true)
            return
        }

        if (!probedOnce) {
            probedOnce = true
            awaitReady = true
            Log.w(TAG, "搜索无响应，探活等待高德就绪（不拉起界面）: $kw")
            probeUntilReady(id, kw, PROBE_MAX_ATTEMPTS)
            handler.postDelayed(
                { onSearchTimeout(id, kw, token) },
                PROBE_INTERVAL_MS * PROBE_MAX_ATTEMPTS + READY_SETTLE_MS
            )
            return
        }

        awaitReady = false
        Log.w(TAG, "搜索无响应，重发(不拉起界面): $kw")
        sendSearchOnce(id, kw)
    }

    private fun probeUntilReady(id: Int, kw: String, remain: Int) {
        if (remain <= 0 || id != searchId || searchCompleted || searchKeyword != kw || !awaitReady) return
        sendQueryState()
        handler.postDelayed({ probeUntilReady(id, kw, remain - 1) }, PROBE_INTERVAL_MS)
    }

    private fun sendQueryState() {
        val q = Intent(ACTION_RECV).apply {
            component = ComponentName(APP_AMAP, AMAP_AUTO_RECEIVER)
            setPackage(APP_AMAP)
            putExtra("KEY_TYPE", KEY_TYPE_QUERY_STATE)
            putExtra("EXTRA_REQUEST_AUTO_STATE", 1)
            putExtra("SOURCE_APP", "NUI")
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        runCatching { context.sendBroadcast(q) }
    }

    private fun handleIntent(i: Intent) {
        when (i.getIntExtra("KEY_TYPE", -1)) {
            KEY_TYPE_SEARCH_RESULT -> handleSearchResult(i)
            KEY_TYPE_FAVORITE -> handleFavoriteResult(i)
            KEY_TYPE_STATE -> handleState(i)
        }
    }

    private fun handleState(i: Intent) {
        // 高德接收器活着了：把等待中的搜索补发出去
        if (awaitReady) {
            awaitReady = false
            val id = searchId
            val kw = searchKeyword
            if (kw != null && !searchCompleted && globalResult == null) {
                Log.i(TAG, "高德已就绪，${READY_SETTLE_MS}ms 后补发搜索: $kw")
                handler.postDelayed({
                    if (id == searchId && searchKeyword == kw && !searchCompleted && globalResult == null) {
                        sendSearchOnce(id, kw)
                    }
                }, READY_SETTLE_MS)
            }
        }
        // 导航态确认
        val t = pendingTarget ?: return
        if (i.getIntExtra("EXTRA_STATE", -1) != STATE_NAVIGATING) return
        if (naviConfirmed) return
        naviConfirmed = true
        pendingTarget = null
        Log.i(TAG, "已进入导航态(STATE=8)，确认导航成功: ${t.name}")
        onNavigating(t.name)
    }

    private fun handleSearchResult(i: Intent) {
        val id = searchId
        val kw = searchKeyword ?: return
        if (searchCompleted || globalResult != null) return
        val json = i.getStringExtra("EXTRA_RESULT")
        val code = i.getIntExtra("EARCH_RESULT_CODE", i.getIntExtra("EXTRA_RESULT_CODE", 0))
        Log.i(TAG, "搜索结果(10042) code=$code len=${json?.length ?: 0}")
        val list = parsePoiArray(json, PoiSource.GLOBAL, null)
        globalResult = list
        attemptToken++ // 失效本次搜索超时回调
        searchListener?.onGlobal(list)
        if (favoritesResult != null) {
            finishSearch(id, list.isNotEmpty() || favoritesResult?.isNotEmpty() == true)
        } else {
            // 再给收藏夹一次机会；超时仍没有就按收藏夹无匹配处理
            sendFavoriteQueryIfNeeded()
            handler.postDelayed({ onFavoriteGraceTimeout(id) }, FAVORITE_GRACE_MS)
        }
    }

    private fun handleFavoriteResult(i: Intent) {
        val id = searchId
        val kw = searchKeyword ?: return
        if (searchCompleted || favoritesResult != null) return
        val json = i.getStringExtra("EXTRA_FAVORITE_DATA")
        Log.i(TAG, "收藏夹返回(11002) len=${json?.length ?: 0}")
        val all = parsePoiArray(json, PoiSource.FAVORITE, null)
        val matched = all.map { it to NavPoi.favoriteMatchScore(it, kw) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .map { it.first }
        favoritesResult = matched
        searchListener?.onFavorites(matched)
        if (globalResult != null) {
            finishSearch(id, matched.isNotEmpty() || globalResult?.isNotEmpty() == true)
        }
    }

    private fun onFavoriteGraceTimeout(id: Int) {
        if (id != searchId || searchCompleted || favoritesResult != null) return
        favoritesResult = emptyList()
        searchListener?.onFavorites(emptyList())
        if (globalResult != null) {
            finishSearch(id, globalResult?.isNotEmpty() == true)
        }
    }

    private fun finishSearch(id: Int, hasAny: Boolean) {
        if (id != searchId || searchCompleted) return
        searchCompleted = true
        val cb = searchListener
        searchListener = null
        searchKeyword = null
        awaitReady = false
        cb?.onComplete(hasAny)
    }

    /** 解析 JSON 数组成候选地点；keyword 非空时只保留匹配项（收藏夹用）。 */
    private fun parsePoiArray(json: String?, source: PoiSource, keyword: String?): List<NavPoi> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            val out = ArrayList<NavPoi>(arr.length())
            for (idx in 0 until arr.length()) {
                val o = arr.optJSONObject(idx) ?: continue
                val lat = o.optDouble("latitude", 0.0)
                val lon = o.optDouble("longitude", 0.0)
                if (lat == 0.0 && lon == 0.0) continue
                if (lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
                val name = o.optString("name").ifBlank { "目的地" }
                val address = o.optString("address").ifBlank {
                    o.optString("addr").ifBlank { "" }
                }
                val distance = NavPoi.parseDistance(o.opt("distance"))
                    ?: NavPoi.estimateDistanceFromLocation(context, lat, lon)
                val poi = NavPoi(
                    name = name,
                    address = address,
                    distanceMeters = distance,
                    latitude = lat,
                    longitude = lon,
                    source = source,
                )
                if (keyword != null && !NavPoi.matchesKeyword(poi, keyword)) continue
                out.add(poi)
            }
            out
        }.getOrElse {
            Log.w(TAG, "解析候选地点失败: ${it.message}")
            emptyList()
        }
    }

    // ---------------- 旧直达入口（兜底/无桌面场景） ----------------

    /** 搜索后直接取第一个结果（收藏匹配优先）发起导航；语音兜底和续航提醒使用。 */
    fun navigate(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        var favorites: List<NavPoi> = emptyList()
        var global: List<NavPoi> = emptyList()
        search(kw, object : SearchListener {
            override fun onFavorites(items: List<NavPoi>) {
                favorites = items
            }

            override fun onGlobal(items: List<NavPoi>) {
                global = items
            }

            override fun onComplete(hasAny: Boolean) {
                val first = favorites.firstOrNull() ?: global.firstOrNull()
                if (first != null) navigateTo(first) else onFailed(kw)
            }
        })
    }

    // ---------------- 选定地点后导航 ----------------

    fun cancelPendingNavigation() {
        naviToken++
        pendingTarget = null
        naviConfirmed = false
    }

    fun navigateTo(poi: NavPoi) {
        start()
        cancelSearch()
        cancelPendingNavigation()
        val token = naviToken
        pendingTarget = poi
        naviConfirmed = false
        handler.postDelayed({ attemptPlannedNavi(token) }, NAVI_DELAY_MS)
    }

    private fun attemptPlannedNavi(token: Int) {
        val t = pendingTarget ?: return
        if (token != naviToken || naviConfirmed) return
        if (VoiceAssistBus.currentPackage != APP_AMAP) {
            Log.i(TAG, "拉起高德并准备路线规划: ${t.name}")
            launchMapUi()
        }
        handler.postDelayed({
            if (token != naviToken || pendingTarget !== t || naviConfirmed) return@postDelayed
            Log.i(TAG, "路线规划导航(10007): ${t.name} ${t.latitude},${t.longitude}")
            sendNaviPlan(t.name, t.latitude, t.longitude)
            handler.postDelayed({
                if (token != naviToken || pendingTarget !== t || naviConfirmed) return@postDelayed
                Log.i(TAG, "未收到 STATE=8，按倒计时已结束处理: ${t.name}")
                naviConfirmed = true
                pendingTarget = null
                onNavigating(t.name)
            }, NAVI_FALLBACK_MS)
        }, NAVI_PREPARE_MS)
    }

    private fun sendNaviPlan(name: String, lat: Double, lon: Double) {
        val i = Intent(ACTION_RECV).apply {
            component = ComponentName(APP_AMAP, AMAP_AUTO_RECEIVER)
            setPackage(APP_AMAP)
            putExtra("KEY_TYPE", KEY_TYPE_NAVI_PLAN)
            putExtra("EXTRA_DNAME", name)
            putExtra("EXTRA_DLAT", lat)
            putExtra("EXTRA_DLON", lon)
            putExtra("ENTRY_LAT", lat)
            putExtra("ENTRY_LON", lon)
            putExtra("EXTRA_DEV", 0)
            putExtra("EXTRA_M", -1)
            putExtra("SOURCE_APP", "NUI")
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        runCatching { context.sendBroadcast(i) }
            .onFailure { Log.w(TAG, "发送路线规划导航广播失败: ${it.message}") }
        handler.postDelayed({ sendQueryState() }, 1200L)
    }
}