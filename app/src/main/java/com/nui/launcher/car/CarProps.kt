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
        Log.i(TAG, "连接结果：${managers.keys}")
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

    private fun rootCause(t: Throwable): String {
        var e = t
        while (e.cause != null && e.cause !== e) e = e.cause!!
        return "${e.javaClass.simpleName}: ${e.message}"
    }
}