package com.nui.launcher.car

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

/**
 * 原车昼夜（深/浅色）模式。
 *
 * 本车机没有把 CAN 昼夜状态可靠同步到 Android 的 Configuration.uiMode，
 * 因此直接读 VHAL 属性：
 * - 厂商属性 VENDOR_CANRX_NIGHT_MODE = 557862913（原车 CANRX 昼夜，优先）
 * - 标准属性 NIGHT_MODE = 287310855（兜底；需要 CAR_EXTERIOR_ENVIRONMENT 权限）
 *
 * 值：true=夜间/深色，false=日间/浅色。属性变化通过 CarPropertyManager 监听。
 */
object CarNightMode {
    private const val TAG = "CarNightMode"

    private const val PROP_VENDOR_NIGHT_MODE = 557862913
    private const val PROP_NIGHT_MODE = 287310855

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var started = false
    @Volatile private var night: Boolean? = null
    @Volatile private var activeProp: Int = 0

    private var listenerObj: Any? = null
    private var listenerOwner: Any? = null
    private var listener: ((Boolean) -> Unit)? = null

    /** 当前读取到的车机昼夜状态；尚未连上/无车机服务时为 null，由调用方回退系统 Configuration */
    fun isNight(): Boolean? = night

    /** 注册变化回调（主线程回调），owner 用于防止旧 Activity 覆盖新 Activity 的回调 */
    @Synchronized
    fun setListener(owner: Any, cb: ((Boolean) -> Unit)?) {
        if (cb == null) {
            if (listenerOwner === owner) {
                listenerOwner = null
                listener = null
            }
        } else {
            listenerOwner = owner
            listener = cb
        }
    }

    /**
     * 连接车机服务、读取当前值并注册属性监听。
     * 可在后台线程重试调用；成功返回 true。不会在主线程阻塞等待。
     */
    @Synchronized
    fun start(ctx: Context): Boolean {
        if (started) return true
        val app = ctx.applicationContext
        val pm = CarProps.propertyManagerFor(app) ?: return false
        return try {
            val vendor = readBool(pm, PROP_VENDOR_NIGHT_MODE)
            val standard = readBool(pm, PROP_NIGHT_MODE)
            Log.i(TAG, "初始值 vendor=$vendor standard=$standard")

            val initial: Boolean = vendor ?: standard ?: run {
                Log.w(TAG, "车机未暴露夜间模式属性")
                return false
            }
            val candidate = if (vendor != null) PROP_VENDOR_NIGHT_MODE else PROP_NIGHT_MODE
            val l = buildListener(pm) ?: return false
            if (!register(pm, l, candidate)) {
                // 厂商属性读得到但注册失败时，退回标准 NIGHT_MODE 再试一次
                val fallback = if (candidate == PROP_VENDOR_NIGHT_MODE) PROP_NIGHT_MODE else PROP_VENDOR_NIGHT_MODE
                if (!register(pm, l, fallback)) {
                    Log.w(TAG, "注册夜间模式监听失败 prop=$candidate")
                    return false
                }
                activeProp = fallback
            } else {
                activeProp = candidate
            }
            listenerObj = l
            started = true
            update(initial)
            Log.i(TAG, "夜间模式监听已启动 prop=$activeProp night=${night}")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "启动失败：${t.message}")
            false
        }
    }

    private fun buildListener(pm: Any): Any? {
        return try {
            val listenerCls = Class.forName(
                "android.car.hardware.property.CarPropertyManager\$CarPropertyEventListener",
                true,
                pm.javaClass.classLoader
            )
            val handler = InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onChangeEvent" -> {
                        handleEvent(args?.getOrNull(0))
                        null
                    }
                    "onErrorEvent" -> {
                        Log.w(TAG, "监听错误 prop=${args?.getOrNull(0)} err=${args?.getOrNull(1)}")
                        null
                    }
                    "toString" -> "NuiCarNightModeListener"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> null
                }
            }
            Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls), handler)
        } catch (t: Throwable) {
            Log.w(TAG, "创建监听器失败：${t.message}")
            null
        }
    }

    private fun register(pm: Any, listenerObj: Any, prop: Int): Boolean {
        return try {
            val listenerCls = Class.forName(
                "android.car.hardware.property.CarPropertyManager\$CarPropertyEventListener",
                true,
                pm.javaClass.classLoader
            )
            val bind = pm.javaClass.getMethod(
                "registerListener",
                listenerCls,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )
            (bind.invoke(pm, listenerObj, prop, 0f) as? Boolean) ?: false
        } catch (t: Throwable) {
            Log.w(TAG, "注册 prop=$prop 失败：${t.message}")
            false
        }
    }

    private fun handleEvent(rawValue: Any?) {
        try {
            if (rawValue == null) return
            val prop = rawValue.javaClass.getMethod("getPropertyId").invoke(rawValue) as Int
            if (prop != activeProp) return
            val status = rawValue.javaClass.getMethod("getStatus").invoke(rawValue) as Int
            if (status != 0) return
            val value = rawValue.javaClass.getMethod("getValue").invoke(rawValue)
            val nightValue = toBool(value) ?: return
            update(nightValue)
        } catch (t: Throwable) {
            Log.w(TAG, "事件解析失败：${t.message}")
        }
    }

    private fun readBool(pm: Any, prop: Int): Boolean? {
        try {
            val m = pm.javaClass.getMethod(
                "getBooleanProperty",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            (m.invoke(pm, prop, 0) as? Boolean)?.let { return it }
        } catch (_: Throwable) {
        }
        return try {
            val m = pm.javaClass.getMethod(
                "getIntProperty",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            (m.invoke(pm, prop, 0) as? Number)?.let { return it.toInt() != 0 }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun toBool(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        else -> null
    }

    private fun update(value: Boolean) {
        val old = night
        night = value
        if (old != value) {
            val cb = synchronized(this) {
                if (listenerOwner != null) listener else null
            }
            if (cb != null) mainHandler.post { cb(value) }
        }
    }
}