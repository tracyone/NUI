package com.nui.launcher.car

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 车机属性访问层（Android 9 / SDK 28，Humax BHCN-T3103C，伊兰特）。**专车专用，只走一条路**：
 *
 * `bindService(Intent("android.car.ICar").setPackage("com.android.car"))` → ICar binder
 * → `ICar.getCarService("property")` → 反射 new `CarPropertyManager`
 * → `CarClusterManager` / `CarCabinManagerEx` / `CarHvacManagerEx`。
 *
 * 不再尝试 ROM 官方的 `CarEx.createCar`：它内部用 `bindServiceAsUser(CURRENT_OR_SELF)` 绑定，
 * 普通第三方 UID 会被拒，实测必然空等 3 秒才失败。这台车只有下面这条能通，
 * 留着它只是白白拖慢冷启动后的第一次车控。
 *
 * 每次失败的原因都记在 [lastError]，UI 直接展示。
 */
object CarProps {
    private const val TAG = "NUI.CarProps"
    private const val CAR_PACKAGE = "com.android.car"
    private const val CAR_ACTION = "android.car.ICar"

    /** 绑定 CarService 的超时：正常 100ms 内回调，2 秒只为兜住系统重启的极端情况 */
    private const val BIND_TIMEOUT_SEC = 2L
    /** 失败后的重连冷却，避免每次点击都白卡一次绑定 */
    private const val RETRY_COOLDOWN_MS = 5_000L

    private var ready = false
    private var attemptAt = 0L
    private val managers = HashMap<String, Any?>()
    private var systemManager: Any? = null
    private val setIntMethods = HashMap<Class<*>, Method?>()
    private val getIntMethods = HashMap<Class<*>, Method?>()
    private val getBoolMethods = HashMap<Class<*>, Method?>()

    /** 最近一次失败原因（含走过的每一步），连上后清空 */
    @Volatile
    var lastError: String? = null
        private set

    private val notes = LinkedHashSet<String>()

    private fun note(msg: String) {
        if (notes.add(msg)) Log.w(TAG, msg)
        lastError = notes.joinToString("｜")
    }

    fun setInt(ctx: Context, service: String, prop: Int, area: Int, value: Int): Boolean {
        val mgr = manager(ctx, service) ?: return false
        return try {
            val m = setIntMethods.getOrPut(mgr.javaClass) {
                runCatching {
                    mgr.javaClass.getMethod(
                        "setIntProperty",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    )
                }.getOrNull()
            } ?: run {
                note("${mgr.javaClass.simpleName} 没有 setIntProperty")
                return false
            }
            m.invoke(mgr, prop, area, value)
            Log.i(TAG, "setInt service=$service prop=$prop area=$area value=$value")
            true
        } catch (t: Throwable) {
            note("setInt 失败 service=$service prop=$prop: ${rootCause(t)}")
            false
        }
    }

    fun getInt(ctx: Context, service: String, prop: Int, area: Int): Int? {
        val mgr = manager(ctx, service) ?: return null
        return try {
            val m = getIntMethods.getOrPut(mgr.javaClass) {
                runCatching {
                    mgr.javaClass.getMethod(
                        "getIntProperty",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    )
                }.getOrNull()
            } ?: return null
            (m.invoke(mgr, prop, area) as? Number)?.toInt()
        } catch (t: Throwable) {
            note("getInt 失败 service=$service prop=$prop: ${rootCause(t)}")
            null
        }
    }

    fun getBool(ctx: Context, service: String, prop: Int, area: Int): Boolean? {
        val mgr = manager(ctx, service) ?: return null
        return try {
            val m = getBoolMethods.getOrPut(mgr.javaClass) {
                runCatching {
                    mgr.javaClass.getMethod(
                        "getBooleanProperty",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    )
                }.getOrNull()
            } ?: return null
            m.invoke(mgr, prop, area) as? Boolean
        } catch (t: Throwable) {
            note("getBool 失败 service=$service prop=$prop: ${rootCause(t)}")
            null
        }
    }

    private fun manager(ctx: Context, service: String): Any? {
        managers[service]?.let { return it }
        ensureConnected(ctx)
        managers[service]?.let { return it }
        if (ready) note("车机没有 $service 管理器")
        return null
    }

    /** 懒连接 + 失败冷却重试；只在首次或掉线后真正干活，常态下是一次 HashMap 命中 */
    @Synchronized
    private fun ensureConnected(ctx: Context) {
        if (ready && managers.isNotEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (attemptAt != 0L && now - attemptAt < RETRY_COOLDOWN_MS) return
        attemptAt = now
        notes.clear()
        connect(ctx.applicationContext)
        if (managers.isEmpty()) {
            lastError = notes.joinToString("｜").ifEmpty { "拿不到车控管理器" }
            Log.w(TAG, "连接失败：$lastError")
        } else {
            ready = true
            lastError = if (notes.isEmpty()) null else notes.joinToString("｜")
            Log.i(TAG, "车控就绪：${managers.keys}")
        }
    }

    private fun connect(ctx: Context) {
        val latch = CountDownLatch(1)
        var binder: IBinder? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, b: IBinder?) {
                binder = b
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // 车机服务重启：清掉旧管理器，下次调用自动重连
                synchronized(this@CarProps) {
                    ready = false
                    managers.clear()
                    systemManager = null
                    attemptAt = 0L
                }
                Log.w(TAG, "CarService 断开，等待重连")
            }
        }
        val bound = try {
            ctx.bindService(Intent(CAR_ACTION).setPackage(CAR_PACKAGE), conn, Context.BIND_AUTO_CREATE)
        } catch (t: Throwable) {
            note("bindService 抛异常：${rootCause(t)}")
            return
        }
        if (!bound) {
            note("bindService 返回 false（被拒绑 $CAR_PACKAGE）")
            return
        }
        if (!latch.await(BIND_TIMEOUT_SEC, TimeUnit.SECONDS) || binder == null) {
            note("绑定 CarService 超时(${BIND_TIMEOUT_SEC}s)")
            runCatching { ctx.unbindService(conn) }
            return
        }

        // ICar.Stub.asInterface(binder) → getCarService("property")
        val icar = try {
            Class.forName("android.car.ICar\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        } catch (t: Throwable) {
            note("ICar.asInterface 失败：${rootCause(t)}")
            return
        }
        val propBinder = try {
            icar?.javaClass?.getMethod("getCarService", String::class.java)
                ?.invoke(icar, "property") as? IBinder
        } catch (t: Throwable) {
            note("getCarService(property) 失败：${rootCause(t)}")
            return
        }
        if (propBinder == null) {
            note("getCarService(property) 返回 null")
            return
        }

        val handler = Handler(Looper.getMainLooper())
        val propMgrCls = Class.forName("android.car.hardware.property.CarPropertyManager")
        val propMgr = runCatching {
            propMgrCls.getConstructor(
                IBinder::class.java, Handler::class.java,
                java.lang.Boolean.TYPE, String::class.java
            ).newInstance(propBinder, handler, false, "NUI")
        }.recoverCatching {
            // 少数固件只有三参构造
            propMgrCls.getConstructor(
                IBinder::class.java, Handler::class.java, java.lang.Boolean.TYPE
            ).newInstance(propBinder, handler, false)
        }.getOrElse {
            note("new CarPropertyManager 失败：${rootCause(it)}")
            return
        }

        // 保留原始 CarPropertyManager：CarSystemManager 等厂商扩展管理器的构造器只接收它
        managers[PROPERTY_MANAGER_KEY] = propMgr

        // 仪表：CarClusterManager 是 CarPropertyManager 的薄封装，构造不出来就直接用 property manager，
        // setIntProperty 走的是同一条 CarService 通道
        runCatching { newCluster(propMgr) }
            .onSuccess { managers[CLUSTER] = it }
            .onFailure {
                note("new CarClusterManager 失败，直连 CarPropertyManager：${rootCause(it)}")
                managers[CLUSTER] = propMgr
            }
        putEx(ctx, CABIN, "android.extension.car.CarCabinManagerEx", propBinder, propMgr, handler)
        putEx(ctx, HVAC, "android.extension.car.CarHvacManagerEx", propBinder, propMgr, handler)
        connectAudioService(ctx, icar, propMgr, handler)
        Log.i(TAG, "连接结果：${managers.keys}")
    }

    /** 音频扩展服务：getCarService("extended_audio") → ICarAudioEx 代理（用于切换当前音源 LAS） */
    private fun connectAudioService(ctx: Context, icar: Any?, propMgr: Any, handler: Handler) {
        val audioBinder = runCatching {
            icar?.javaClass?.getMethod("getCarService", String::class.java)
                ?.invoke(icar, "extended_audio") as? IBinder
        }.getOrNull()
        if (audioBinder == null) {
            note("getCarService(extended_audio) 返回 null")
            return
        }
        runCatching {
            Class.forName("android.extension.car.ICarAudioEx\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, audioBinder)
        }.onSuccess {
            if (it != null) {
                managers[AUDIO] = it
                return
            }
        }.onFailure {
            note("ICarAudioEx.asInterface 失败：${rootCause(it)}")
        }
        // 兜底：直接构造 CarAudioManagerEx（构造失败不影响其它车控管理器）
        putEx(ctx, AUDIO, "android.extension.car.CarAudioManagerEx", audioBinder, propMgr, handler)
    }

    /** 按可赋值性挑 CarClusterManager 的单参构造器（入参类型不一定与 proMgr 的类完全相等） */
    private fun newCluster(propMgr: Any): Any {
        val cls = Class.forName("android.extension.car.CarClusterManager")
        val ctor = cls.constructors.firstOrNull {
            it.parameterCount == 1 && it.parameterTypes[0].isInstance(propMgr)
        } ?: throw NoSuchMethodException("CarClusterManager 没有可用的单参构造器")
        return ctor.newInstance(propMgr)
    }

    /** Cabin / Hvac 扩展管理器：四参（IBinder, Context, CarPropertyManager, Handler），三参作兜底 */
    private fun putEx(
        ctx: Context,
        svc: String,
        clsName: String,
        binder: IBinder,
        propMgr: Any,
        handler: Handler
    ) {
        val cls = try {
            Class.forName(clsName)
        } catch (t: Throwable) {
            note("没有 $clsName：${rootCause(t)}")
            return
        }
        val pmCls = propMgr.javaClass
        runCatching {
            cls.getConstructor(
                IBinder::class.java, Context::class.java, pmCls, Handler::class.java
            ).newInstance(binder, ctx.applicationContext, propMgr, handler)
        }.recoverCatching {
            cls.getConstructor(Context::class.java, pmCls, Handler::class.java)
                .newInstance(ctx.applicationContext, propMgr, handler)
        }.onSuccess {
            managers[svc] = it
        }.onFailure {
            note("new ${cls.simpleName} 失败：${rootCause(it)}")
        }
    }

    private const val CLUSTER = "_cluster"
    private const val CABIN = "cabin"
    private const val HVAC = "hvac"
    private const val AUDIO = "_audio"
    private const val PROPERTY_MANAGER_KEY = "_property"

    /**
     * 切换当前音频通道（LAS）。
     * 原厂 CarAudioServiceEx.setCurrentAudioMode 会执行 selectOutputSource=LAS_* 并更新 audio.current.source；
     * 它不拉起 App、不抢音频焦点，只负责音频路由，调用方需要配合 MyMusic 的 MODE_CHANGE 广播或 CarPlay 自身音频。
     * las=0 时原厂 sourceToString(0)="LAS_UNKNOWN"，对应 selectOutputSource=LAS_UNKNOWN；
     * 原厂无有效主音源时也调用 setCurrentAudioMode(0)，HAL 会释放输出通道，可作为“关闭所有音频源”。
     */
    fun setAudioSource(ctx: Context, las: Int): Boolean {
        val svc = manager(ctx, AUDIO) ?: return false
        return try {
            val method = svc.javaClass.getMethod(
                "setCurrentAudioMode", Int::class.javaPrimitiveType
            )
            method.invoke(svc, las)
            Log.i(TAG, "setAudioSource LAS=$las")
            true
        } catch (t: Throwable) {
            note("setAudioSource($las) 失败：${rootCause(t)}")
            false
        }
    }

    /** 当前音频通道 LAS（调试/验证用）；失败返回 null */
    fun getAudioSource(ctx: Context): Int? {
        val svc = manager(ctx, AUDIO) ?: return null
        return try {
            (svc.javaClass.getMethod("getCurrentAudioMode").invoke(svc) as? Number)?.toInt()
        } catch (t: Throwable) {
            note("getAudioSource 失败：${rootCause(t)}")
            null
        }
    }

    /**
     * 调用原厂 CarAudioManagerEx.setAudioMute(muteId, mode, showflags)。
     * 原厂 Power 键关闭音频就是 muteId=1(AUDIO_MUTE_ID_AV)、mode=1、showflags=0，
     * 会标记 AV/媒体路径静音并执行 AudioSystem.setMasterMute(true)，不改当前音频源。
     */
    fun setAudioMute(ctx: Context, muteId: Int, mode: Int, showflags: Int = 0): Boolean {
        val svc = manager(ctx, AUDIO) ?: return false
        return try {
            val method = svc.javaClass.getMethod(
                "setAudioMute",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            method.invoke(svc, muteId, mode, showflags)
            Log.i(TAG, "setAudioMute id=$muteId mode=$mode showflags=$showflags")
            true
        } catch (t: Throwable) {
            note("setAudioMute($muteId,$mode,$showflags) 失败：${rootCause(t)}")
            false
        }
    }

    /** 读取原厂静音位状态；失败返回 null */
    fun getAudioMuteStatus(ctx: Context, muteId: Int): Boolean? {
        val svc = manager(ctx, AUDIO) ?: return null
        return try {
            svc.javaClass.getMethod("getAudioMuteStatus", Int::class.javaPrimitiveType)
                .invoke(svc, muteId) as? Boolean
        } catch (t: Throwable) {
            note("getAudioMuteStatus($muteId) 失败：${rootCause(t)}")
            null
        }
    }

    /** 给 USB 断电再上电一次（CarPlay 连接前自动重枚举用），成功返回 true */
    @Synchronized
    fun cycleUsbPower(ctx: Context): Boolean {
        return try {
            val mgr = getSystemManager(ctx) ?: return false
            val method = Class.forName("android.extension.car.CarSystemManager")
                .getMethod("requestUSBPowerOnOff", Int::class.javaPrimitiveType)
            if (invokeUsbPower(method, mgr, 0) != "OK") return false
            Thread.sleep(800)
            var on = invokeUsbPower(method, mgr, 1)
            if (on != "OK") {
                Thread.sleep(500)
                on = invokeUsbPower(method, mgr, 1)
            }
            on == "OK"
        } catch (t: Throwable) {
            Log.w(TAG, "USB 断电重连失败：${rootCause(t)}")
            false
        }
    }

    /** 懒创建 CarSystemManager：系统类里所有系统级接口（PIN/SN/USB 电源等）共用同一个实例 */
    @Synchronized
    private fun getSystemManager(ctx: Context): Any? {
        systemManager?.let { return it }
        val pm = propertyManager(ctx) ?: return null
        val cls = Class.forName("android.extension.car.CarSystemManager")
        val ctor = cls.constructors.firstOrNull {
            it.parameterCount == 1 && it.parameterTypes[0].isInstance(pm)
        } ?: run {
            note("CarSystemManager 没有接收 CarPropertyManager 的构造器")
            return null
        }
        return ctor.newInstance(pm).also { systemManager = it }
    }

    /** 读取二级工程模式 PIN 码（VENDOR_SYSTEM_PINCODE，String） */
    fun getSystemPinCode(ctx: Context): String = readSystemString(ctx, "getSystemPINCode")

    /** 读取系统 SN（VENDOR_SYSTEM_SERIALNUM，String） */
    fun getSystemSerialNumber(ctx: Context): String = readSystemString(ctx, "getSystemSN")

    private fun readSystemString(ctx: Context, methodName: String): String {
        return try {
            val mgr = getSystemManager(ctx) ?: return "不可用（${lastError ?: "未知"}）"
            val raw = mgr.javaClass.getMethod(methodName).invoke(mgr)
            val text = (raw as? String)?.trim().orEmpty()
            if (text.isEmpty()) "未读取到" else text
        } catch (t: Throwable) {
            note("$methodName 失败：${rootCause(t)}")
            "读取失败：${rootCause(t)}"
        }
    }

    private fun propertyManager(ctx: Context): Any? {
        if (managers[PROPERTY_MANAGER_KEY] == null) ensureConnected(ctx)
        return managers[PROPERTY_MANAGER_KEY]
    }

    /** 供同模块其它车控监听器复用同一个 CarPropertyManager 连接 */
    internal fun propertyManagerFor(ctx: Context): Any? = propertyManager(ctx)

    private fun invokeUsbPower(method: Method, mgr: Any, value: Int): String {
        return try {
            method.invoke(mgr, value)
            "OK"
        } catch (t: Throwable) {
            "FAIL ${rootCause(t)}"
        }
    }

    // ==================== 锁车自动关窗 ====================

    private const val PREFS_AUTO_CLOSE = "nui_car_auto"
    private const val KEY_AUTO_CLOSE_WINDOWS = "auto_close_windows"
    private const val KEY_SUMMER_MODE_ARMED = "summer_mode_armed"
    private const val KEY_SUMMER_STEPS = "summer_mode_steps"
    private const val KEY_SUMMER_HOLD_MS = "summer_mode_hold_ms"
    private const val KEY_SUMMER_GAP_MS = "summer_mode_gap_ms"
    private const val AUTO_CLOSE_DEBOUNCE_MS = 15_000L

    /** 夏天模式手动下降次数默认值 / 允许范围（纯数字，可在桌面设置-汽车控制里调整） */
    const val DEFAULT_SUMMER_STEPS = 2
    const val MIN_SUMMER_STEPS = 1
    const val MAX_SUMMER_STEPS = 10
    /** 每次发 MANUAL_DOWN(1) 到发 NO_ACTION(0) 之间的延时（毫秒） */
    const val DEFAULT_SUMMER_HOLD_MS = 200
    const val MIN_SUMMER_HOLD_MS = 50
    const val MAX_SUMMER_HOLD_MS = 3_000
    /** 两次下降之间的间隔（发 0 后到下一次发 1 前，毫秒） */
    const val DEFAULT_SUMMER_GAP_MS = 200
    const val MIN_SUMMER_GAP_MS = 50
    const val MAX_SUMMER_GAP_MS = 3_000

    /*
     * 原厂车窗命令（VENDOR_CANTX_WINDOW_OPEN, 591411201）：
     *   0 = 无动作（手动命令下相当于复位/停止请求）
     *   1 = 手动下降（单次点动/固定步进）
     *   2 = 手动上升
     *   3 = 开启到 1~30%（25% 预置）
     *   4 = 开启到 31~99%（50% 预置）
     *   5 = 全开
     *   6 = 关闭
     * 车窗状态（VENDOR_CANRX_WINDOW_DETAIL_OPEN_STATUS, 591409176）：
     *   0 = 关闭，1 = 1~30%，2 = 31~99%，3 = 全开，其它为无效。
     * 夏天模式要留比 25% 更小的缝：先关闭，再按设置的次数循环执行 MANUAL_DOWN，
     * 每次发 1 后保持 holdMs 再发 0，两次之间等待 gapMs。
     */
    private const val WINDOW_CMD_MANUAL_DOWN = 1
    private const val WINDOW_CMD_NO_ACTION = 0
    private const val WINDOW_CMD_CLOSE = 6
    private const val WINDOW_STATE_CLOSED = 0
    private const val WINDOW_STATE_1_TO_30 = 1
    private const val SUMMER_CLOSE_TIMEOUT_MS = 12_000L
    private const val SUMMER_OPEN_TIMEOUT_MS = 12_000L
    private const val SUMMER_POLL_MS = 300L
    private const val SUMMER_STABLE_MS = 1_200L

    private const val PROP_MIRROR_FOLD_STATUS = 557854742
    private const val PROP_ENGINE_STATUS = 557846530
    private const val PROP_ISG_STATUS_1 = 557846531
    private const val PROP_ISG_STATUS_2 = 557846532
    private const val PROP_IGNITION_STATE = 289408009
    private const val PROP_SUNROOF_APPLIED = 557854758
    private const val PROP_SUNROOF_GLASS_STATUS = 557854754
    private const val PROP_SUNROOF_BLIND_STATUS = 557854755
    private const val PROP_WINDOW_DETAIL_OPEN_STATUS = 591409176
    private const val PROP_WINDOW_AUTO_CLOSE = 591411201
    private const val PROP_SUNROOF_GLASS_CLOSE = 557856773
    private const val PROP_SUNROOF_BLIND_CLOSE = 557856774
    private val WINDOW_AREAS = intArrayOf(16, 64, 256, 1024)

    private val autoCloseExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "NUI.AutoCloseWindows").apply { isDaemon = true }
    }

    @Volatile private var autoLastMirror: Int? = null
    /** 后视镜展开基线：运行状态下的后视镜值，熄火后从该值变为其他值即触发关窗 */
    @Volatile private var autoMirrorUnfolded: Int? = null
    @Volatile private var autoLastTriggerAt = 0L
    @Volatile private var autoClosing = false
    @Volatile private var autoCloseStarted = false
    private var autoCloseListener: Any? = null

    fun isAutoCloseWindowsEnabled(ctx: Context): Boolean {
        return ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CLOSE_WINDOWS, true)
    }

    fun setAutoCloseWindowsEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_CLOSE_WINDOWS, enabled).apply()
    }

    /** 夏天模式是否已使能（一次性，锁车执行一次后自动清除） */
    fun isSummerModeArmed(ctx: Context): Boolean {
        return ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE)
            .getBoolean(KEY_SUMMER_MODE_ARMED, false)
    }

    /** 夏天模式手动下降次数，范围钳制在 MIN~MAX */
    fun summerSteps(ctx: Context): Int {
        return ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE)
            .getInt(KEY_SUMMER_STEPS, DEFAULT_SUMMER_STEPS)
            .coerceIn(MIN_SUMMER_STEPS, MAX_SUMMER_STEPS)
    }

    /** 保存夏天模式手动下降次数，返回实际保存值 */
    fun setSummerSteps(ctx: Context, steps: Int): Int {
        val clamped = steps.coerceIn(MIN_SUMMER_STEPS, MAX_SUMMER_STEPS)
        ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_SUMMER_STEPS, clamped).apply()
        Log.i(TAG, "summerMode: steps=$clamped")
        return clamped
    }

    /** 1 到 0 之间的延时（毫秒），范围钳制在 MIN~MAX */
    fun summerHoldMs(ctx: Context): Int {
        return ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE)
            .getInt(KEY_SUMMER_HOLD_MS, DEFAULT_SUMMER_HOLD_MS)
            .coerceIn(MIN_SUMMER_HOLD_MS, MAX_SUMMER_HOLD_MS)
    }

    /** 保存 1 到 0 之间的延时（毫秒），返回实际保存值 */
    fun setSummerHoldMs(ctx: Context, ms: Int): Int {
        val clamped = ms.coerceIn(MIN_SUMMER_HOLD_MS, MAX_SUMMER_HOLD_MS)
        ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_SUMMER_HOLD_MS, clamped).apply()
        Log.i(TAG, "summerMode: holdMs=$clamped")
        return clamped
    }

    /** 两次下降之间的间隔（毫秒），范围钳制在 MIN~MAX */
    fun summerGapMs(ctx: Context): Int {
        return ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE)
            .getInt(KEY_SUMMER_GAP_MS, DEFAULT_SUMMER_GAP_MS)
            .coerceIn(MIN_SUMMER_GAP_MS, MAX_SUMMER_GAP_MS)
    }

    /** 保存两次下降之间的间隔（毫秒），返回实际保存值 */
    fun setSummerGapMs(ctx: Context, ms: Int): Int {
        val clamped = ms.coerceIn(MIN_SUMMER_GAP_MS, MAX_SUMMER_GAP_MS)
        ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_SUMMER_GAP_MS, clamped).apply()
        Log.i(TAG, "summerMode: gapMs=$clamped")
        return clamped
    }

    /** 语音“打开夏天模式”：只记录一次待执行状态，并在后台确保锁车监听已启动 */
    fun armSummerMode(ctx: Context) {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SUMMER_MODE_ARMED, true).apply()
        Log.i(TAG, "summerMode: armed (next lock only)")
        Thread({
            if (!startAutoCloseWatcher(app)) Log.w(TAG, "summerMode: 启动锁车监听失败，稍后启动桌面时会重试")
        }, "NUI.SummerModeArm").apply { isDaemon = true }.start()
    }

    private fun setSummerModeArmed(ctx: Context, armed: Boolean) {
        ctx.getSharedPreferences(PREFS_AUTO_CLOSE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SUMMER_MODE_ARMED, armed).apply()
    }

    private fun isEngineRunning(eng: Int?, isg1: Int?, isg2: Int?): Boolean {
        return eng == 1 || eng == 3 || isg1 == 1 || isg1 == 2 || isg1 == 7 || isg2 == 2
    }

    /** 自动关窗专用静默读取：属性不可用/权限不足只返回 null，不污染 lastError */
    private fun autoInt(ctx: Context, prop: Int, area: Int): Int? {
        return try {
            val pm = propertyManager(ctx) ?: return null
            val m = pm.javaClass.getMethod(
                "getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            )
            (m.invoke(pm, prop, area) as? Number)?.toInt()
        } catch (_: Throwable) {
            null
        }
    }

    private fun isVehicleRunning(ctx: Context): Boolean {
        val ign = autoInt(ctx, PROP_IGNITION_STATE, 0)
        val eng = autoInt(ctx, PROP_ENGINE_STATUS, 0)
        val isg1 = autoInt(ctx, PROP_ISG_STATUS_1, 0)
        val isg2 = autoInt(ctx, PROP_ISG_STATUS_2, 0)
        return ign == 4 || ign == 5 || isEngineRunning(eng, isg1, isg2)
    }

    /** 启动时记录后视镜基线，仅在车辆运行状态（后视镜处于展开位）时建立 */
    private fun seedAutoCloseState(ctx: Context) {
        try {
            val mirror = autoInt(ctx, PROP_MIRROR_FOLD_STATUS, 0)
            autoLastMirror = mirror
            if (mirror != null && isVehicleRunning(ctx)) {
                autoMirrorUnfolded = mirror
            }
        } catch (t: Throwable) {
            Log.w(TAG, "seedAutoCloseState 失败：${rootCause(t)}")
        }
    }

    private fun handleAutoClosePropertyEvent(ctx: Context, prop: Int, status: Int, value: Any?) {
        if (status != 0) return
        when (prop) {
            PROP_MIRROR_FOLD_STATUS -> {
                val mirror = (value as? Number)?.toInt() ?: return
                val prev = autoLastMirror
                autoLastMirror = mirror
                val base = autoMirrorUnfolded
                if (base == null) {
                    // 首次收到时异步确认车辆是否在运行，运行中的镜子值作为展开基线
                    autoCloseExecutor.execute {
                        if (isVehicleRunning(ctx)) autoMirrorUnfolded = mirror
                    }
                } else if (prev == base && mirror != base) {
                    requestAutoClose(ctx)
                }
            }
            PROP_ENGINE_STATUS, PROP_ISG_STATUS_1, PROP_ISG_STATUS_2 -> {
                // 车辆运行起来时，后视镜一定处于展开位，用它刷新基线
                val v = (value as? Number)?.toInt() ?: return
                val running = when (prop) {
                    PROP_ENGINE_STATUS -> v == 1 || v == 3
                    PROP_ISG_STATUS_1 -> v == 1 || v == 2 || v == 7
                    else -> v == 2
                }
                if (running) {
                    autoLastMirror?.let { autoMirrorUnfolded = it }
                }
            }
        }
    }

    /** 后视镜折叠且已熄火时关窗；15 秒防抖，避免重复下发 */
    @Synchronized
    private fun requestAutoClose(ctx: Context) {
        val app = ctx.applicationContext
        // 夏天模式是用户单独使能的一次性动作，不依赖“锁车自动关窗”开关
        if (!isAutoCloseWindowsEnabled(app) && !isSummerModeArmed(app)) return
        val now = SystemClock.elapsedRealtime()
        if (autoClosing || (autoLastTriggerAt != 0L && now - autoLastTriggerAt < AUTO_CLOSE_DEBOUNCE_MS)) return
        autoLastTriggerAt = now
        autoClosing = true
        autoCloseExecutor.execute {
            try {
                performAutoClose(app)
            } catch (t: Throwable) {
                Log.w(TAG, "autoClose: 执行失败 ${rootCause(t)}")
            } finally {
                autoClosing = false
            }
        }
    }

    private fun performAutoClose(ctx: Context) {
        if (isVehicleRunning(ctx)) {
            // 运行中手动折叠不算锁车；同时把当前后视镜值刷成展开基线，修正启动顺序/残留状态
            autoMirrorUnfolded = autoLastMirror
            return
        }

        val summerMode = isSummerModeArmed(ctx)
        val autoCloseEnabled = isAutoCloseWindowsEnabled(ctx)
        val applied = autoInt(ctx, PROP_SUNROOF_APPLIED, 0)
        val glass = autoInt(ctx, PROP_SUNROOF_GLASS_STATUS, 0)
        val blind = autoInt(ctx, PROP_SUNROOF_BLIND_STATUS, 0)

        var acted = false
        if (summerMode) {
            performSummerWindows(ctx)
            acted = true
        } else {
            val stateVals = WINDOW_AREAS.map { autoInt(ctx, PROP_WINDOW_DETAIL_OPEN_STATUS, it) }
            for ((idx, area) in WINDOW_AREAS.withIndex()) {
                if (stateVals[idx] != 0) {
                    setInt(ctx, CABIN, PROP_WINDOW_AUTO_CLOSE, area, WINDOW_CMD_CLOSE)
                    acted = true
                }
            }
        }
        // 夏天模式只改四窗目标位置；天窗/遮阳帘仍沿用原来的锁车关闭逻辑（仅当自动关窗开启时）
        if (!summerMode || autoCloseEnabled) {
            if (applied == 1) {
                if (glass != 3) {
                    setInt(ctx, CABIN, PROP_SUNROOF_GLASS_CLOSE, 0, 2)
                    acted = true
                }
                if (blind != 3) {
                    setInt(ctx, CABIN, PROP_SUNROOF_BLIND_CLOSE, 0, 2)
                    acted = true
                }
            }
        }
        if (acted) Log.i(TAG, "autoClose: 已下发关窗/天窗关闭命令")
    }

    /** 调试用：立即执行一次当前参数的夏天模式动作（不需要锁车/语音，不消耗待执行标记，车辆运行中也可测）。 */
    fun testSummerWindows(ctx: Context) {
        val app = ctx.applicationContext
        autoCloseExecutor.execute {
            performSummerWindows(app, allowWhileRunning = true, consumeArmed = false)
        }
    }

    /**
     * 夏天模式：锁车时四窗先全关，再按设置次数循环执行 MANUAL_DOWN：
     * 每次发 1 后等待 holdMs 再发 0，两次下降之间等待 gapMs。
     * 执行一次后清除使能，下次锁车不再生效。
     */
    private fun performSummerWindows(
        ctx: Context,
        allowWhileRunning: Boolean = false,
        consumeArmed: Boolean = true,
    ) {
        try {
            val initial = WINDOW_AREAS.map { autoInt(ctx, PROP_WINDOW_DETAIL_OPEN_STATUS, it) }
            val toClose = WINDOW_AREAS.filterIndexed { idx, _ -> initial[idx] != WINDOW_STATE_CLOSED }
            val steps = summerSteps(ctx)
            val holdMs = summerHoldMs(ctx)
            val gapMs = summerGapMs(ctx)
            Log.i(
                TAG,
                "summerMode: start states=$initial, closeAreas=$toClose, " +
                    "steps=$steps, holdMs=$holdMs, gapMs=$gapMs test=${!consumeArmed}"
            )
            if (toClose.isNotEmpty()) {
                for (area in toClose) {
                    setInt(ctx, CABIN, PROP_WINDOW_AUTO_CLOSE, area, WINDOW_CMD_CLOSE)
                }
                val closed = waitWindowStates(
                    ctx, toClose, SUMMER_CLOSE_TIMEOUT_MS, 300L, allowWhileRunning
                ) { it == WINDOW_STATE_CLOSED }
                if (!closed) {
                    Log.w(TAG, "summerMode: 关到底超时，放弃下降 states=${readWindowStates(ctx)}")
                    return
                }
            }
            if (!allowWhileRunning && isVehicleRunning(ctx)) {
                Log.i(TAG, "summerMode: 车辆启动，中止下降")
                return
            }
            for (i in 0 until steps) {
                if (!allowWhileRunning && isVehicleRunning(ctx)) {
                    Log.i(TAG, "summerMode: 车辆启动，中止下降")
                    return
                }
                for (area in WINDOW_AREAS) {
                    setInt(ctx, CABIN, PROP_WINDOW_AUTO_CLOSE, area, WINDOW_CMD_MANUAL_DOWN)
                }
                try {
                    Thread.sleep(holdMs.toLong())
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                } finally {
                    for (area in WINDOW_AREAS) {
                        setInt(ctx, CABIN, PROP_WINDOW_AUTO_CLOSE, area, WINDOW_CMD_NO_ACTION)
                    }
                }
                Log.i(TAG, "summerMode: manual down ${i + 1}/$steps, holdMs=$holdMs")
                if (i < steps - 1) {
                    try {
                        Thread.sleep(gapMs.toLong())
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
            val reached = waitWindowStates(
                ctx, WINDOW_AREAS.toList(), SUMMER_OPEN_TIMEOUT_MS, SUMMER_STABLE_MS, allowWhileRunning
            ) { it != null && it != WINDOW_STATE_CLOSED }
            Log.i(TAG, "summerMode: final states=${readWindowStates(ctx)}, reachedGap=$reached")
        } catch (t: Throwable) {
            Log.w(TAG, "summerMode: 执行失败 ${rootCause(t)}")
        } finally {
            if (consumeArmed) {
                setSummerModeArmed(ctx, false)
                Log.i(TAG, "summerMode: consumed")
            } else {
                Log.i(TAG, "summerMode: test done (armed unchanged)")
            }
        }
    }

    private fun readWindowStates(ctx: Context): List<Int?> =
        WINDOW_AREAS.map { autoInt(ctx, PROP_WINDOW_DETAIL_OPEN_STATUS, it) }

    private fun waitWindowStates(
        ctx: Context,
        areas: List<Int>,
        timeoutMs: Long,
        stableMs: Long,
        allowWhileRunning: Boolean = false,
        match: (Int?) -> Boolean,
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var stableSince = 0L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!allowWhileRunning && isVehicleRunning(ctx)) {
                Log.i(TAG, "summerMode: 车辆启动，中止等待")
                return false
            }
            val states = areas.map { autoInt(ctx, PROP_WINDOW_DETAIL_OPEN_STATUS, it) }
            val now = SystemClock.elapsedRealtime()
            if (states.all(match)) {
                if (stableSince == 0L) stableSince = now
                if (now - stableSince >= stableMs) return true
            } else {
                stableSince = 0L
            }
            try {
                Thread.sleep(SUMMER_POLL_MS)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    /** 启动锁车自动关窗监听（幂等）。成功返回 true；车机服务未就绪返回 false，由调用方稍后重试。 */
    fun startAutoCloseWatcher(ctx: Context): Boolean {
        return synchronized(this) {
            if (autoCloseStarted) return true
            val pm = propertyManager(ctx) ?: return false
            try {
                seedAutoCloseState(ctx)
                val listenerCls = Class.forName(
                    "android.car.hardware.property.CarPropertyManager\$CarPropertyEventListener",
                    true,
                    pm.javaClass.classLoader
                )
                val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
                    when (method.name) {
                        "onChangeEvent" -> {
                            handleAutoCloseEvent(ctx, args?.getOrNull(0))
                            null
                        }
                        "onErrorEvent" -> {
                            Log.w(TAG, "autoClose: 属性监听错误 prop=${args?.getOrNull(0)} err=${args?.getOrNull(1)}")
                            null
                        }
                        "toString" -> "NuiAutoCloseListener"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.getOrNull(0)
                        else -> null
                    }
                }
                val listener = Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls), handler)
                val register = pm.javaClass.getMethod(
                    "registerListener",
                    listenerCls,
                    Int::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType
                )
                for (id in listOf(
                    PROP_MIRROR_FOLD_STATUS, PROP_ENGINE_STATUS,
                    PROP_ISG_STATUS_1, PROP_ISG_STATUS_2
                )) {
                    register.invoke(pm, listener, id, 0f)
                }
                autoCloseListener = listener
                autoCloseStarted = true
                true
            } catch (t: Throwable) {
                Log.w(TAG, "启动锁车自动关窗监听失败：${rootCause(t)}")
                false
            }
        }
    }

    private fun handleAutoCloseEvent(ctx: Context, rawValue: Any?) {
        try {
            if (rawValue == null) return
            val prop = rawValue.javaClass.getMethod("getPropertyId").invoke(rawValue) as Int
            val status = rawValue.javaClass.getMethod("getStatus").invoke(rawValue) as Int
            val value = rawValue.javaClass.getMethod("getValue").invoke(rawValue)
            handleAutoClosePropertyEvent(ctx, prop, status, value)
        } catch (t: Throwable) {
            Log.w(TAG, "autoClose: 事件解析失败 ${rootCause(t)}")
        }
    }

    /** 车机属性单次读取结果（带失败原因，供油耗页等无 adb 场景直接在 UI 展示） */
    data class PropReadResult(val value: Float?, val error: String?)

    /** 静默读取 float 车机属性（油量/油箱容量/里程等标准属性）：失败只返回 null，不污染 lastError */
    fun readFloatProperty(ctx: Context, prop: Int, area: Int): Float? = readFloatPropertyDetailed(ctx, prop, area).value

    /** 读取 float 车机属性并保留具体失败原因 */
    fun readFloatPropertyDetailed(ctx: Context, prop: Int, area: Int): PropReadResult {
        return try {
            val pm = propertyManager(ctx) ?: return PropReadResult(null, "车机属性服务未连接：${lastError ?: "未知原因"}")
            val m = pm.javaClass.getMethod(
                "getFloatProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            )
            val raw = m.invoke(pm, prop, area)
            val v = (raw as? Number)?.toFloat()
            when {
                v == null -> PropReadResult(null, "属性 0x${Integer.toHexString(prop)} 返回空值")
                !v.isFinite() -> PropReadResult(null, "属性 0x${Integer.toHexString(prop)} 返回非法值：$v")
                else -> PropReadResult(v, null)
            }
        } catch (t: Throwable) {
            PropReadResult(null, "getFloatProperty(0x${Integer.toHexString(prop)}) 失败：${rootCause(t)}")
        }
    }

    /** 静默读取 int 车机属性（续航/油量兜底等）：失败只返回 null，不污染 lastError */
    fun readIntProperty(ctx: Context, prop: Int, area: Int): Int? = readIntPropertyDetailed(ctx, prop, area).value?.toInt()

    /** 读取 int 车机属性并保留具体失败原因 */
    fun readIntPropertyDetailed(ctx: Context, prop: Int, area: Int): PropReadResult {
        return try {
            val pm = propertyManager(ctx) ?: return PropReadResult(null, "车机属性服务未连接：${lastError ?: "未知原因"}")
            val m = pm.javaClass.getMethod(
                "getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            )
            val raw = m.invoke(pm, prop, area)
            val v = (raw as? Number)?.toFloat()
            if (v == null) PropReadResult(null, "属性 0x${Integer.toHexString(prop)} 返回空值")
            else PropReadResult(v, null)
        } catch (t: Throwable) {
            PropReadResult(null, "getIntProperty(0x${Integer.toHexString(prop)}) 失败：${rootCause(t)}")
        }
    }

    /** 查询当前调用方可见的 CarProperty 配置 ID 列表（受权限过滤）；失败返回 null */
    fun propertyIds(ctx: Context): List<Int>? {
        return try {
            val pm = propertyManager(ctx) ?: return null
            val rawList = pm.javaClass.getMethod("getPropertyList").invoke(pm) as? List<*> ?: return null
            rawList.mapNotNull { cfg ->
                if (cfg == null) null
                else (cfg.javaClass.getMethod("getPropertyId").invoke(cfg) as? Number)?.toInt()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun rootCause(t: Throwable): String {
        var e = t
        while (e.cause != null && e.cause !== e) e = e.cause!!
        return "${e.javaClass.simpleName}: ${e.message}"
    }
}
