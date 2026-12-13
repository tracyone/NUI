package com.nui.launcher.car

import android.content.Context
import android.util.Log

/**
 * 「桌面设置 - 地图」里的两个调试项（不属于正式功能，只用于上车验证可行性）。
 *
 * 依据逆向文档：
 * - 百度地图仪表盘投屏_逆向分析.md：百度用 int 车控属性写 CarClusterManager，仪表 MCU 贴自己的图标。
 * - 百度地图自动隧道模式_逆向分析.md：AutoTunnelController 直接写车窗 / 内循环属性，不涉及报文。
 *
 * 注意「怎么算执行成功」：写属性不抛异常只代表命令送到了 CarService，不代表 MCU 真的动了。
 * 所以每次下发后都会等一会儿，再读 VENDOR_CANRX_* 回读属性确认实际状态，并把回读结果写进 toast。
 */
object CarDebugTests {
    private const val TAG = "NUI.CarDebugTests"

    /** 车窗电机从全开到全关要 3~5s，回读必须轮询到全关为止，不能只睡一次 */
    private const val WINDOW_MOVE_TIMEOUT_MS = 6000L
    private const val POLL_STEP_MS = 400L
    /** 只是让 CarService 落值的短等待 */
    private const val VERIFY_DELAY_MS = 1200L
    /** 仪表属性没有 MCU 回读，等短一点只为让 CarService 落值 */
    private const val CLUSTER_VERIFY_DELAY_MS = 500L

    // ---- 仪表 TBT（导航诱导）属性 ----
    private const val SERVICE_CLUSTER = "_cluster"
    private const val TBT_DISP_TYPE = 557869057            // VENDOR_CANTX_CLU_TBT_DISP_TYPE
    private const val TBT_DISTANCE_OVER = 557869060        // VENDOR_CANTX_CLU_TBT_DISTANCE_TURN_OVER_POINT
    private const val TBT_DISTANCE_UNDER = 557869063       // VENDOR_CANTX_CLU_TBT_DISTANCE_TURN_UNDER_POINT
    private const val TBT_SCALE = 557869062                // VENDOR_CANTX_CLU_TBT_SCALE 0=米 1=公里
    private const val NAVI_APPLIED = 557869073             // 握手位，必须 1
    private const val NAVI_STATUS = 557869074              // 握手位，必须 1
    private const val EST_TYPE = 557869113
    private const val EST_UNIT = 557869107
    private const val EST_OVER = 557869106
    private const val EST_UNDER = 557869105
    private const val EST_HOUR = 557869108
    private const val EST_MIN = 557869109
    private const val EST_TIME_FORMAT = 557869112
    private const val EST_TIME_TYPE = 557869111

    // ---- 车窗 / 空调属性 ----
    private const val SERVICE_CABIN = "cabin"
    private const val SERVICE_HVAC = "hvac"
    private const val WINDOW_OPEN = 591411201               // VENDOR_CANTX_WINDOW_OPEN
    private const val WINDOW_STATUS = 591409176             // VENDOR_CANRX_WINDOW_DETAIL_OPEN_STATUS
    private const val HVAC_RECIRC_SET = 557852689           // VENDOR_CANTX_HVAC_RECIRC
    private const val HVAC_RECIRC_ON = 354419976            // 标准 HVAC_RECIRC_ON
    private const val HVAC_RECIRC_AREA = 117

    /** 四门车窗的 areaId：左前 / 右前 / 左后 / 右后 */
    private val WINDOW_AREAS = intArrayOf(16, 64, 256, 1024)
    private val WINDOW_NAMES = arrayOf("左前", "右前", "左后", "右后")

    data class Result(val ok: Boolean, val on: Boolean, val msg: String)

    private var clusterOn = false
    private var tunnelOn = false
    private var backup: Map<Int, Int?> = emptyMap()
    private var backupRecirc: Boolean? = null

    fun isClusterOn() = clusterOn
    fun isTunnelOn() = tunnelOn

    // ---------------- 仪表投屏 ----------------

    /** 结果要等回读，放到后台线程做，回调在主线程由调用方 post */
    fun toggleClusterTestAsync(ctx: Context, cb: (Result) -> Unit) {
        Thread { cb(toggleClusterTest(ctx)) }.start()
    }

    private fun toggleClusterTest(ctx: Context): Result {
        return if (clusterOn) clearClusterTest(ctx) else showClusterTest(ctx)
    }

    private fun showClusterTest(ctx: Context): Result {
        // 固定假数据：左转、3.6 km、全程剩余 115.0 km / 1 小时 43 分
        val writes = listOf(
            Triple(NAVI_APPLIED, 0, 1),
            Triple(NAVI_STATUS, 0, 1),
            Triple(TBT_DISP_TYPE, 0, 70),      // 70 = 左转
            Triple(TBT_SCALE, 0, 1),           // 1 = 公里
            Triple(TBT_DISTANCE_OVER, 0, 3),
            Triple(TBT_DISTANCE_UNDER, 0, 6),  // 3.6 km
            Triple(EST_TYPE, 0, 0),
            Triple(EST_UNIT, 0, 1),
            Triple(EST_OVER, 0, 115),
            Triple(EST_UNDER, 0, 0),
            Triple(EST_HOUR, 0, 1),
            Triple(EST_MIN, 0, 43),
            Triple(EST_TIME_TYPE, 0, 2),       // 2 = 剩余时长
            Triple(EST_TIME_FORMAT, 0, 2)      // 2 = 24 小时制
        )
        val okCount = writes.count { (prop, area, v) -> CarProps.setInt(ctx, SERVICE_CLUSTER, prop, area, v) }
        if (okCount == 0) {
            clusterOn = false
            return Result(false, false, "写仪表失败：${CarProps.lastError ?: "未知原因"}")
        }
        sleep(CLUSTER_VERIFY_DELAY_MS)
        // 仪表这边没有 MCU 回读属性，只能回读自己写的值：证明 CarService 收下了，仪表是否点亮要看仪表本身
        val dispType = CarProps.getInt(ctx, SERVICE_CLUSTER, TBT_DISP_TYPE, 0)
        val applied = CarProps.getInt(ctx, SERVICE_CLUSTER, NAVI_APPLIED, 0)
        clusterOn = applied == 1 || dispType != null
        return Result(
            true, clusterOn,
            "已写入 $okCount/${writes.size} 条，回读 disp=$dispType applied=$applied（仪表是否亮需看仪表盘）"
        )
    }

    private fun clearClusterTest(ctx: Context): Result {
        val writes = listOf(
            Triple(TBT_DISP_TYPE, 0, 8),       // 8 = 无效，仪表收起 TBT 区块
            Triple(NAVI_APPLIED, 0, 0),
            Triple(NAVI_STATUS, 0, 0),
            Triple(TBT_SCALE, 0, 0),
            Triple(TBT_DISTANCE_OVER, 0, 0),
            Triple(TBT_DISTANCE_UNDER, 0, 0),
            Triple(EST_UNIT, 0, 0),
            Triple(EST_OVER, 0, 0),
            Triple(EST_UNDER, 0, 0),
            Triple(EST_HOUR, 0, 0),
            Triple(EST_MIN, 0, 0)
        )
        val okCount = writes.count { (prop, area, v) -> CarProps.setInt(ctx, SERVICE_CLUSTER, prop, area, v) }
        if (okCount == 0) {
            return Result(false, clusterOn, "清除失败：${CarProps.lastError ?: "未知原因"}")
        }
        sleep(CLUSTER_VERIFY_DELAY_MS)
        val dispType = CarProps.getInt(ctx, SERVICE_CLUSTER, TBT_DISP_TYPE, 0)
        clusterOn = false
        return Result(true, false, "已清除，回读 disp=$dispType（8 = 已退出导航态）")
    }

    // ---------------- 自动隧道模式（只做车窗 + 内循环，不动天窗） ----------------

    fun toggleTunnelTestAsync(ctx: Context, cb: (Result) -> Unit) {
        Thread { cb(toggleTunnelTest(ctx)) }.start()
    }

    private fun toggleTunnelTest(ctx: Context): Result {
        return if (tunnelOn) exitTunnel(ctx) else enterTunnel(ctx)
    }

    private fun enterTunnel(ctx: Context): Result {
        val snapshot = LinkedHashMap<Int, Int?>()
        var writeOk = 0

        WINDOW_AREAS.forEach { area ->
            snapshot[area] = CarProps.getInt(ctx, SERVICE_CABIN, WINDOW_STATUS, area)
            if (CarProps.setInt(ctx, SERVICE_CABIN, WINDOW_OPEN, area, 6)) writeOk++   // 6 = 自动升窗
        }
        backupRecirc = CarProps.getBool(ctx, SERVICE_HVAC, HVAC_RECIRC_ON, HVAC_RECIRC_AREA)
        if (CarProps.setInt(ctx, SERVICE_HVAC, HVAC_RECIRC_SET, 0, 1)) writeOk++      // 1 = 内循环
        backup = snapshot

        if (writeOk == 0) {
            return Result(false, false, "下发失败：${CarProps.lastError ?: "未知原因"}")
        }

        // 回读确认：车窗全关 = 0，内循环 = true；窗在动就继续等，直到超时
        var statuses: List<Int?> = emptyList()
        var recirc: Boolean? = null
        var closed = 0
        var waited = 0L
        while (true) {
            statuses = WINDOW_AREAS.map { CarProps.getInt(ctx, SERVICE_CABIN, WINDOW_STATUS, it) }
            recirc = CarProps.getBool(ctx, SERVICE_HVAC, HVAC_RECIRC_ON, HVAC_RECIRC_AREA)
            closed = statuses.count { it == 0 }
            if ((closed == WINDOW_AREAS.size && recirc == true) || waited >= WINDOW_MOVE_TIMEOUT_MS) break
            sleep(POLL_STEP_MS)
            waited += POLL_STEP_MS
        }
        val confirmed = closed == WINDOW_AREAS.size && recirc == true

        Log.i(TAG, "进入隧道模式：下发 $writeOk/5，等待 ${waited}ms，回读车窗=$statuses 内循环=$recirc 原车窗=$snapshot 原循环=$backupRecirc")
        tunnelOn = true
        val detail = "回读：车窗全关 $closed/4，内循环=${if (recirc == true) "开" else recirc ?: "读不到"}"
        return Result(
            confirmed, true,
            if (confirmed) "已进入隧道模式：$detail"
            else "已下发，${waited}ms 内回读到 $detail（仍在动作可再点一次查看状态）"
        )
    }

    private fun exitTunnel(ctx: Context): Result {
        if (backup.isEmpty() && backupRecirc == null) {
            tunnelOn = false
            return Result(false, false, "没有备份数据，未下发恢复指令")
        }
        var writeOk = 0
        backup.forEach { (area, status) ->
            if (status != null) {
                if (CarProps.setInt(ctx, SERVICE_CABIN, WINDOW_OPEN, area, windowRecoverValue(status))) writeOk++
            }
        }
        val recirc = if (backupRecirc == true) 1 else 0
        if (CarProps.setInt(ctx, SERVICE_HVAC, HVAC_RECIRC_SET, 0, recirc)) writeOk++

        // 恢复也是电机动作，同样轮询
        var statuses: List<Int?> = emptyList()
        var nowRecirc: Boolean? = null
        var waited = 0L
        val expected = backup.values.toList()
        while (true) {
            statuses = WINDOW_AREAS.map { CarProps.getInt(ctx, SERVICE_CABIN, WINDOW_STATUS, it) }
            nowRecirc = CarProps.getBool(ctx, SERVICE_HVAC, HVAC_RECIRC_ON, HVAC_RECIRC_AREA)
            if ((statuses == expected && nowRecirc == backupRecirc) || waited >= WINDOW_MOVE_TIMEOUT_MS) break
            sleep(POLL_STEP_MS)
            waited += POLL_STEP_MS
        }
        val restored = statuses == expected && nowRecirc == backupRecirc

        Log.i(TAG, "退出隧道模式：下发 $writeOk，等待 ${waited}ms，回读车窗=$statuses 内循环=$nowRecirc 期望车窗=$expected 期望循环=$backupRecirc")
        tunnelOn = false
        backup = emptyMap()
        backupRecirc = null
        return Result(
            restored, false,
            if (restored) "已退出隧道模式：车窗/循环已回到进入前状态"
            else "已下发恢复，但回读不一致：车窗=$statuses 内循环=$nowRecirc"
        )
    }

    /** 详情状态 → 恢复时的 VENDOR_CANTX_WINDOW_OPEN 值（与百度 getWindowRecoverValue 一致） */
    private fun windowRecoverValue(detailStatus: Int): Int = when (detailStatus) {
        1 -> 3   // 开 1~30% → 3
        2 -> 4   // 开 31~99% → 4
        3 -> 5   // 全开 → 5
        else -> 0 // 全关 / 无效 → 0
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}