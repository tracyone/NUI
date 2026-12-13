package com.nui.launcher.car

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 通过反射访问车机 CarService 的属性接口（Android 9 / SDK 28，Humax BHCN-T3103C）。
 *
 * 两条路都试，先成功的用：
 * A. `android.extension.car.CarEx.createCar(ctx, conn)` → `getCarManager("_cluster"/"cabin"/"hvac")`
 *    —— 这是 ROM 官方写法（CarManagerConnect 内部就是它）。缺点：Car 内部用
 *    `bindServiceAsUser(..., CURRENT_OR_SELF)`，普通第三方应用可能被拒，实测在车上 4 秒内收不到 onServiceConnected。
 * B. 自己 bindService(Intent("android.car.ICar").setPackage("com.android.car"))，拿到 ICar binder，
 *    `ICar.getCarService("property")` 取属性服务 binder，再用反射直接 new 出
 *    `CarPropertyManager` → `CarClusterManager` / `CarCabinManagerEx` / `CarHvacManagerEx`。
 *    —— 完全绕开 Car 的绑定逻辑和扩展管理器分发。
 *
 * 每一步失败的原因都会累加到 [lastError]，UI 直接展示，方便上车定位。
 */
object CarProps {
    private const val TAG = "NUI.CarProps"
    private const val CAR_PACKAGE = "com.android.car"
    private const val CAR_ACTION = "android.car.ICar"
    private const val TIMEOUT_SEC = 3L

    private var ready = false
    private var initFailed = false
    private val managers = HashMap<String, Any?>()
    private val setIntMethods = HashMap<Class<*>, Method?>()
    private val getIntMethods = HashMap<Class<*>, Method?>()
    private val getBoolMethods = HashMap<Class<*>, Method?>()

    /** 最近一次失败原因（含走过的每一步），成功初始化后清空 */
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
        if (!ready && !initFailed) init(ctx)
        managers[service]?.let { return it }
        if (!initFailed) note("拿不到管理器 service=$service")
        return null
    }

    // ---------------- 初始化 ----------------

    private fun init(ctx: Context) {
        notes.clear()
        // A：走 ROM 的 CarEx
        val viaCarEx = runCatching { initViaCarEx(ctx) }.getOrNull()
        if (viaCarEx == null) {
            // B：自己绑 CarService
            val viaSelfBind = runCatching { initViaSelfBind(ctx) }.getOrNull()
            if (viaSelfBind == null) {
                initFailed = true
                lastError = notes.joinToString("｜")
                Log.w(TAG, "初始化失败：$lastError")
                return
            }
        }
        ready = true
        notes.clear()
        lastError = null
    }

    /** 路线 A：CarEx.createCar(ctx, conn) + getCarManager */
    private fun initViaCarEx(ctx: Context): Any? {
        val cls = runCatching { Class.forName("android.extension.car.CarEx") }.getOrNull()
        if (cls == null) {
            note("A 没有 android.extension.car.CarEx")
            return null
        }
        val latch = CountDownLatch(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
            }
        }
        val car = try {
            cls.getMethod("createCar", Context::class.java, ServiceConnection::class.java)
                .invoke(null, ctx.applicationContext, conn)
        } catch (t: Throwable) {
            note("A CarEx.createCar 调用失败：${rootCause(t)}")
            return null
        }
        if (car == null) {
            note("A CarEx.createCar 返回 null")
            return null
        }
        // createCar 只是构造对象，不会绑定服务；必须显式 connect()（CarServiceConnection 也是这么做的）
        try {
            car.javaClass.getMethod("connect").invoke(car)
        } catch (t: Throwable) {
            note("A connect() 调用失败：${rootCause(t)}")
            return null
        }
        if (!latch.await(TIMEOUT_SEC, TimeUnit.SECONDS)) {
            note("A CarEx 连接超时(${TIMEOUT_SEC}s)")
            return null
        }
        val gm = car.javaClass.getMethod("getCarManager", String::class.java)
        for (svc in arrayOf(CLUSTER, CABIN, HVAC)) {
            val m = runCatching { gm.invoke(car, svc) }.getOrNull()
            if (m != null) managers[svc] = m
        }
        if (managers.isEmpty()) {
            note("A CarEx 已连接但所有管理器都为 null")
            return null
        }
        Log.i(TAG, "路线 A 成功：${managers.keys}")
        return car
    }

    /** 路线 B：自己 bindService ... 反射构造 CarPropertyManager + 各管理器 */
    private fun initViaSelfBind(ctx: Context): Any? {
        val latch = CountDownLatch(1)
        var binder: IBinder? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, b: IBinder?) {
                binder = b
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
            }
        }
        val intent = Intent(CAR_ACTION).setPackage(CAR_PACKAGE)
        val bound = try {
            ctx.applicationContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (t: Throwable) {
            note("B bindService 抛异常：${rootCause(t)}")
            return null
        }
        if (!bound) {
            note("B bindService 返回 false（被系统拒绝绑定 $CAR_PACKAGE）")
            return null
        }
        if (!latch.await(TIMEOUT_SEC + 2, TimeUnit.SECONDS) || binder == null) {
            note("B 自建绑定超时(${TIMEOUT_SEC + 2}s)")
            return null
        }

        // ICar.Stub.asInterface(binder) → getCarService("property")
        val icar = try {
            val stub = Class.forName("android.car.ICar\$Stub")
            stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        } catch (t: Throwable) {
            note("B ICar.asInterface 失败：${rootCause(t)}")
            return null
        }
        val propBinder = try {
            icar?.javaClass?.getMethod("getCarService", String::class.java)
                ?.invoke(icar, "property") as? IBinder
        } catch (t: Throwable) {
            note("B getCarService(property) 失败：${rootCause(t)}")
            return null
        }
        if (propBinder == null) {
            note("B getCarService(property) 返回 null")
            return null
        }

        val handler = Handler(Looper.getMainLooper())
        val propMgrCls = Class.forName("android.car.hardware.property.CarPropertyManager")
        val propMgr = try {
            propMgrCls.getConstructor(
                IBinder::class.java, Handler::class.java,
                java.lang.Boolean.TYPE, String::class.java
            ).newInstance(propBinder, handler, false, "NUI")
        } catch (t: Throwable) {
            note("B new CarPropertyManager 失败：${rootCause(t)}")
            return null
        }

        val clusterCls = Class.forName("android.extension.car.CarClusterManager")
        val cabinCls = Class.forName("android.extension.car.CarCabinManagerEx")
        val hvacCls = Class.forName("android.extension.car.CarHvacManagerEx")
        managers[CLUSTER] = runCatching {
            clusterCls.getConstructor(propMgrCls).newInstance(propMgr)
        }.onFailure { note("B new CarClusterManager 失败：${rootCause(it)}") }.getOrNull()
        managers[CABIN] = runCatching {
            cabinCls.getConstructor(
                IBinder::class.java, Context::class.java, propMgrCls, Handler::class.java
            ).newInstance(propBinder, ctx.applicationContext, propMgr, handler)
        }.onFailure { note("B new CarCabinManagerEx 失败：${rootCause(it)}") }.getOrNull()
        managers[HVAC] = runCatching {
            hvacCls.getConstructor(
                IBinder::class.java, Context::class.java, propMgrCls, Handler::class.java
            ).newInstance(propBinder, ctx.applicationContext, propMgr, handler)
        }.onFailure { note("B new CarHvacManagerEx 失败：${rootCause(it)}") }.getOrNull()

        if (managers.isEmpty()) {
            note("B 管理器全部构造失败")
            return null
        }
        Log.i(TAG, "路线 B 成功：${managers.keys}")
        return icar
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