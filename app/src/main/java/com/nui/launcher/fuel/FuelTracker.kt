package com.nui.launcher.fuel

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.nui.launcher.car.CarProps
import java.util.concurrent.Executors

/**
 * 车辆油耗采样器（只保留策略2）：
 * - 车机唯一可用的油量相关来源是原厂 CLU 剩余续航 [PROP_VENDOR_DISTANCE_TO_EMPTY]；
 * - 用原厂 VehicleStatus 平均油耗 × 剩余续航估算剩余油量；
 * - 平均油耗读不到时，退回满油续航基准估算百分比；
 * - 不再读取本车 VHAL 不存在或无权限的属性（FUEL_LEVEL / INFO_FUEL_CAPACITY /
 *   PERF_ODOMETER / RANGE_REMAINING），也不再申请 CAR_ENERGY 权限；
 * - 每次启动、回到桌面超过 5 分钟、挂 P 档时各采一次，挂 P 档采样可在加油前记录本段行程终点。
 */
object FuelTracker {
    private const val TAG = "NUI.Fuel"

    /** 原厂 CLU 剩余续航（原厂 CarLife 通过 CarClusterManager 读同一个属性） */
    private const val PROP_VENDOR_DISTANCE_TO_EMPTY = 557867031
    /** 原厂 VehicleStatus 车辆状态（平均油耗字段） */
    private const val PROP_VENDOR_VEHICLE_STATUS = 775946267
    private const val AREA_STATUS_AVG_FUEL = 3
    private const val AREA_STATUS_AVG_DIGIT = 4
    private const val AREA_STATUS_TERM_AVG_FUEL = 6
    private const val AREA_STATUS_TERM_AVG_DIGIT = 7
    private const val AREA_STATUS_AVG_UNIT = 13

    /** 模拟器调试覆盖（Settings.Global） */
    const val DEBUG_KEY_LEVEL = "nui_fuel_debug_level"
    const val DEBUG_KEY_CAPACITY = "nui_fuel_debug_capacity"
    const val DEBUG_KEY_RANGE = "nui_fuel_debug_range"

    private const val RESUME_SAMPLE_MIN_INTERVAL_MS = 5 * 60_000L
    private const val CONFIRM_DELAY_MS = 2_200L

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "NUI.FuelTracker").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var lastSampleAtElapsed = 0L

    /** 最近一次采样失败的具体原因（仅写日志，不在界面展示） */
    @Volatile
    var lastError: String? = null
        private set

    /** 一次车辆油量读取的结果：成功时 reading 非空，失败时 error 给出具体原因 */
    data class VehicleRead(val reading: FuelReading?, val error: String?)

    /** NUI 进程启动时调用：必定采样一次 */
    fun onLauncherStart(ctx: Context) {
        sampleAsync(ctx)
    }

    /** NUI 回到前台时调用：距上次采样超过 5 分钟才补采，避免频繁 binder 调用 */
    fun onLauncherResume(ctx: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSampleAtElapsed < RESUME_SAMPLE_MIN_INTERVAL_MS) return
        sampleAsync(ctx)
    }

    /**
     * 挂 P 档时调用：每次从行驶切到驻车采样一次。
     * 若停车后立即加油、下次启动时续航已经升高，没有这次采样就会丢失整段行程的续航差；
     * 因此在 P 档记下低续航终点，保证下一段加油区间里程不丢。
     */
    fun onGearParked(ctx: Context) {
        sampleAsync(ctx)
    }

    /** 异步采样一次；若检测到疑似加油，2.2 秒后自动复读确认 */
    fun sampleAsync(ctx: Context, callback: ((ObserveResult?) -> Unit)? = null) {
        val app = ctx.applicationContext
        lastSampleAtElapsed = SystemClock.elapsedRealtime()
        executor.execute {
            var result: ObserveResult? = null
            try {
                val first = readVehicleDetailed(app)
                if (first.reading != null) {
                    lastError = null
                    result = FuelRepository.observe(app, first.reading)
                    if (result.needsConfirm) {
                        try {
                            Thread.sleep(CONFIRM_DELAY_MS)
                        } catch (_: InterruptedException) {
                            return@execute
                        }
                        val second = readVehicleDetailed(app)
                        if (second.reading != null) {
                            lastError = null
                            result = FuelRepository.observe(app, second.reading)
                        } else {
                            lastError = second.error ?: "复读确认失败：未知原因"
                            Log.w(TAG, "复读采样失败: $lastError")
                        }
                    }
                } else {
                    lastError = first.error ?: "读取车辆续航失败：未知原因"
                    Log.w(TAG, "采样失败: $lastError")
                }
            } catch (t: Throwable) {
                lastError = "采样异常：${t.javaClass.simpleName}: ${t.message}"
                Log.w(TAG, "采样失败: ${t.javaClass.simpleName}: ${t.message}")
            }
            if (callback != null) {
                main.post { callback(result) }
            }
        }
    }

    /** 读取当前油量/续航；读不到返回 null（原因见 [lastError]） */
    fun readVehicle(ctx: Context): FuelReading? = readVehicleDetailed(ctx).reading

    /** 读取当前车辆数据：策略2（原厂续航 × 平均油耗，失败则用满油续航基准兜底） */
    fun readVehicleDetailed(ctx: Context): VehicleRead {
        readDebugOverride(ctx)?.let { reading ->
            lastError = null
            Log.i(TAG, "debug inject: level=${reading.levelPct} cap=${reading.capacityL} range=${reading.rangeKm}")
            return VehicleRead(reading, null)
        }

        val capacity = FuelRepository.DEFAULT_CAPACITY_L
        val rangeRes = readVendorRangeDetailed(ctx)
        val rangeKm = rangeRes.value
        if (rangeKm == null || rangeKm !in 1..2500) {
            val error = "读取原厂续航 DISTANCE_TO_EMPTY_FUEL" +
                "（0x${Integer.toHexString(PROP_VENDOR_DISTANCE_TO_EMPTY)}）失败：" +
                (rangeRes.error ?: "返回空值或超范围（$rangeKm）")
            lastError = error
            Log.w(TAG, "sampling failed: $error")
            return VehicleRead(null, error)
        }

        val avgRes = readAvgFuel(ctx)
        val avgLPer100 = avgRes.lPer100
        if (avgLPer100 != null) {
            val estLiters = (rangeKm * avgLPer100 / 100f).coerceAtLeast(0f)
            val estPct = (estLiters / capacity * 100f).coerceIn(0f, 100f)
            val reading = FuelReading(
                levelPct = estPct,
                capacityL = capacity,
                rangeKm = rangeKm,
                timeMs = System.currentTimeMillis(),
            )
            lastError = null
            Log.i(
                TAG,
                "strategy2 ok: range=$rangeKm avgLPer100=$avgLPer100 estLiters=$estLiters estLevel=$estPct cap=$capacity"
            )
            return VehicleRead(reading, null)
        }

        // 平均油耗读不到/异常时，退回满油续航基准估算百分比
        val fullRangeKm = FuelRepository.calibrateFullRange(ctx, rangeKm)
        val estPct = (rangeKm / fullRangeKm * 100f).coerceIn(0f, 100f)
        val reading = FuelReading(
            levelPct = estPct,
            capacityL = capacity,
            rangeKm = rangeKm,
            timeMs = System.currentTimeMillis(),
        )
        lastError = null
        Log.i(
            TAG,
            "strategy2 fallback ok: range=$rangeKm fullRange=$fullRangeKm estLevel=$estPct cap=$capacity " +
                "(avg: ${avgRes.error ?: "不可用"})"
        )
        return VehicleRead(reading, null)
    }

    private data class AvgFuelResult(
        val lPer100: Float?,
        val error: String?,
    )

    /**
     * 读取 VENDOR_CANRX_VEHICLE_STATUS（0x2e40002b）的平均油耗字段：
     * - area 3/4: 平均油耗 + 小数位
     * - area 6/7: 长期平均油耗 + 小数位
     * - area 13: 油耗单位
     * 优先用 area3，无效时退回 area6。单位代码沿用原厂猜测：1=km/L、2=L/100km。
     */
    private fun readAvgFuel(ctx: Context): AvgFuelResult {
        val avgRaw = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_AVG_FUEL)
        val avgDigit = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_AVG_DIGIT)
        val unit = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_AVG_UNIT)
        val avgParsed = parseAvgFuel(avgRaw.first, avgDigit.first, unit.first, avgRaw.second, "area3 平均油耗")
        if (avgParsed.lPer100 != null) return avgParsed

        // area3 无效时才尝试长期平均油耗，避免读取不必要的属性
        val termRaw = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_TERM_AVG_FUEL)
        val termDigit = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_TERM_AVG_DIGIT)
        val termParsed = parseAvgFuel(
            termRaw.first, termDigit.first, unit.first, termRaw.second, "area6 长期平均油耗"
        )
        if (termParsed.lPer100 != null) return termParsed
        return AvgFuelResult(
            null,
            "area3：${avgParsed.error ?: "未知原因"}；area6：${termParsed.error ?: "未知原因"}",
        )
    }

    private fun parseAvgFuel(
        raw: Int?,
        digitRaw: Int?,
        unitRaw: Int?,
        rawError: String?,
        label: String,
    ): AvgFuelResult {
        if (raw == null) return AvgFuelResult(null, "$label 读取失败：${rawError ?: "返回空值"}")
        if (raw <= 0) return AvgFuelResult(null, "$label 返回非正值：$raw")
        val digit = digitRaw?.takeIf { it in 0..3 } ?: 1
        val divisor = when (digit) {
            0 -> 1f
            1 -> 10f
            2 -> 100f
            3 -> 1000f
            else -> 10f
        }
        val scaled = raw / divisor
        if (!scaled.isFinite() || scaled <= 0f) {
            return AvgFuelResult(null, "$label 换算失败：raw=$raw digit=$digit")
        }
        val converted = if (unitRaw == 1) 100f / scaled else scaled
        return if (converted in 1f..80f) {
            AvgFuelResult(converted, null)
        } else {
            AvgFuelResult(
                null,
                "$label 超出合理范围：raw=$raw digit=$digit unit=$unitRaw -> " +
                    String.format(java.util.Locale.US, "%.2f", converted) + " L/100km"
            )
        }
    }

    private fun readVendorArea(ctx: Context, prop: Int, area: Int): Pair<Int?, String?> =
        readVendorIntOrFloat(ctx, prop, area)

    private fun readVendorIntOrFloat(ctx: Context, prop: Int, area: Int): Pair<Int?, String?> {
        val intRes = CarProps.readIntPropertyDetailed(ctx, prop, area)
        val iv = intRes.value?.takeIf { it.isFinite() }?.toInt()
        if (iv != null) return iv to null
        val floatRes = CarProps.readFloatPropertyDetailed(ctx, prop, area)
        val fv = floatRes.value?.takeIf { it.isFinite() }?.toInt()
        if (fv != null) return fv to null
        val err = listOfNotNull(intRes.error, floatRes.error).distinct().joinToString("；").ifEmpty { "返回空值" }
        return null to err
    }

    private fun readDebugOverride(ctx: Context): FuelReading? {
        val cr = ctx.contentResolver
        val level = Settings.Global.getString(cr, DEBUG_KEY_LEVEL)
            ?.trim()?.toFloatOrNull() ?: return null
        val cap = Settings.Global.getString(cr, DEBUG_KEY_CAPACITY)
            ?.trim()?.toFloatOrNull()?.takeIf { it in 15f..120f }
            ?: FuelRepository.DEFAULT_CAPACITY_L
        val range = Settings.Global.getString(cr, DEBUG_KEY_RANGE)
            ?.trim()?.toIntOrNull()?.takeIf { it in 0..2500 }
        return FuelReading(
            levelPct = level,
            capacityL = cap,
            rangeKm = range,
            timeMs = System.currentTimeMillis(),
        )
    }

    private data class RangeRead(val value: Int?, val error: String?)

    private fun readVendorRangeDetailed(ctx: Context): RangeRead {
        val vendorRes = CarProps.readIntPropertyDetailed(ctx, PROP_VENDOR_DISTANCE_TO_EMPTY, 0)
        val vendor = vendorRes.value?.toInt()
        if (vendor != null) {
            if (vendor in 1..2500) return RangeRead(vendor, null)
            return RangeRead(null, "原厂续航返回无效值：$vendor（不在 1~2500 km 范围内）")
        }
        return RangeRead(null, vendorRes.error ?: "原厂续航属性返回空值")
    }
}