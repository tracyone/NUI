package com.nui.launcher.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * CarPlay 自动开关电：NUI 启动后首次检测到手机接入，
 * 且 sys.usb.config / sys.usb.state 稳定处于 carplay_connect 1.2 秒后，
 * 先暂停 NUI 音乐/视频、结束高德导航并收起悬浮地图，再执行一次 USB 断电→上电；
 * 成功后本进程不再触发。
 *
 * 车机在 CarPlay 模式下是 USB device（gadget），UsbManager host 设备列表通常为空，
 * 因此同时参考 UsbManager / attach 广播、UDC 状态以及 sys.usb.* 属性。
 * 启动时手机已连接则跳过本次，等下一次重新插入再触发。
 */
object UsbPhoneAutoPower {
    private const val TAG = "NuiUsbAutoPower"
    private const val PREFS = "nui_car_auto"
    private const val KEY_ENABLED = "carplay_auto_usb_power"
    private const val APPLE_VENDOR_ID = 0x05AC

    private const val POLL_MS = 400L
    private const val CARPLAY_SETTLE_MS = 1200L
    private const val RETRY_COOLDOWN_MS = 8_000L
    private const val ATTACH_HINT_TTL_MS = 3_000L

    @Volatile private var started = false
    @Volatile private var executed = false
    @Volatile private var running = false
    @Volatile private var candidateAt = 0L
    @Volatile private var lastAttemptAt = 0L
    @Volatile private var lastSnapshot: String? = null
    /** 上一次真正读取 USB 属性的时间/快照：空闲且无 USB 事件时不再每秒 fork getprop */
    @Volatile private var lastPropPollAt = 0L
    @Volatile private var lastProps: Map<String, String> = emptyMap()
    @Volatile private var udcSysfsPresent: Boolean? = null
    @Volatile private var lastAttachDevice: UsbDevice? = null
    @Volatile private var lastAttachAt = 0L
    @Volatile private var baselineInitialized = false
    @Volatile private var firstConnectionArmed = false
    @Volatile private var reflectionBlocked = false

    private var sysPropGet: Method? = null
    private var appContext: Context? = null
    @Volatile private var beforeCycleAction: (() -> Unit)? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollFuture: ScheduledFuture<*>? = null
    private var receiverRegistered = false

    private val poller = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "NUI.UsbAutoPowerPoll").apply { isDaemon = true }
    }

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    /** 执行 USB 开关电前的前置动作（主线程执行，用于暂停音乐/视频、停导航、收浮窗） */
    fun setBeforeCycleAction(action: (() -> Unit)?) {
        beforeCycleAction = action
    }

    fun clearBeforeCycleAction(action: () -> Unit) {
        if (beforeCycleAction === action) beforeCycleAction = null
    }

    fun setEnabled(ctx: Context, enabled: Boolean) {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled).apply()
        if (!started) return
        synchronized(this) {
            if (enabled && !executed) {
                startMonitoringLocked(app)
            } else {
                stopMonitoringLocked(if (!enabled) "开关关闭，停止轮询" else "已执行成功，停止轮询")
            }
        }
    }

    @Synchronized
    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        appContext = app
        runCatching {
            sysPropGet = Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
        }.onFailure { Log.w(TAG, "SystemProperties 反射不可用：${it.message}") }

        if (isEnabled(app) && !executed) {
            startMonitoringLocked(app)
        } else {
            Log.i(TAG, "开关已关闭，不启动轮询")
        }
    }

    private fun registerReceiverLocked(app: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
            Log.i(TAG, "USB attach 监听已注册")
        } catch (t: Throwable) {
            Log.w(TAG, "注册 USB 监听失败：${t.message}（继续使用属性轮询）")
        }
    }

    private fun startMonitoringLocked(app: Context) {
        if (pollFuture != null) return
        baselineInitialized = false
        candidateAt = 0L
        lastAttemptAt = 0L
        lastSnapshot = null
        lastAttachDevice = null
        lastAttachAt = 0L
        lastGetpropAt = 0L
        lastGetpropVals = emptyMap()
        registerReceiverLocked(app)
        pollFuture = poller.scheduleWithFixedDelay(
            { poll(app) }, 0L, POLL_MS, TimeUnit.MILLISECONDS
        )
        Log.i(TAG, "轮询启动")
    }

    private fun stopMonitoringLocked(reason: String) {
        val future = pollFuture
        pollFuture = null
        future?.cancel(false)
        if (receiverRegistered) {
            runCatching { appContext?.unregisterReceiver(receiver) }
            receiverRegistered = false
        }
        candidateAt = 0L
        if (future != null) Log.i(TAG, reason)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (context == null || intent == null) return
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? UsbDevice
            }
            lastAttachDevice = device
            lastAttachAt = SystemClock.elapsedRealtime()
            Log.i(TAG, "USB_ATTACHED：${device?.let { describe(it) } ?: "null"}")
        }
    }

    private fun poll(ctx: Context) {
        try {
            if (!isEnabled(ctx)) {
                stopMonitoring("开关关闭，停止轮询")
                return
            }
            if (executed) {
                stopMonitoring("已执行成功，停止轮询")
                return
            }
            if (running) return
            val now = SystemClock.elapsedRealtime()
            val udc = udcState()
            val gadgetFromUdc = udc.contains("configured", true) || udc.contains("addressed", true)
            val hostPhone = findPhoneDevice(ctx)
            val recentAttach = lastAttachDevice?.takeIf {
                now - lastAttachAt <= ATTACH_HINT_TTL_MS && isPhoneLike(it)
            }
            // 只有以下情况才读系统属性（反射失败时会 fork getprop，很贵）：
            // 首次初始化、USB 有物理接入迹象/刚收到 attach 广播、或低频心跳兜底。
            val heartbeat = if (udcSysfsPresent == true) 8_000L else 2_500L
            val needProps = !baselineInitialized || hostPhone != null || recentAttach != null ||
                gadgetFromUdc || now - lastPropPollAt >= heartbeat
            val props = if (needProps) {
                lastPropPollAt = now
                readProps().also { lastProps = it }
            } else {
                lastProps
            }
            // 有 UDC sysfs 时以文件状态为准：拔出后不等下一次属性心跳，立即视为断开
            val trustProps = needProps || udcSysfsPresent != true
            val cfg = if (trustProps) props["sys.usb.config"].orEmpty() else ""
            val state = if (trustProps) props["sys.usb.state"].orEmpty() else ""
            val mode = if (trustProps) props["vendor.usb.mode"].orEmpty() else ""
            val connected = if (trustProps) props["vendor.usb.connected"].orEmpty() else ""
            val phone = hostPhone ?: recentAttach
            val phoneDesc = phone?.let { describe(it) }

            val snapshot = "cfg=$cfg state=$state mode=$mode connected=$connected udc=$udc phone=$phoneDesc"
            if (snapshot != lastSnapshot) {
                lastSnapshot = snapshot
                Log.i(TAG, "状态：$snapshot")
            }

            val inCarplayGadget = mode.contains("carlife", true) ||
                cfg.startsWith("carplay", true) || state.startsWith("carplay", true)
            val carplayLinked = state.equals("carplay_connect", true) ||
                cfg.equals("carplay_connect", true)
            val gadgetAttached = connected == "1" ||
                udc.contains("configured", true) || udc.contains("addressed", true)
            val physicallyAttached = phone != null || (inCarplayGadget && gadgetAttached)

            if (!baselineInitialized) {
                baselineInitialized = true
                firstConnectionArmed = !physicallyAttached
                Log.i(
                    TAG,
                    if (physicallyAttached) "启动时手机已连接，跳过本次，等待下次重新插入"
                    else "等待首次手机接入"
                )
            } else if (!physicallyAttached && !executed && !running && !firstConnectionArmed) {
                firstConnectionArmed = true
                Log.i(TAG, "检测到手机已断开，下一次接入将触发")
            }

            val ready = firstConnectionArmed && physicallyAttached && carplayLinked
            if (!ready) {
                if (candidateAt != 0L) Log.i(TAG, "carplay_connect 状态消失，取消本次断电")
                candidateAt = 0L
                return
            }

            if (candidateAt == 0L) {
                candidateAt = now
                Log.i(TAG, "已检测到 carplay_connect，等待 ${CARPLAY_SETTLE_MS}ms 后执行断电")
                return
            }
            if (now - candidateAt < CARPLAY_SETTLE_MS) return
            if (lastAttemptAt != 0L && now - lastAttemptAt < RETRY_COOLDOWN_MS) return
            triggerCycle(ctx, "CarPlay 已建链（cfg=$cfg state=$state mode=$mode udc=$udc）")
        } catch (t: Throwable) {
            Log.w(TAG, "poll 异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun stopMonitoring(reason: String) {
        synchronized(this) { stopMonitoringLocked(reason) }
    }

    private fun triggerCycle(ctx: Context, reason: String) {
        synchronized(this) {
            if (executed || running || !isEnabled(ctx)) return
            running = true
        }
        lastAttemptAt = SystemClock.elapsedRealtime()
        candidateAt = 0L
        Log.i(TAG, "开始 USB 断电重连：$reason")
        Thread {
            try {
                runBeforeCycleAction()
                if (CarProps.cycleUsbPower(ctx)) {
                    executed = true
                    Log.i(TAG, "USB 断电重连成功")
                    stopMonitoring("已执行成功，停止轮询")
                } else {
                    Log.w(TAG, "USB 断电重连失败：${CarProps.lastError ?: "未知"}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "USB 断电重连异常：${t.javaClass.simpleName}: ${t.message}")
            } finally {
                running = false
            }
        }.apply {
            isDaemon = true
            name = "NUI.UsbAutoPower"
        }.start()
    }

    /** 主线程执行前置动作并等待完成（最多 1.5 秒），确保关电前已经暂停/停导航/收浮窗 */
    private fun runBeforeCycleAction() {
        val action = beforeCycleAction ?: return
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                action()
            } catch (t: Throwable) {
                Log.w(TAG, "CarPlay 前置动作异常：${t.javaClass.simpleName}: ${t.message}")
            } finally {
                latch.countDown()
            }
        }
        try {
            if (!latch.await(1500L, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "CarPlay 前置动作等待超时")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun findPhoneDevice(ctx: Context): UsbDevice? {
        return try {
            val um = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
            um.deviceList.values.firstOrNull { isPhoneLike(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isPhoneLike(d: UsbDevice): Boolean {
        if (d.vendorId == APPLE_VENDOR_ID) return true
        if (d.deviceClass == UsbConstants.USB_CLASS_COMM ||
            d.deviceClass == UsbConstants.USB_CLASS_STILL_IMAGE ||
            d.deviceClass == UsbConstants.USB_CLASS_MISC
        ) return true
        for (i in 0 until d.interfaceCount) {
            val c = d.getInterface(i).interfaceClass
            if (c == UsbConstants.USB_CLASS_COMM ||
                c == UsbConstants.USB_CLASS_STILL_IMAGE ||
                c == UsbConstants.USB_CLASS_MISC ||
                c == 0x0A // CDC Data
            ) return true
        }
        return false
    }

    private fun describe(d: UsbDevice): String {
        val kind = when {
            d.vendorId == APPLE_VENDOR_ID -> "Apple/CarPlay 手机"
            d.vendorId == 0x18D1 -> "Android 手机"
            else -> "USB 设备"
        }
        val ifaces = (0 until d.interfaceCount).joinToString(",") {
            String.format("%02X", d.getInterface(it).interfaceClass)
        }
        return String.format(
            "%s vendor=0x%04X product=0x%04X class=0x%02X ifaces=[%s]",
            kind, d.vendorId, d.productId, d.deviceClass, ifaces
        )
    }

    private val WATCH_PROPS = listOf(
        "sys.usb.config", "sys.usb.state", "vendor.usb.mode", "vendor.usb.connected"
    )

    @Volatile private var lastGetpropAt = 0L
    @Volatile private var lastGetpropVals: Map<String, String> = emptyMap()

    private fun readProps(): Map<String, String> {
        val viaReflect: Map<String, String>? = if (!reflectionBlocked) {
            val m = sysPropGet
            if (m == null) {
                reflectionBlocked = true
                null
            } else {
                try {
                    WATCH_PROPS.associateWith { key -> (m.invoke(null, key) as? String).orEmpty() }
                } catch (_: Throwable) {
                    reflectionBlocked = true
                    null
                }
            }
        } else null

        // 反射拿不到的属性（隐藏 API / SELinux / 反射被禁用）用 getprop 兜底，最多每秒起一次进程
        val missing = viaReflect == null ||
            WATCH_PROPS.any { viaReflect[it].isNullOrEmpty() }
        val now = SystemClock.elapsedRealtime()
        val fallback = if (missing && now - lastGetpropAt >= 1000L) {
            lastGetpropAt = now
            lastGetpropVals = getpropAll()
            lastGetpropVals
        } else if (missing) {
            lastGetpropVals
        } else {
            emptyMap()
        }

        if (viaReflect == null) return fallback
        if (fallback.isEmpty()) return viaReflect
        return WATCH_PROPS.associateWith { key ->
            viaReflect[key].takeUnless { it.isNullOrEmpty() } ?: fallback[key].orEmpty()
        }
    }

    private fun getpropAll(): Map<String, String> {
        return try {
            val p = ProcessBuilder("getprop").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor(500, TimeUnit.MILLISECONDS)
            val regex = Regex("^\\[([^]]+)]: \\[(.*)]$")
            val all = HashMap<String, String>()
            text.lineSequence().forEach { line ->
                regex.matchEntire(line)?.let { all[it.groupValues[1]] = it.groupValues[2] }
            }
            WATCH_PROPS.associateWith { all[it].orEmpty() }
        } catch (_: Throwable) {
            WATCH_PROPS.associateWith { "" }
        }
    }

    private fun udcState(): String {
        return try {
            val dirs = File("/sys/class/udc").listFiles() ?: return ""
            udcSysfsPresent = dirs.isNotEmpty()
            dirs.joinToString(",") { d ->
                val state = runCatching { File(d, "state").readText().trim() }.getOrDefault("?")
                "${d.name}:$state"
            }
        } catch (_: Throwable) {
            ""
        }
    }
}