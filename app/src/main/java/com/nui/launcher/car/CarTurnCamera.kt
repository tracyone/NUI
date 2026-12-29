package com.nui.launcher.car

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

/**
 * 通过原厂盲区摄像头事件判断“左右转向盲区画面正在显示”。
 *
 * 原厂 `HumaxCamera` 监听厂商属性 `VENDOR_CAMERA_EVENT = 561029128`（byte[]），
 * 帧格式为 DataParser：8 字节头（big-endian：4 字节 eventId + 4 字节 payload 长度）+ payload。
 *
 * 事件：
 * - `0`  CAMERA_EVT_TYPE：payload 最后一字节为相机类型（2=AHD/RVM，3=SVM）
 * - `6`  CAMERA_EVT_RVM_SERVICE_EN：payload[0] != 0 表示摄像头界面打开，0 表示关闭
 * - `50` CAMERA_EVT_RVM_VIEW_MODE：AHD/RVM 视角，4=左盲区，5=右盲区
 * - `60` CAMERA_EVT_SVM_VIEW_MODE：SVM 视角，9=左盲区，10=右盲区
 *
 * 仅左右盲区触发；倒车/后视、切换其它相机视角不触发。
 * 本监听只用于 NUI 的联动（把高德悬浮窗临时挪到右侧 1/3），不做车控，也不影响原厂相机。
 */
object CarTurnCamera {
    private const val TAG = "NUI.CarTurnCamera"

    const val NONE = 0
    const val LEFT = 1
    const val RIGHT = 2

    private const val PROP_VENDOR_CAMERA_EVENT = 561029128
    private const val EVT_TYPE = 0
    private const val EVT_RVM_SERVICE_EN = 6
    private const val EVT_RVM_VIEW_MODE = 50
    private const val EVT_SVM_VIEW_MODE = 60

    private const val KEY_CAMERA_TYPE = "android.extension.car.CAMERA_TYPE"
    private const val KEY_CAMERA_IS_STARTED = "android.extension.car.CAMERA_IS_STARTED"
    private const val KEY_CAM_AHD_VIEWMODE = "android.extension.car.CAM_AHD_VIEWMODE"
    private const val KEY_CAM_SVM_VIEWMODE = "android.extension.car.CAM_SVM_VIEWMODE"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var started = false
    @Volatile private var cameraActive = false
    @Volatile private var cameraKind = 0 // 1=AHD/RVM, 2=SVM（与原厂 Settings.Global 保持一致）
    @Volatile private var latestModeSource = 0 // 50=RVM/AHD, 60=SVM
    @Volatile private var rvmMode = -1
    @Volatile private var svmMode = -1
    @Volatile private var signal = NONE
    @Volatile private var activeSinceElapsed = 0L
    @Volatile private var appContext: Context? = null
    private var settingsObserverRegistered = false

    /** 原厂 Camera Activity 启动并写入 CAMERA_IS_STARTED=1 需要一点时间，超时前不因 Settings=0 误判关闭 */
    private const val ALIVE_GRACE_MS = 1500L

    private var listenerObj: Any? = null
    private var listenerOwner: Any? = null
    private var listener: ((Int) -> Unit)? = null

    fun isStarted(): Boolean = started
    fun currentSignal(): Int = signal

    /** 注册信号回调（主线程回调），owner 用于避免旧 Activity 覆盖新 Activity 的回调。 */
    @Synchronized
    fun setListener(owner: Any, cb: ((Int) -> Unit)?) {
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

    /** 连接 CarService 并注册相机事件监听；车机服务未就绪时返回 false，由调用方稍后重试。 */
    @Synchronized
    fun start(ctx: Context): Boolean {
        if (started) return true
        val app = ctx.applicationContext
        val pm = CarProps.propertyManagerFor(app) ?: return false
        return try {
            seedFromSettings(app)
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
                    "toString" -> "NuiCarTurnCameraListener"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> null
                }
            }
            val l = Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls), handler)
            val register = pm.javaClass.getMethod(
                "registerListener",
                listenerCls,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )
            val ok = (register.invoke(pm, l, PROP_VENDOR_CAMERA_EVENT, 0f) as? Boolean) ?: false
            if (!ok) {
                Log.w(TAG, "注册相机事件监听失败 prop=$PROP_VENDOR_CAMERA_EVENT")
                return false
            }
            listenerObj = l
            appContext = app
            started = true
            registerSettingsObserver(app)
            if (cameraActive) {
                activeSinceElapsed = SystemClock.elapsedRealtime()
                scheduleWatchdog()
            }
            Log.i(
                TAG,
                "相机事件监听已启动 seeded active=$cameraActive kind=$cameraKind " +
                    "rvm=$rvmMode svm=$svmMode signal=$signal"
            )
            // 启动时如果原厂相机已经开着，补发一次当前状态
            if (signal != NONE) notify(signal)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "启动失败：${t.message}")
            false
        }
    }

    /**
     * 回前台时用原厂 Settings.Global 的相机启动标记兜底校准，避免漏收关闭事件后一直停在地图右侧。
     * 退出判定有多重兜底：事件 6=0 立即退出、CAMERA_IS_STARTED 变 0 的 ContentObserver、
     * 盲区显示期间的看门狗轮询、以及这里 onResume 时的同步校验。
     */
    @Synchronized
    fun syncWithSettings(ctx: Context) {
        if (!started) return
        val startedCam = readCameraStarted(ctx)
        if (startedCam == 0 && cameraActive) {
            val elapsed = SystemClock.elapsedRealtime() - activeSinceElapsed
            if (elapsed >= ALIVE_GRACE_MS) {
                resetCameraState("syncWithSettings: 原厂相机已关闭")
            } else {
                // 刚收到开启事件，Camera Activity 可能还在启动：稍后再校验一次
                scheduleWatchdog()
            }
        }
    }

    private fun readCameraStarted(ctx: Context): Int = runCatching {
        Settings.Global.getInt(ctx.contentResolver, KEY_CAMERA_IS_STARTED, -1)
    }.getOrDefault(-1)

    @Synchronized
    private fun resetCameraState(reason: String) {
        val hadSignal = signal != NONE
        cameraActive = false
        rvmMode = -1
        svmMode = -1
        latestModeSource = 0
        mainHandler.removeCallbacks(watchdogRunnable)
        if (hadSignal) {
            signal = NONE
            Log.i(TAG, "$reason，重置 signal=NONE")
            notify(NONE)
        } else {
            signal = NONE
            Log.i(TAG, "$reason，清理相机状态")
        }
    }

    private fun registerSettingsObserver(ctx: Context) {
        if (settingsObserverRegistered) return
        settingsObserverRegistered = true
        runCatching {
            ctx.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(KEY_CAMERA_IS_STARTED),
                false,
                object : ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean) {
                        val c = appContext ?: return
                        if (!cameraActive) return
                        val startedCam = readCameraStarted(c)
                        if (startedCam == 0 &&
                            SystemClock.elapsedRealtime() - activeSinceElapsed >= ALIVE_GRACE_MS
                        ) {
                            resetCameraState("CAMERA_IS_STARTED=0 观察者")
                        }
                    }
                },
            )
        }.onFailure { Log.w(TAG, "注册 Settings 观察者失败：${it.message}") }
    }

    /** 盲区信号显示期间定时校验原厂相机是否还活着，兜底事件丢失/Activity 异常退出。 */
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!cameraActive) return
            val c = appContext
            val elapsed = SystemClock.elapsedRealtime() - activeSinceElapsed
            if (c != null && elapsed >= ALIVE_GRACE_MS && readCameraStarted(c) == 0) {
                resetCameraState("看门狗: 原厂相机已关闭")
                return
            }
            mainHandler.postDelayed(this, 800L)
        }
    }

    private fun scheduleWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, ALIVE_GRACE_MS + 200L)
    }

    private fun seedFromSettings(ctx: Context) {
        val cr = ctx.contentResolver
        cameraKind = Settings.Global.getInt(cr, KEY_CAMERA_TYPE, 0)
        cameraActive = Settings.Global.getInt(cr, KEY_CAMERA_IS_STARTED, 0) == 1
        rvmMode = Settings.Global.getInt(cr, KEY_CAM_AHD_VIEWMODE, -1)
        svmMode = Settings.Global.getInt(cr, KEY_CAM_SVM_VIEWMODE, -1)
        latestModeSource = when {
            !cameraActive -> 0
            cameraKind == 2 -> EVT_SVM_VIEW_MODE
            cameraKind == 1 -> EVT_RVM_VIEW_MODE
            svmMode >= 0 && rvmMode < 0 -> EVT_SVM_VIEW_MODE
            else -> EVT_RVM_VIEW_MODE
        }
        signal = computeSignal()
    }

    @Synchronized
    private fun handleEvent(rawValue: Any?) {
        try {
            if (rawValue == null) return
            val prop = rawValue.javaClass.getMethod("getPropertyId").invoke(rawValue) as Int
            if (prop != PROP_VENDOR_CAMERA_EVENT) return
            val status = rawValue.javaClass.getMethod("getStatus").invoke(rawValue) as Int
            if (status != 0) return
            val value = rawValue.javaClass.getMethod("getValue").invoke(rawValue) as? ByteArray ?: return
            if (value.size < 8) {
                Log.w(TAG, "事件帧长度不足：${value.size}")
                return
            }
            val evtId = ((value[0].toInt() and 0xFF) shl 24) or
                ((value[1].toInt() and 0xFF) shl 16) or
                ((value[2].toInt() and 0xFF) shl 8) or
                (value[3].toInt() and 0xFF)
            val len = ((value[4].toInt() and 0xFF) shl 24) or
                ((value[5].toInt() and 0xFF) shl 16) or
                ((value[6].toInt() and 0xFF) shl 8) or
                (value[7].toInt() and 0xFF)
            if (len <= 0 || 8 + len > value.size) return
            val payload = value.copyOfRange(8, 8 + len)

            when (evtId) {
                EVT_TYPE -> {
                    // 原厂 EventService: 枚举下标 2=AHD/RVM、3=SVM，写入 Settings 为 1/2
                    val idx = payload.lastOrNull()?.toInt()?.and(0xFF) ?: return
                    cameraKind = when (idx) {
                        2 -> 1
                        3 -> 2
                        else -> 0
                    }
                }
                EVT_RVM_SERVICE_EN -> {
                    cameraActive = (payload.firstOrNull()?.toInt()?.and(0xFF) ?: 0) != 0
                    if (cameraActive) {
                        activeSinceElapsed = SystemClock.elapsedRealtime()
                        scheduleWatchdog()
                    } else {
                        // 摄像头关闭（事件 6=0）：清掉旧视角，避免下一次打开沿用上次的方向误触发
                        rvmMode = -1
                        svmMode = -1
                        latestModeSource = 0
                        mainHandler.removeCallbacks(watchdogRunnable)
                    }
                }
                EVT_RVM_VIEW_MODE -> {
                    val v = payload.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    rvmMode = v
                    latestModeSource = EVT_RVM_VIEW_MODE
                }
                EVT_SVM_VIEW_MODE -> {
                    val v = payload.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    svmMode = v
                    latestModeSource = EVT_SVM_VIEW_MODE
                }
                else -> return
            }
            val next = computeSignal()
            if (next != signal) {
                signal = next
                Log.i(
                    TAG,
                    "signal=${signalName(next)} (active=$cameraActive kind=$cameraKind " +
                        "rvm=$rvmMode svm=$svmMode source=$latestModeSource)"
                )
                notify(next)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "事件解析失败：${t.message}")
        }
    }

    private fun computeSignal(): Int {
        if (!cameraActive) return NONE
        return when (latestModeSource) {
            EVT_RVM_VIEW_MODE -> when (rvmMode) {
                4 -> LEFT
                5 -> RIGHT
                else -> NONE
            }
            EVT_SVM_VIEW_MODE -> when (svmMode) {
                9 -> LEFT
                10 -> RIGHT
                else -> NONE
            }
            else -> NONE
        }
    }

    private fun notify(value: Int) {
        mainHandler.post {
            val cb = synchronized(this) {
                if (listenerOwner != null) listener else null
            }
            cb?.invoke(value)
        }
    }

    private fun signalName(value: Int): String = when (value) {
        LEFT -> "LEFT"
        RIGHT -> "RIGHT"
        else -> "NONE"
    }
}