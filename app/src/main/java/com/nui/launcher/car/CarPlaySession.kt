package com.nui.launcher.car

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList

/**
 * CarPlay 界面会话状态。
 *
 * 由无障碍服务（VoiceAssistService）根据前台窗口判断 CarPlay 界面是否在前台，
 * 只在进入/退出 CarPlay 界面时切换一次，供桌面执行：
 *  - 进入：切换音频源到 CarPlay、停止高德导航、暂停 NUI 音乐/视频、挂起巡航广播接收；
 *  - 退出：切换音频源到我的音乐、恢复巡航广播接收；导航/音乐不自动恢复。
 */
object CarPlaySession {
    /** 现代车机 CarPlay 界面所在的包（stage-3 的 /system/app/CarPlay/CarPlay.apk） */
    const val UI_PACKAGE = "com.humaxdigital.carplay"

    fun interface Listener {
        fun onCarPlayForegroundChanged(foreground: Boolean)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    var isForeground: Boolean = false
        private set

    @Volatile
    private var lastLinked: Boolean = false

    /** 最近一次读取到的 CarPlay USB 连接状态（sys.usb.config/state 为 carplay_connect） */
    fun lastKnownLinked(): Boolean = lastLinked

    /**
     * 当前 CarPlay 是否仍连接（USB 侧 carplay_connect）。
     * 仅用于桌面占位低频率刷新；读取 SystemProperties 反射失败时退回 sysfs/getprop。
     */
    fun isLinked(@Suppress("UNUSED_PARAMETER") context: Context?): Boolean {
        val props = runCatching { readUsbProps() }.getOrElse {
            val prev = if (lastLinked) "carplay_connect" else ""
            prev to ""
        }
        val linked = props.first.startsWith("carplay_connect", ignoreCase = true) ||
            props.second.startsWith("carplay_connect", ignoreCase = true)
        lastLinked = linked
        return linked
    }

    private fun readUsbProps(): Pair<String, String> {
        // 1) 直接读 sysfs（大多数 Android 9 车机都有，零进程开销）
        runCatching {
            val cfg = java.io.File("/sys/class/android_usb/android0/functions").takeIf { it.canRead() }
                ?.readText()?.trim().orEmpty()
            val state = java.io.File("/sys/class/android_usb/android0/state").takeIf { it.canRead() }
                ?.readText()?.trim().orEmpty()
            if (cfg.isNotEmpty() || state.isNotEmpty()) {
                // state 可能是 CONFIGURED，不一定包含 carplay_connect；仍需属性兜底时返回空让下面继续
                if (cfg.contains("carplay_connect", true) || state.contains("carplay_connect", true)) {
                    return cfg to state
                }
            }
        }
        // 2) SystemProperties 反射（与 UsbPhoneAutoPower 一致，使用单参数 get(String)）
        val reflected = runCatching {
            val getter = usbPropGetter ?: Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .also { usbPropGetter = it }
            val cfg = getter.invoke(null, "sys.usb.config") as? String ?: ""
            val state = getter.invoke(null, "sys.usb.state") as? String ?: ""
            cfg to state
        }.getOrNull()
        if (reflected != null && (reflected.first.isNotEmpty() || reflected.second.isNotEmpty())) {
            return reflected
        }
        // 3) 最后兜底：一次性 getprop 列表（仅在反射被隐藏 API 拦截或返回空时）
        val fallback = runCatching {
            val p = ProcessBuilder("getprop").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            val regex = Regex("^\\[([^]]+)]: \\[(.*)]$", RegexOption.MULTILINE)
            regex.findAll(text).associate { it.groupValues[1] to it.groupValues[2] }
        }.getOrDefault(emptyMap())
        return fallback["sys.usb.config"].orEmpty() to fallback["sys.usb.state"].orEmpty()
    }

    private var usbPropGetter: java.lang.reflect.Method? = null

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun updateForeground(foreground: Boolean) {
        val changed = synchronized(this) {
            if (isForeground == foreground) false else {
                isForeground = foreground
                true
            }
        }
        if (!changed) return
        listeners.forEach { runCatching { it.onCarPlayForegroundChanged(foreground) } }
    }
}
