package com.nui.launcher.fuel

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.nui.launcher.car.CarProps
import java.util.concurrent.Executors

/**
 * 车辆油量/里程采样器：
 * - 真实车机：标准 CarPropertyManager 属性 FUEL_LEVEL、INFO_FUEL_CAPACITY、PERF_ODOMETER，
 *   续航优先取原厂 VENDOR_CANRX_CLU_DISTANCE_TO_EMPTY_FUEL；
 * - 模拟器/调试：读取 Settings.Global 的 nui_fuel_debug_* 覆盖值，方便不接车机直接验证启动采样；
 * - 每次启动采一次；运行中回到桌面超过 5 分钟也补采一次（车机 ACC 循环不一定杀进程）。
 */
object FuelTracker {
    private const val TAG = "NUI.Fuel"

    /** 标准 Android Car 属性（area 0） */
    private const val PROP_FUEL_LEVEL = 291504903
    private const val PROP_INFO_FUEL_CAPACITY = 291504388
    private const val PROP_PERF_ODOMETER = 291504644
    private const val PROP_RANGE_REMAINING = 291504904
    /** 原厂 CLU 剩余续航（原厂 CarLife 通过 CarClusterManager 读同一个属性） */
    private const val PROP_VENDOR_DISTANCE_TO_EMPTY = 557867031
    /** 原厂 VehicleStatus 车辆状态（平均油耗；原厂 Baidu 车联读取的是 DTE，这里用来取平均油耗） */
    private const val PROP_VENDOR_VEHICLE_STATUS = 775946267
    private const val AREA_STATUS_AVG_FUEL = 3
    private const val AREA_STATUS_AVG_DIGIT = 4
    private const val AREA_STATUS_TERM_AVG_FUEL = 6
    private const val AREA_STATUS_TERM_AVG_DIGIT = 7
    private const val AREA_STATUS_AVG_UNIT = 13

    /** 模拟器调试覆盖（Settings.Global） */
    const val DEBUG_KEY_LEVEL = "nui_fuel_debug_level"
    const val DEBUG_KEY_CAPACITY = "nui_fuel_debug_capacity"
    const val DEBUG_KEY_ODOMETER = "nui_fuel_debug_odometer"
    const val DEBUG_KEY_RANGE = "nui_fuel_debug_range"

    private const val CAR_ENERGY_PERMISSION = "android.car.permission.CAR_ENERGY"
    const val REQ_CAR_ENERGY = 0x4655

    private const val RESUME_SAMPLE_MIN_INTERVAL_MS = 5 * 60_000L
    private const val CONFIRM_DELAY_MS = 2_200L

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "NUI.FuelTracker").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var lastSampleAtElapsed = 0L

    /** 最近一次采样失败的具体原因（两种策略都失败时，供界面弹窗展示） */
    @Volatile
    var lastError: String? = null
        private set

    /** 策略1失败但策略2兜底成功时的调试提示（界面仍要弹窗提示“现在处于调试阶段”） */
    @Volatile
    var lastDebugNotice: String? = null
        private set

    /** 最近一次成功采样时的容量来源等补充信息 */
    @Volatile
    var lastInfo: String? = null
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
                    lastError = first.error ?: "读取车辆油量失败：未知原因"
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

    /** 读取当前油量/里程/续航；读不到返回 null（原因见 [lastError]） */
    fun readVehicle(ctx: Context): FuelReading? = readVehicleDetailed(ctx).reading

    /** 读取当前车辆数据，按顺序尝试两种策略并返回具体失败原因 */
    fun readVehicleDetailed(ctx: Context): VehicleRead {
        readDebugOverride(ctx)?.let { reading ->
            lastError = null
            lastDebugNotice = null
            lastInfo = "调试注入数据"
            Log.i(TAG, "debug inject: level=${reading.levelPct} odo=${reading.odometerKm} cap=${reading.capacityL} range=${reading.rangeKm}")
            return VehicleRead(reading, null)
        }

        val hasEnergyPerm = hasCarEnergyPermission(ctx)
        val capRes = CarProps.readFloatPropertyDetailed(ctx, PROP_INFO_FUEL_CAPACITY, 0)
        val capValue = capRes.value?.takeIf { it in 15f..120f }
        val capacity = capValue ?: FuelRepository.DEFAULT_CAPACITY_L
        val capacityInfo = if (capValue != null) {
            "油箱容量：读取自车机 ${capValue} L"
        } else {
            "油箱容量：使用预置默认 ${capacity} L（INFO_FUEL_CAPACITY 读取失败：${capRes.error ?: "返回空值或超范围"}）"
        }
        val storedOdo = FuelRepository.load(ctx).currentOdoKm
        var odo = readFloatOrInt(ctx, PROP_PERF_ODOMETER)?.takeIf { it > 0f }
        if (odo == null) odo = readGlobalOdometer(ctx)
        val measuredOdo = odo ?: storedOdo ?: 0f

        // ===================== 策略1：标准 FUEL_LEVEL 油量百分比 =====================
        val strategy1Error: String
        if (!hasEnergyPerm) {
            strategy1Error = "未授予 android.car.permission.CAR_ENERGY 权限，无法读取标准 FUEL_LEVEL 油量百分比"
        } else {
            val floatRes = CarProps.readFloatPropertyDetailed(ctx, PROP_FUEL_LEVEL, 0)
            var level = floatRes.value
            var levelErr = floatRes.error
            if (level == null) {
                val intRes = CarProps.readIntPropertyDetailed(ctx, PROP_FUEL_LEVEL, 0)
                if (intRes.value != null) {
                    level = intRes.value
                    levelErr = null
                } else {
                    levelErr = listOfNotNull(levelErr, intRes.error).distinct().joinToString("；").ifEmpty { null }
                }
            }
            if (level == null) {
                val ids = CarProps.propertyIds(ctx)
                val inList = ids?.contains(PROP_FUEL_LEVEL)
                strategy1Error = when (inList) {
                    false -> "车机 CarService 的 property list 中没有 " +
                        "FUEL_LEVEL（0x${Integer.toHexString(PROP_FUEL_LEVEL)}），" +
                        "说明该车 VHAL 未提供剩余油量百分比属性"
                    true -> "FUEL_LEVEL 在车机属性列表中，但读取失败：${levelErr ?: "返回空值"}"
                    null -> "读取 FUEL_LEVEL 失败，且无法获取车机 property list：${levelErr ?: "未知原因"}" +
                        "（CarProps：${CarProps.lastError ?: "未报告错误"}）"
                }
            } else if (level !in 0f..100f) {
                strategy1Error = "FUEL_LEVEL 返回异常值：$level（不在 0~100 范围内）"
            } else {
                val range = readVendorRangeDetailed(ctx)
                val reading = FuelReading(
                    levelPct = level,
                    odometerKm = measuredOdo,
                    capacityL = capacity,
                    rangeKm = range.value,
                    timeMs = System.currentTimeMillis(),
                )
                lastError = null
                lastDebugNotice = null
                lastInfo = "策略1成功：读取标准 FUEL_LEVEL；$capacityInfo" +
                    (range.error?.let { "；续航读取问题：$it" } ?: "")
                Log.i(TAG, "strategy1 ok: level=$level odo=${reading.odometerKm} cap=$capacity range=${reading.rangeKm}")
                return VehicleRead(reading, null)
            }
        }

        // ===================== 策略2：原厂续航 DISTANCE_TO_EMPTY_FUEL × VehicleStatus 平均油耗 =====================
        val rangeRes = readVendorRangeDetailed(ctx)
        val rangeKm = rangeRes.value
        val statusInfo = readVehicleStatusDebug(ctx)
        if (rangeKm != null && rangeKm in 1..2500) {
            val avgLPer100 = statusInfo.avgLPer100
            if (avgLPer100 != null) {
                val estLiters = (rangeKm * avgLPer100 / 100f).coerceAtLeast(0f)
                val estPct = (estLiters / capacity * 100f).coerceIn(0f, 100f)
                val reading = FuelReading(
                    levelPct = estPct,
                    odometerKm = measuredOdo,
                    capacityL = capacity,
                    rangeKm = rangeKm,
                    timeMs = System.currentTimeMillis(),
                )
                val pctText = String.format(java.util.Locale.US, "%.1f", estPct)
                val avgText = String.format(java.util.Locale.US, "%.1f", avgLPer100)
                val litersText = String.format(java.util.Locale.US, "%.1f", estLiters)
                lastError = null
                lastInfo = "策略2成功：原厂续航 $rangeKm km × VehicleStatus 平均油耗 $avgText L/100km ÷ 100 = " +
                    "约 $litersText L，占 ${capacity}L 油箱 $pctText%；$capacityInfo"
                lastDebugNotice = "策略1失败：$strategy1Error\n\n" +
                    "策略2成功：原厂续航 $rangeKm km × VehicleStatus 平均油耗 $avgText L/100km ÷ 100 " +
                    "≈ 剩余油量 $litersText L（$pctText%，油箱 ${capacity} L）。\n\n" +
                    statusInfo.debugSummary + "\n\n" +
                    "现在处于调试阶段，已自动切换到策略2。"
                Log.i(TAG, "strategy2 ok: range=$rangeKm avgLPer100=$avgLPer100 estLiters=$estLiters estLevel=$estPct cap=$capacity; ${statusInfo.debugSummary}")
                return VehicleRead(reading, null)
            }

            // 平均油耗读不到/异常时，才退回旧的固定满油续航基准
            val fullRangeKm = FuelRepository.calibrateFullRange(ctx, rangeKm)
            val estPct = (rangeKm / fullRangeKm * 100f).coerceIn(0f, 100f)
            val reading = FuelReading(
                levelPct = estPct,
                odometerKm = measuredOdo,
                capacityL = capacity,
                rangeKm = rangeKm,
                timeMs = System.currentTimeMillis(),
            )
            val pctText = String.format(java.util.Locale.US, "%.1f", estPct)
            val fullText = String.format(java.util.Locale.US, "%.0f", fullRangeKm)
            val litersText = String.format(java.util.Locale.US, "%.1f", estPct / 100f * capacity)
            lastError = null
            lastInfo = "策略2成功（兜底）：该车未读出可用平均油耗，由原厂续航 $rangeKm km 反推油量 $pctText%" +
                "（满油基准 $fullText km，约 $litersText L）；$capacityInfo"
            lastDebugNotice = "策略1失败：$strategy1Error\n\n" +
                "策略2成功（兜底）：未能从 VENDOR_CANRX_VEHICLE_STATUS 解析出有效平均油耗" +
                "（${statusInfo.avgError ?: "返回空值或超范围"}），" +
                "改用原厂续航 $rangeKm km 与满油基准 $fullText km 估算剩余油量 $pctText%（约 $litersText L）。\n\n" +
                statusInfo.debugSummary + "\n\n" +
                "现在处于调试阶段，已自动切换到策略2。"
            Log.i(TAG, "strategy2 fallback ok: range=$rangeKm fullRange=$fullRangeKm estLevel=$estPct cap=$capacity; ${statusInfo.debugSummary}")
            return VehicleRead(reading, null)
        }

        val strategy2Error = "读取原厂续航 DISTANCE_TO_EMPTY_FUEL（0x${Integer.toHexString(PROP_VENDOR_DISTANCE_TO_EMPTY)}）失败：" +
            (rangeRes.error ?: "返回空值或超范围（$rangeKm）")
        lastDebugNotice = null
        lastInfo = capacityInfo
        lastError = "策略1失败：$strategy1Error\n\n" +
            "策略2失败：$strategy2Error\n\n" +
            statusInfo.debugSummary + "\n\n" +
            "现在处于调试阶段。"
        Log.w(TAG, "both strategies failed: strategy1=$strategy1Error; strategy2=$strategy2Error; ${statusInfo.debugSummary}")
        return VehicleRead(null, lastError)
    }

    private data class VehicleStatusDebug(
        val avgLPer100: Float?,
        val avgError: String?,
        val debugSummary: String,
    )

    private data class ParsedAvgFuel(
        val lPer100: Float?,
        val error: String?,
        val rawText: String,
    )

    /**
     * 读取 VENDOR_CANRX_VEHICLE_STATUS（0x2e40002b）的平均油耗字段：
     * - area 3/4: 平均油耗 + 小数位
     * - area 6/7: 长期平均油耗 + 小数位
     * - area 13: 油耗单位
     * 优先用 area3，无效时退回 area6。单位代码沿用原厂猜测：1=km/L、2=L/100km。
     */
    private fun readVehicleStatusDebug(ctx: Context): VehicleStatusDebug {
        val avgRaw = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_AVG_FUEL)
        val avgDigit = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_AVG_DIGIT)
        val termRaw = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_TERM_AVG_FUEL)
        val termDigit = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_TERM_AVG_DIGIT)
        val unit = readVendorArea(ctx, PROP_VENDOR_VEHICLE_STATUS, AREA_STATUS_AVG_UNIT)

        val avgParsed = parseAvgFuel(
            avgRaw.first, avgDigit.first, unit.first, avgRaw.second, "area3 平均油耗"
        )
        val termParsed = parseAvgFuel(
            termRaw.first, termDigit.first, unit.first, termRaw.second, "area6 长期平均油耗"
        )
        val lPer100 = avgParsed.lPer100 ?: termParsed.lPer100
        val source = if (avgParsed.lPer100 != null) "area3 平均油耗" else "area6 长期平均油耗"
        val avgError = if (lPer100 != null) null else {
            "area3：${avgParsed.error ?: "未知原因"}；area6：${termParsed.error ?: "未知原因"}"
        }
        val unitGuess = when (unit.first) {
            1 -> "km/L（猜测 code=1）"
            2 -> "L/100km（猜测 code=2）"
            null -> "未知（读取失败）"
            else -> "未知 code=${unit.first}（按 L/100km 猜测）"
        }
        val unitText = if (unit.first != null) "${unit.first}（$unitGuess）"
            else "读取失败：${unit.second ?: "返回空值"}"
        val avgDigitText = digitText(avgDigit)
        val termDigitText = digitText(termDigit)
        val summary = buildString {
            append("VENDOR_CANRX_VEHICLE_STATUS（0x${Integer.toHexString(PROP_VENDOR_VEHICLE_STATUS)}）调试信息（值为猜测解析）：\n")
            append(" area3 平均油耗原值 = ").append(avgParsed.rawText).append("\n")
            append(" area4 平均油耗小数位 = ").append(avgDigitText).append("\n")
            append(" area6 长期平均油耗原值 = ").append(termParsed.rawText).append("\n")
            append(" area7 长期平均油耗小数位 = ").append(termDigitText).append("\n")
            append(" area13 油耗单位 = ").append(unitText).append("\n")
            append(" 解析平均油耗 = ").append(
                lPer100?.let { String.format(java.util.Locale.US, "%.1f L/100km（来源：%s）", it, source) }
                    ?: "无法解析（${avgError ?: "未知原因"}）"
            )
        }
        return VehicleStatusDebug(lPer100, avgError, summary)
    }

    private fun parseAvgFuel(
        raw: Int?,
        digitRaw: Int?,
        unitRaw: Int?,
        rawError: String?,
        label: String,
    ): ParsedAvgFuel {
        val digit = digitRaw?.takeIf { it in 0..3 } ?: 1
        val divisor = when (digit) {
            0 -> 1f
            1 -> 10f
            2 -> 100f
            3 -> 1000f
            else -> 10f
        }
        val scaled = raw?.let { it / divisor }
        val rawText = if (raw != null && scaled != null) {
            "$raw（按 digit=$digit 换算为 ${String.format(java.util.Locale.US, "%.1f", scaled)}）"
        } else {
            "读取失败：${rawError ?: "返回空值"}"
        }
        var avgLPer100: Float? = null
        var avgError: String? = null
        if (raw == null) {
            avgError = "$label 读取失败：${rawError ?: "返回空值"}"
        } else if (raw <= 0) {
            avgError = "$label 返回非正值：$raw"
        } else if (scaled == null || !scaled.isFinite() || scaled <= 0f) {
            avgError = "$label 换算失败：raw=$raw digit=$digit"
        } else {
            val converted = if (unitRaw == 1) 100f / scaled else scaled
            avgLPer100 = converted.takeIf { it in 1f..80f }
            if (avgLPer100 == null) {
                avgError = "$label 超出合理范围：raw=$raw digit=$digit unit=$unitRaw -> " +
                    String.format(java.util.Locale.US, "%.2f", converted) + " L/100km"
            }
        }
        return ParsedAvgFuel(avgLPer100, avgError, rawText)
    }

    private fun digitText(raw: Pair<Int?, String?>): String {
        val v = raw.first ?: return "读取失败：${raw.second ?: "返回空值"}"
        return if (v in 0..3) "$v（小数位=$v）" else "$v（超出 0~3，按小数位=1 处理）"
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

    private fun hasCarEnergyPermission(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        return ctx.checkSelfPermission(CAR_ENERGY_PERMISSION) == PackageManager.PERMISSION_GRANTED
    }

    private fun readDebugOverride(ctx: Context): FuelReading? {
        val cr = ctx.contentResolver
        val level = Settings.Global.getString(cr, DEBUG_KEY_LEVEL)
            ?.trim()?.toFloatOrNull() ?: return null
        val cap = Settings.Global.getString(cr, DEBUG_KEY_CAPACITY)
            ?.trim()?.toFloatOrNull()?.takeIf { it in 15f..120f }
            ?: FuelRepository.load(ctx).capacityL
        val odo = Settings.Global.getString(cr, DEBUG_KEY_ODOMETER)
            ?.trim()?.toFloatOrNull()?.takeIf { it > 0f }
            ?: FuelRepository.load(ctx).currentOdoKm ?: 0f
        val range = Settings.Global.getString(cr, DEBUG_KEY_RANGE)
            ?.trim()?.toIntOrNull()?.takeIf { it in 0..2500 }
        return FuelReading(
            levelPct = level,
            odometerKm = odo,
            capacityL = cap,
            rangeKm = range,
            timeMs = System.currentTimeMillis(),
        )
    }

    private fun readFloatOrInt(ctx: Context, prop: Int): Float? {
        return CarProps.readFloatProperty(ctx, prop, 0)
            ?: CarProps.readIntProperty(ctx, prop, 0)?.toFloat()
    }

    private data class RangeRead(val value: Int?, val error: String?)

    private fun readVendorRangeDetailed(ctx: Context): RangeRead {
        val vendorRes = CarProps.readIntPropertyDetailed(ctx, PROP_VENDOR_DISTANCE_TO_EMPTY, 0)
        val vendor = vendorRes.value?.toInt()
        if (vendor != null) {
            if (vendor in 0..2500) return RangeRead(vendor, null)
            return RangeRead(null, "原厂续航返回异常值：$vendor（不在 0~2500 km 范围内）")
        }
        val stdRes = CarProps.readFloatPropertyDetailed(ctx, PROP_RANGE_REMAINING, 0)
        val std = stdRes.value
        if (std != null) {
            if (std.isFinite() && std in 0f..2500f) return RangeRead(std.toInt(), null)
            return RangeRead(null, "RANGE_REMAINING 返回异常值：$std（不在 0~2500 km 范围内）")
        }
        val errors = listOfNotNull(
            vendorRes.error?.let { "VENDOR_DISTANCE_TO_EMPTY_FUEL：$it" },
            stdRes.error?.let { "RANGE_REMAINING：$it" },
        ).joinToString("；").ifEmpty { "原厂续航属性返回空值" }
        return RangeRead(null, errors)
    }

    private fun readGlobalOdometer(ctx: Context): Float? {
        val raw = runCatching {
            Settings.Global.getString(
                ctx.contentResolver,
                "com.humaxdigital.automotive.DN8C.maintenance.current_odometer"
            )
        }.getOrNull()
        return raw?.trim()?.toFloatOrNull()?.takeIf { it > 0f }
    }

    /**
     * CAR_ENERGY 在车机 ROM 上是 dangerous 权限，首次使用需要申请一次。
     * 模拟器没有定义该权限，跳过请求，避免反复弹空权限回调。
     */
    /** @return true 表示已发起权限请求，调用方应等待授权回调后再决定是否弹失败原因 */
    fun maybeRequestCarEnergyPermission(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT < 23) return false
        val exists = runCatching {
            activity.packageManager.getPermissionInfo(CAR_ENERGY_PERMISSION, 0)
            true
        }.getOrDefault(false)
        if (!exists) return false
        if (activity.checkSelfPermission(CAR_ENERGY_PERMISSION) == PackageManager.PERMISSION_GRANTED) return false
        return try {
            activity.requestPermissions(arrayOf(CAR_ENERGY_PERMISSION), REQ_CAR_ENERGY)
            true
        } catch (_: Throwable) {
            false
        }
    }
}