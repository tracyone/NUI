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
                val first = readVehicle(app)
                if (first != null) {
                    result = FuelRepository.observe(app, first)
                    if (result.needsConfirm) {
                        try {
                            Thread.sleep(CONFIRM_DELAY_MS)
                        } catch (_: InterruptedException) {
                            return@execute
                        }
                        val second = readVehicle(app)
                        if (second != null) {
                            result = FuelRepository.observe(app, second)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "采样失败: ${t.javaClass.simpleName}: ${t.message}")
            }
            if (callback != null) {
                main.post { callback(result) }
            }
        }
    }

    /** 读取当前油量/里程/续航；读不到返回 null */
    fun readVehicle(ctx: Context): FuelReading? {
        readDebugOverride(ctx)?.let { reading ->
            Log.i(TAG, "debug inject: level=${reading.levelPct} odo=${reading.odometerKm} cap=${reading.capacityL} range=${reading.rangeKm}")
            return reading
        }
        val level = readFloatOrInt(ctx, PROP_FUEL_LEVEL)?.takeIf { it in 0f..100f } ?: return null
        val capacity = readFloatOrInt(ctx, PROP_INFO_FUEL_CAPACITY)
            ?.takeIf { it in 15f..120f } ?: FuelRepository.DEFAULT_CAPACITY_L
        var odo = readFloatOrInt(ctx, PROP_PERF_ODOMETER)?.takeIf { it > 0f }
        if (odo == null) odo = readGlobalOdometer(ctx)
        val storedOdo = FuelRepository.load(ctx).currentOdoKm
        val range = readVendorRange(ctx)
        val reading = FuelReading(
            levelPct = level,
            odometerKm = odo ?: storedOdo ?: 0f,
            capacityL = capacity,
            rangeKm = range,
            timeMs = System.currentTimeMillis(),
        )
        Log.i(TAG, "vehicle sample: level=$level odo=${reading.odometerKm} cap=$capacity range=$range")
        return reading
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

    private fun readVendorRange(ctx: Context): Int? {
        val vendor = CarProps.readIntProperty(ctx, PROP_VENDOR_DISTANCE_TO_EMPTY, 0)
            ?.takeIf { it in 0..2500 }
        if (vendor != null) return vendor
        return readFloatOrInt(ctx, PROP_RANGE_REMAINING)
            ?.takeIf { it.isFinite() && it in 0f..2500f }?.toInt()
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
    fun maybeRequestCarEnergyPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT < 23) return
        val exists = runCatching {
            activity.packageManager.getPermissionInfo(CAR_ENERGY_PERMISSION, 0)
            true
        }.getOrDefault(false)
        if (!exists) return
        if (activity.checkSelfPermission(CAR_ENERGY_PERMISSION) == PackageManager.PERMISSION_GRANTED) return
        try {
            activity.requestPermissions(arrayOf(CAR_ENERGY_PERMISSION), REQ_CAR_ENERGY)
        } catch (_: Throwable) {
        }
    }
}