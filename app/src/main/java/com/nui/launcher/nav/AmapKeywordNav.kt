package com.nui.launcher.nav

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import org.json.JSONArray

/**
 * 语音「导航到XX」→ 高德直接开始导航。
 *
 * 走 AmapAuto 标准广播协议（docs/AmapAuto标准广播协议_20180813.pdf）：
 *
 * 1. `KEY_TYPE=10023` 关键字搜索（EXTRA_SEARCHTYPE=0 / EXTRA_KEYWORD / EXTRA_DEV=0）
 *    → 高德回 `KEY_TYPE=10042`，EXTRA_RESULT 是 POI 数组 JSON
 *    （poiid/name/address/latitude/longitude/entry_latitude/entry_longitude/distance…）。
 * 2. 取第一个有效坐标，发 `KEY_TYPE=10038` 传入终点直接导航
 *    （POINAME/LAT/LON/ENTRY_LAT/ENTRY_LON/DEV/STYLE/SOURCE_APP）。
 * 3. 用 `12404` 查询 + `10019` 回包确认真的进了导航态，然后回桌面 page0。
 *
 * 不用 `androidauto://voiceOper?operType=7`：外部调用时高德只画出一块空白语音面板
 * （标题 + 一句路况播报），既没有 POI 卡片也没有导航按钮。
 *
 * 冷启动注意：高德没在跑时第一条 10023 只是把进程唤起来（logcat 能看到
 * `Start proc ... for broadcast`），接收器还没注册，重发全被丢弃。所以超时后
 * **只启动一次界面**，再用 12404 探活，等高德回 10019（接收器就绪）并再等一拍
 * （地图/搜索模块初始化），然后重发搜索。早前"每次超时都 startActivity"会让
 * 高德启动页反复闪，最后还叠出一堆结果页。
 */
class AmapKeywordNav(
    private val context: Context,
    private val handler: android.os.Handler,
    /** 导航真的起来了（收到 STATE=8）：回调里播报 + 回桌面 page0 */
    private val onNavigating: (name: String) -> Unit,
    /** 这次语音导航失败（搜不到 / 迟迟进不了导航态）：只提示，不再自动弹结果列表 */
    private val onFailed: (keyword: String) -> Unit,
) {
    companion object {
        private const val TAG = "NuiAmapKeyword"
        private const val ACTION_RECV = "AUTONAVI_STANDARD_BROADCAST_RECV"
        private const val ACTION_SEND = "AUTONAVI_STANDARD_BROADCAST_SEND"
        private const val AMAP_AUTO_RECEIVER =
            "com.autonavi.amapauto.adapter.internal.AmapAutoBroadcastReceiver"
        const val APP_AMAP = "com.autonavi.amapauto"

        private const val KEY_TYPE_SEARCH = 10023
        private const val KEY_TYPE_SEARCH_RESULT = 10042
        private const val KEY_TYPE_NAVI_DIRECT = 10038
        private const val KEY_TYPE_STATE = 10019
        private const val KEY_TYPE_QUERY_STATE = 12404
        private const val STATE_NAVIGATING = 8

        /** 进程级唯一 receiver 与处理回调（见 start() 注释） */
        private var globalReceiver: BroadcastReceiver? = null
        private var activeHandler: ((Intent) -> Unit)? = null

        /** 单次搜索等待结果的时间 */
        private const val SEARCH_TIMEOUT_MS = 2500L
        /** 搜索最多发几次（含启动界面后的补发） */
        private const val SEARCH_MAX_ATTEMPTS = 5
        /** 10038 最多发几次 */
        private const val NAVI_MAX_ATTEMPTS = 3
        /** 探活间隔 / 次数（12404 → 10019） */
        private const val PROBE_INTERVAL_MS = 1500L
        private const val PROBE_MAX_ATTEMPTS = 6
        /** 收到 10019 后再等这么久才发 10023（等地图/搜索模块初始化） */
        private const val READY_SETTLE_MS = 2500L
        /** 收到搜索结果后延时发 10038：高德刚被拉起时还接不住导航指令 */
        private const val NAVI_DELAY_MS = 900L
        /** 发完 10038 的观察窗口，没进入导航态就重发 */
        private const val NAVI_VERIFY_MS = 5000L
    }

    private var pendingKeyword: String? = null
    private var searchAttempt = 0
    /** 是否已经做过一次 12404 探活 */
    private var probedOnce = false
    /** 正在等高德就绪（靠 12404 → 10019 判断接收器活过来） */
    private var awaitReady = false

    private var naviAttempt = 0
    private var naviConfirmed = false
    private var pendingTarget: Triple<String, Double, Double>? = null

    /**
     * 广播只注册一份（进程级）。
     *
     * MainActivity 可能被重建出多个实例，每个实例都会建一个 NavHost；各自
     * registerReceiver 会让同一个 10042/10019 被处理多遍（实测：一次语音导航
     * 发两遍 10038、两遍"退回结果列表"）。所以用静态 receiver + 静态 activeHandler，
     * 谁最后 start 就由谁处理。
     */
    fun start() {
        activeHandler = { i -> handleIntent(i) }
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
        }.onFailure { Log.w(TAG, "注册搜索结果广播失败: ${it.message}") }
    }

    fun stop() {
        // 不注销全局 receiver（保持进程级单份），只把自己从处理链上摘掉
        if (activeHandler != null) activeHandler = null
        pendingKeyword = null
        pendingTarget = null
    }

    private fun handleIntent(i: Intent) {
        when (i.getIntExtra("KEY_TYPE", -1)) {
            KEY_TYPE_SEARCH_RESULT -> handleSearchResult(i)

            KEY_TYPE_STATE -> {
                // 高德接收器活着了：把等待中的搜索补发出去
                if (awaitReady) {
                    awaitReady = false
                    val kw = pendingKeyword
                    if (kw != null) {
                        Log.i(TAG, "高德已就绪，${READY_SETTLE_MS}ms 后补发搜索: $kw")
                        handler.postDelayed({
                            if (pendingKeyword == kw) sendSearchOnce(kw)
                        }, READY_SETTLE_MS)
                    }
                }
                // 导航态确认
                val t = pendingTarget ?: return
                if (i.getIntExtra("EXTRA_STATE", -1) != STATE_NAVIGATING) return
                if (naviConfirmed) return
                naviConfirmed = true
                pendingTarget = null      // 只认第一次，避免重复回桌面
                Log.i(TAG, "已进入导航态(STATE=8)，确认导航成功")
                onNavigating(t.first)
            }
        }
    }

    /** 语音「导航到XX」入口 */
    fun navigate(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        start()
        pendingKeyword = kw
        searchAttempt = 0
        probedOnce = false
        awaitReady = false
        sendSearchOnce(kw)
    }

    // ---------- 搜索 ----------

    private fun sendSearchOnce(kw: String) {
        if (pendingKeyword != kw) return
        searchAttempt++
        Log.i(TAG, "关键字搜索(10023) 第${searchAttempt}次: $kw")
        sendSearch(kw)
        handler.postDelayed({ onSearchTimeout(kw) }, SEARCH_TIMEOUT_MS)
    }

    private fun sendSearch(kw: String) {
        val i = Intent(ACTION_RECV).apply {
            component = ComponentName(APP_AMAP, AMAP_AUTO_RECEIVER)
            setPackage(APP_AMAP)
            putExtra("KEY_TYPE", KEY_TYPE_SEARCH)
            putExtra("EXTRA_SEARCHTYPE", 0)
            putExtra("EXTRA_KEYWORD", kw)
            putExtra("EXTRA_DEV", 0)
            putExtra("EXTRA_MAXCOUNT", 5)
            putExtra("SOURCE_APP", "NUI")
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        runCatching { context.sendBroadcast(i) }
            .onFailure { Log.w(TAG, "发送搜索广播失败: ${it.message}") }
    }

    /**
     * 搜索超时。**不启动高德界面**（前提：高德已经在跑）。
     *
     * 第一次超时先用 12404 探活：广播本身会把高德的进程/接收器唤醒，收到任意
     * 10019 后等地图模块初始化再补发搜索；探活窗口内还是没动静就继续按普通重发
     * 走，次数用完就只提示失败。
     */
    private fun onSearchTimeout(kw: String) {
        if (pendingKeyword != kw) return

        if (searchAttempt >= SEARCH_MAX_ATTEMPTS) {
            pendingKeyword = null
            awaitReady = false
            Log.w(TAG, "关键字搜索${SEARCH_MAX_ATTEMPTS}次均无响应，放弃: $kw")
            onFailed(kw)
            return
        }

        if (!probedOnce) {
            probedOnce = true
            awaitReady = true
            Log.w(TAG, "搜索无响应，探活等待高德就绪（不拉起界面）: $kw")
            probeUntilReady(kw, PROBE_MAX_ATTEMPTS)
            handler.postDelayed(
                { onSearchTimeout(kw) },
                PROBE_INTERVAL_MS * PROBE_MAX_ATTEMPTS + READY_SETTLE_MS
            )
            return
        }

        awaitReady = false
        Log.w(TAG, "搜索无响应，重发(不拉起界面): $kw")
        sendSearchOnce(kw)
    }

    /** 每隔 1.5s 发一次 12404 探活：高德回任意 10019 就认为接收器就绪 */
    private fun probeUntilReady(kw: String, remain: Int) {
        if (remain <= 0 || pendingKeyword != kw || !awaitReady) return
        sendQueryState()
        handler.postDelayed({ probeUntilReady(kw, remain - 1) }, PROBE_INTERVAL_MS)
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

    private fun handleSearchResult(i: Intent) {
        val kw = pendingKeyword ?: return
        val json = i.getStringExtra("EXTRA_RESULT")
        val code = i.getIntExtra("EARCH_RESULT_CODE", i.getIntExtra("EXTRA_RESULT_CODE", 0))
        Log.i(TAG, "搜索结果(10042) code=$code len=${json?.length ?: 0}")
        val target = parseFirstPoi(json)
        if (target == null) {
            pendingKeyword = null
            Log.w(TAG, "搜索结果为空，放弃: $kw")
            onFailed(kw)
            return
        }
        pendingKeyword = null
        Log.i(TAG, "命中POI: ${target.first} ${target.second},${target.third}")
        pendingTarget = target
        naviConfirmed = false
        naviAttempt = 0
        handler.postDelayed({ attemptDirectNavi() }, NAVI_DELAY_MS)
    }

    /** 解析 10042 的 EXTRA_RESULT，取第一个坐标有效的 POI（名称、纬度、经度） */
    private fun parseFirstPoi(json: String?): Triple<String, Double, Double>? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val arr = JSONArray(json)
            for (idx in 0 until arr.length()) {
                val o = arr.optJSONObject(idx) ?: continue
                val lat = o.optDouble("latitude", 0.0)
                val lon = o.optDouble("longitude", 0.0)
                if (lat == 0.0 && lon == 0.0) continue
                if (lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
                val name = o.optString("name").ifBlank { "目的地" }
                return@runCatching Triple(name, lat, lon)
            }
            null
        }.getOrNull()
    }

    // ---------- 直接导航 ----------

    /** 发 10038；观察窗口内没收到 10019 STATE=8 就重发 */
    private fun attemptDirectNavi() {
        val t = pendingTarget ?: return
        if (naviConfirmed) return
        naviAttempt++
        Log.i(TAG, "直接导航(10038) 第${naviAttempt}次: ${t.first}")
        sendDirectNavi(t.first, t.second, t.third)
        if (naviAttempt < NAVI_MAX_ATTEMPTS) {
            handler.postDelayed({
                if (!naviConfirmed) attemptDirectNavi()
            }, NAVI_VERIFY_MS)
        } else {
            handler.postDelayed({
                if (!naviConfirmed) {
                    Log.w(TAG, "10038 ${NAVI_MAX_ATTEMPTS}次均未进入导航态，放弃（不弹结果页）")
                    pendingTarget = null
                    onFailed(t.first)
                }
            }, NAVI_VERIFY_MS)
        }
    }

    /** 10038 传入终点直接导航 */
    private fun sendDirectNavi(name: String, lat: Double, lon: Double) {
        val i = Intent(ACTION_RECV).apply {
            component = ComponentName(APP_AMAP, AMAP_AUTO_RECEIVER)
            setPackage(APP_AMAP)
            putExtra("KEY_TYPE", KEY_TYPE_NAVI_DIRECT)
            putExtra("POINAME", name)
            putExtra("LAT", lat)
            putExtra("LON", lon)
            putExtra("ENTRY_LAT", lat)
            putExtra("ENTRY_LON", lon)
            putExtra("DEV", 0)
            putExtra("STYLE", 2)          // 2=多策略算路（与高德默认语音导航一致）
            putExtra("SOURCE_APP", "NUI")
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        runCatching { context.sendBroadcast(i) }
            .onFailure { Log.w(TAG, "发送直接导航广播失败: ${it.message}") }
        // 顺带查一次状态（12404 → 10019）：已在导航中时高德不会主动重发 10019，
        // 只靠被动广播会误判成"没导航起来"
        handler.postDelayed({ sendQueryState() }, 1200L)
    }
}