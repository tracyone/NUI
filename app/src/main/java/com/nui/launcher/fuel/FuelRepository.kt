package com.nui.launcher.fuel

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

/** 一次油量/续航读数，timeMs 为读取时刻（可由调试注入指定） */
data class FuelReading(
    val levelPct: Float,
    val capacityL: Float,
    val rangeKm: Int? = null,
    val timeMs: Long = System.currentTimeMillis(),
)

/** 一笔自动识别出的加油记录 */
data class RefuelRecord(
    val id: Long,
    val timeMs: Long,
    /** 本次加油量估算（L），由加油前后油量差 × 油箱容量得出 */
    val addedLiters: Float,
    val levelBeforePct: Float,
    val levelAfterPct: Float,
    /** 加油时的累计估算里程（km）：按续航下降差值累计，不是车机真实里程 */
    val totalEstimatedKm: Float,
    val capacityL: Float,
    val rangeKm: Int? = null,
    /** 距上一次加油估算行驶里程（km），首次记录为空 */
    val intervalKm: Float? = null,
    /** 上次加油后到本次加油前消耗的油量估算（L） */
    val intervalLiters: Float? = null,
    /** 本区间平均油耗（L/100km） */
    val intervalLPer100: Float? = null,
)

data class FuelStats(
    val refuelCount: Int = 0,
    val totalDistanceKm: Float = 0f,
    val totalConsumedLiters: Float = 0f,
    val totalAddedLiters: Float = 0f,
    val avgLPer100: Float? = null,
    val latestLPer100: Float? = null,
    /** 上次加油后已行驶估算里程 */
    val sinceLastKm: Float? = null,
    /** 上次加油后估算已消耗油量 */
    val sinceLastLiters: Float? = null,
    val sinceLastLPer100: Float? = null,
)

data class FuelSnapshot(
    val currentLevelPct: Float? = null,
    /** 当前累计估算里程（km），由相邻两次续航差值累加 */
    val currentEstimatedKm: Float? = null,
    val capacityL: Float = FuelRepository.DEFAULT_CAPACITY_L,
    val rangeKm: Int? = null,
    val sampledAt: Long = 0L,
    /** 按时间升序保存的加油记录 */
    val records: List<RefuelRecord> = emptyList(),
    val stats: FuelStats = FuelStats(),
)

data class ObserveResult(
    val action: Action,
    val record: RefuelRecord? = null,
    /** true：检测到疑似加油，调用方稍等片刻再读一次确认 */
    val needsConfirm: Boolean = false,
) {
    enum class Action { IGNORED, BASELINE, UPDATED, PENDING, RECORDED }
}

/**
 * 油耗统计仓库：完全自动，不需要用户记账。
 *
 * 判定思路：
 * - 每次启动/回桌面/挂 P 档读取剩余油量与续航；车机读不到真实里程，
 *   因此用相邻两次续航下降差值累加“估算行驶里程”；
 * - 静置期间油量只会缓慢下降，若某次读数比保存值明显升高（≥5L 或 ≥10%），
 *   先记为待确认；几秒后复读仍维持高位才正式记为一次加油，避免上下坡/油浮子晃动误判；
 * - 加油量 = 油量上升百分比 × 油箱容量（估算，界面标“约”）；
 * - 每笔记录保存累计估算里程；有新记录时，用“上次加油后油量 - 本次加油前油量”算区间耗油，
 *   用两次加油的累计估算里程差算区间里程与平均油耗 L/100km。
 */
object FuelRepository {
    const val DEFAULT_CAPACITY_L = 47f
    /** 原厂续航无法直接换算百分比时，用这个满油续航基准做保守估算；观察到的更高续航会自动抬高基准 */
    const val DEFAULT_FULL_RANGE_KM = 700f

    private const val PREFS = "nui_fuel_stats"
    private const val KEY_RECORDS = "records"
    private const val KEY_LEVEL = "level_pct"
    private const val KEY_DISTANCE = "estimated_distance_km"
    private const val KEY_CAPACITY = "capacity_l"
    private const val KEY_RANGE = "range_km"
    private const val KEY_SAMPLED_AT = "sampled_at"
    private const val KEY_PENDING_LEVEL = "pending_level_pct"
    private const val KEY_PENDING_AT = "pending_at"
    private const val KEY_FULL_RANGE_KM = "full_range_km"

    /** 判定为加油的最小增量：约 5 升，或油量上升 10% */
    private const val REFUEL_MIN_LITERS = 5.0f
    private const val REFUEL_MIN_PCT = 10.0f
    /** 复读确认时允许的油量回落（油浮子稳定过程中的小幅下降） */
    private const val CONFIRM_TOLERANCE_PCT = 2.5f
    /** 小于该里程不计算区间油耗，避免挪车几十米造成离谱数值 */
    private const val MIN_INTERVAL_KM = 5.0f

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 提交一次读数。线程安全（多个启动采样/调试注入串行处理）。
     */
    @Synchronized
    fun observe(ctx: Context, reading: FuelReading): ObserveResult {
        val sp = prefs(ctx)
        val level = reading.levelPct
        if (!level.isFinite() || level < 0f || level > 100f) {
            return ObserveResult(ObserveResult.Action.IGNORED)
        }
        val capacity = reading.capacityL
            .takeIf { it.isFinite() && it in 15f..120f }
            ?: sp.getFloat(KEY_CAPACITY, 0f).takeIf { it in 15f..120f }
            ?: DEFAULT_CAPACITY_L
        val range = reading.rangeKm?.takeIf { it in 1..2500 }
        val time = if (reading.timeMs > 0L) reading.timeMs else System.currentTimeMillis()

        val storedDistance = sp.getFloat(KEY_DISTANCE, 0f).takeIf { it.isFinite() && it >= 0f } ?: 0f
        val lastRange = if (sp.contains(KEY_RANGE)) sp.getInt(KEY_RANGE, 0) else null
        // 续航下降部分视为本段行驶里程；续航升高可能是加油或路况变化，不产生负里程
        val distance = storedDistance + rangeDeltaKm(lastRange, range)

        if (!sp.contains(KEY_LEVEL)) {
            // 第一次读数：只建立基线，不当作加油
            sp.edit()
                .putFloat(KEY_LEVEL, level)
                .putFloat(KEY_DISTANCE, 0f)
                .putFloat(KEY_CAPACITY, capacity)
                .putLong(KEY_SAMPLED_AT, time)
                .apply {
                    if (range != null) putInt(KEY_RANGE, range) else remove(KEY_RANGE)
                    removePending(this)
                }
                .apply()
            return ObserveResult(ObserveResult.Action.BASELINE)
        }

        val lastLevel = sp.getFloat(KEY_LEVEL, 0f)
        val deltaPct = level - lastLevel
        val deltaLiters = deltaPct / 100f * capacity
        val isJump = deltaPct >= REFUEL_MIN_PCT || deltaLiters >= REFUEL_MIN_LITERS

        if (isJump) {
            val hasPending = sp.contains(KEY_PENDING_LEVEL)
            val pendingLevel = sp.getFloat(KEY_PENDING_LEVEL, 0f)
            if (!hasPending) {
                sp.edit()
                    .putFloat(KEY_PENDING_LEVEL, level)
                    .putLong(KEY_PENDING_AT, time)
                    .putFloat(KEY_CAPACITY, capacity)
                    .putFloat(KEY_DISTANCE, distance)
                    .putLong(KEY_SAMPLED_AT, time)
                    .apply()
                return ObserveResult(ObserveResult.Action.PENDING, needsConfirm = true)
            }
            // 复读仍在高位：正式确认一次加油
            if (level >= pendingLevel - CONFIRM_TOLERANCE_PCT) {
                val records = loadRecords(sp).toMutableList()
                val prev = records.lastOrNull()
                var intervalKm: Float? = null
                var intervalLiters: Float? = null
                var intervalAvg: Float? = null
                if (prev != null) {
                    val km = distance - prev.totalEstimatedKm
                    if (km.isFinite() && km >= MIN_INTERVAL_KM) {
                        val used = ((prev.levelAfterPct - lastLevel) / 100f * capacity)
                            .coerceAtLeast(0f)
                        intervalKm = km
                        intervalLiters = used
                        if (used > 0f) intervalAvg = used / km * 100f
                    }
                }
                val added = ((level - lastLevel) / 100f * capacity).coerceAtLeast(0f)
                val record = RefuelRecord(
                    id = time,
                    timeMs = time,
                    addedLiters = added,
                    levelBeforePct = lastLevel,
                    levelAfterPct = level,
                    totalEstimatedKm = distance,
                    capacityL = capacity,
                    rangeKm = range ?: if (sp.contains(KEY_RANGE)) sp.getInt(KEY_RANGE, 0) else null,
                    intervalKm = intervalKm,
                    intervalLiters = intervalLiters,
                    intervalLPer100 = intervalAvg,
                )
                records.add(record)
                sp.edit()
                    .putString(KEY_RECORDS, encodeRecords(records))
                    .putFloat(KEY_LEVEL, level)
                    .putFloat(KEY_DISTANCE, distance)
                    .putFloat(KEY_CAPACITY, capacity)
                    .putLong(KEY_SAMPLED_AT, time)
                    .apply {
                        if (range != null) putInt(KEY_RANGE, range)
                        removePending(this)
                    }
                    .apply()
                return ObserveResult(ObserveResult.Action.RECORDED, record)
            }
            // 相对待确认值明显回落，但仍高于基线：以新读数继续等待下一次确认
            if (deltaPct >= REFUEL_MIN_PCT || deltaLiters >= REFUEL_MIN_LITERS) {
                sp.edit()
                    .putFloat(KEY_PENDING_LEVEL, level)
                    .putLong(KEY_PENDING_AT, time)
                    .putFloat(KEY_CAPACITY, capacity)
                    .putFloat(KEY_DISTANCE, distance)
                    .putLong(KEY_SAMPLED_AT, time)
                    .apply()
                return ObserveResult(ObserveResult.Action.PENDING, needsConfirm = true)
            }
            // 波动回落：按普通读数处理
        }

        // 正常行驶消耗 / 小幅波动：更新稳定基线（下次加油相对最近一次低油量计算更准）
        sp.edit()
            .putFloat(KEY_LEVEL, level)
            .putFloat(KEY_DISTANCE, distance)
            .putFloat(KEY_CAPACITY, capacity)
            .putLong(KEY_SAMPLED_AT, time)
            .apply {
                if (range != null) putInt(KEY_RANGE, range)
                removePending(this)
            }
            .apply()
        return ObserveResult(ObserveResult.Action.UPDATED)
    }

    /** 相邻两次续航的下降量（km）；任一缺失或上升都按 0 处理 */
    private fun rangeDeltaKm(lastRange: Int?, range: Int?): Float {
        if (lastRange == null || range == null) return 0f
        if (lastRange !in 1..2500 || range !in 1..2500) return 0f
        return (lastRange - range).coerceAtLeast(0).toFloat()
    }

    private fun removePending(edit: SharedPreferences.Editor) {
        edit.remove(KEY_PENDING_LEVEL)
        edit.remove(KEY_PENDING_AT)
    }

    @Synchronized
    fun load(ctx: Context): FuelSnapshot {
        val sp = prefs(ctx)
        val records = loadRecords(sp)
        val level = if (sp.contains(KEY_LEVEL)) sp.getFloat(KEY_LEVEL, 0f) else null
        val distance = sp.getFloat(KEY_DISTANCE, 0f).takeIf { it.isFinite() && it >= 0f } ?: 0f
        val capacity = sp.getFloat(KEY_CAPACITY, 0f)
            .takeIf { it in 15f..120f } ?: DEFAULT_CAPACITY_L
        val range = if (sp.contains(KEY_RANGE)) sp.getInt(KEY_RANGE, 0) else null
        val sampledAt = sp.getLong(KEY_SAMPLED_AT, 0L)
        return FuelSnapshot(
            currentLevelPct = level,
            currentEstimatedKm = distance,
            capacityL = capacity,
            rangeKm = range,
            sampledAt = sampledAt,
            records = records,
            stats = computeStats(records, level, distance, capacity),
        )
    }

    @Synchronized
    fun clear(ctx: Context) {
        prefs(ctx).edit().clear().apply()
    }

    /** 当前使用的满油续航基准（用于策略2：原厂续航反推剩余油量百分比） */
    @Synchronized
    fun fullRangeKm(ctx: Context): Float {
        val sp = prefs(ctx)
        return sp.getFloat(KEY_FULL_RANGE_KM, 0f)
            .takeIf { it in DEFAULT_FULL_RANGE_KM..1000f } ?: DEFAULT_FULL_RANGE_KM
    }

    /** 用观察到的续航校准满油续航基准（只升不降，避免半箱油时低估百分比） */
    @Synchronized
    fun calibrateFullRange(ctx: Context, observedRangeKm: Int): Float {
        val sp = prefs(ctx)
        val current = fullRangeKm(ctx)
        val observed = observedRangeKm.toFloat().takeIf { it in 1f..1000f } ?: return current
        val next = max(current, observed).coerceAtMost(1000f)
        if (next > current + 1f) {
            sp.edit().putFloat(KEY_FULL_RANGE_KM, next).apply()
        }
        return next
    }

    private fun computeStats(
        records: List<RefuelRecord>,
        currentLevel: Float?,
        currentDistance: Float?,
        capacity: Float,
    ): FuelStats {
        val intervalRecords = records.filter {
            it.intervalKm != null && it.intervalKm > 0f && it.intervalLiters != null
        }
        var totalKm = 0f
        var totalConsumed = 0f
        for (r in intervalRecords) {
            totalKm += r.intervalKm ?: 0f
            totalConsumed += r.intervalLiters ?: 0f
        }
        val avg = if (totalKm >= MIN_INTERVAL_KM && totalConsumed > 0f) {
            totalConsumed / totalKm * 100f
        } else null
        val latest = records.lastOrNull { it.intervalLPer100 != null }?.intervalLPer100
        val last = records.lastOrNull()
        var sinceKm: Float? = null
        var sinceLiters: Float? = null
        var sinceAvg: Float? = null
        if (last != null && currentLevel != null && currentDistance != null) {
            val km = max(0f, currentDistance - last.totalEstimatedKm)
            sinceKm = km
            val used = ((last.levelAfterPct - currentLevel) / 100f * capacity).coerceAtLeast(0f)
            sinceLiters = used
            if (km >= MIN_INTERVAL_KM && used > 0f) sinceAvg = used / km * 100f
        }
        return FuelStats(
            refuelCount = records.size,
            totalDistanceKm = totalKm,
            totalConsumedLiters = totalConsumed,
            totalAddedLiters = records.sumOf { it.addedLiters.toDouble() }.toFloat(),
            avgLPer100 = avg,
            latestLPer100 = latest,
            sinceLastKm = sinceKm,
            sinceLastLiters = sinceLiters,
            sinceLastLPer100 = sinceAvg,
        )
    }

    private fun loadRecords(sp: SharedPreferences): List<RefuelRecord> {
        val raw = sp.getString(KEY_RECORDS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<RefuelRecord>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val time = o.optLong("time", 0L)
                if (time <= 0L) continue
                val added = o.optDouble("added", 0.0).toFloat()
                val before = o.optDouble("before", 0.0).toFloat()
                val after = o.optDouble("after", 0.0).toFloat()
                val distance = o.optDouble("odo", 0.0).toFloat()
                val cap = o.optDouble("cap", DEFAULT_CAPACITY_L.toDouble()).toFloat()
                out.add(
                    RefuelRecord(
                        id = o.optLong("id", time),
                        timeMs = time,
                        addedLiters = added,
                        levelBeforePct = before,
                        levelAfterPct = after,
                        totalEstimatedKm = distance,
                        capacityL = cap,
                        rangeKm = if (o.has("range") && !o.isNull("range")) o.optInt("range") else null,
                        intervalKm = if (o.has("ikm") && !o.isNull("ikm")) o.optDouble("ikm").toFloat() else null,
                        intervalLiters = if (o.has("ilit") && !o.isNull("ilit")) o.optDouble("ilit").toFloat() else null,
                        intervalLPer100 = if (o.has("iavg") && !o.isNull("iavg")) o.optDouble("iavg").toFloat() else null,
                    )
                )
            }
            out.sortedBy { it.timeMs }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun encodeRecords(records: List<RefuelRecord>): String {
        val arr = JSONArray()
        for (r in records) {
            val o = JSONObject()
            o.put("id", r.id)
            o.put("time", r.timeMs)
            o.put("added", r.addedLiters.toDouble())
            o.put("before", r.levelBeforePct.toDouble())
            o.put("after", r.levelAfterPct.toDouble())
            o.put("odo", r.totalEstimatedKm.toDouble())
            o.put("cap", r.capacityL.toDouble())
            r.rangeKm?.let { o.put("range", it) }
            r.intervalKm?.let { o.put("ikm", it.toDouble()) }
            r.intervalLiters?.let { o.put("ilit", it.toDouble()) }
            r.intervalLPer100?.let { o.put("iavg", it.toDouble()) }
            arr.put(o)
        }
        return arr.toString()
    }
}