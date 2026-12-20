package com.nui.launcher.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log

/**
 * CarPlay 手机插入检测：检测到手机类 USB 设备后，在本 NUI 进程内自动执行一次
 * USB 断电→上电，触发车机重新枚举 USB；执行成功后本进程不再重复执行。
 */
object UsbPhoneAutoPower {
    private const val TAG = "NuiUsbAutoPower"
    private const val PREFS = "nui_car_auto"
    private const val KEY_ENABLED = "carplay_auto_usb_power"
    private const val APPLE_VENDOR_ID = 0x05AC

    @Volatile private var started = false
    @Volatile private var executed = false
    @Volatile private var running = false

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled).apply()
    }

    @Synchronized
    fun start(ctx: Context) {
        if (started) return
        val app = ctx.applicationContext
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
            started = true
        } catch (t: Throwable) {
            Log.w(TAG, "注册 USB 监听失败：${t.message}")
        }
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
            maybeCycle(context.applicationContext, device)
        }
    }

    private fun maybeCycle(ctx: Context, attached: UsbDevice?) {
        if (executed || running) return
        if (!isEnabled(ctx)) return
        val target = attached?.takeIf { isPhoneLike(it) } ?: findPhoneDevice(ctx)
        if (target == null) {
            if (attached != null) Log.i(TAG, "忽略非手机 USB 设备：${describe(attached)}")
            return
        }
        synchronized(this) {
            if (executed || running) return
            running = true
        }
        Thread {
            try {
                // 等枚举稳定一点再断电，确保处于“连接过程中”
                Thread.sleep(400)
                if (executed || !isEnabled(ctx)) return@Thread
                Log.i(TAG, "检测到手机 USB：${describe(target)}，执行一次 USB 断电重连")
                if (CarProps.cycleUsbPower(ctx)) {
                    executed = true
                    Log.i(TAG, "USB 断电重连执行成功")
                } else {
                    Log.w(TAG, "USB 断电重连失败")
                }
            } catch (_: InterruptedException) {
            } finally {
                running = false
            }
        }.apply {
            isDaemon = true
            name = "NUI.UsbAutoPower"
        }.start()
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
}
