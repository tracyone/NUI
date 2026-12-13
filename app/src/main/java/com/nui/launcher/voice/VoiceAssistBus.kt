package com.nui.launcher.voice

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 语音助手状态总线：无障碍服务（[VoiceAssistService]）与桌面（MainActivity）在同一个进程，
 * 用单例把"语音唤醒中 / 已结束"和"解析出的语音指令"传过去。
 */
object VoiceAssistBus {

    fun interface Listener {
        /** [active] = true 表示语音助手窗口正在前台 */
        fun onVoiceAssistActiveChanged(active: Boolean)
    }

    fun interface CommandListener {
        /** 语音界面里读到了可以执行的指令（已去重） */
        fun onVoiceCommand(command: VoiceCommand)
    }

    fun interface BackHandler {
        /** 让无障碍服务发一次全局返回；服务未连接时返回 false */
        fun performBack(): Boolean
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val commandListeners = CopyOnWriteArrayList<CommandListener>()

    @Volatile
    var active: Boolean = false
        private set

    /**
     * 无障碍服务能看到全局窗口切换，顺手记下"当前前台是哪个包"，
     * 方向盘按键要靠它判断空调面板是否已经打开（没开无障碍时恒为 null）。
     */
    @Volatile
    var currentPackage: String? = null
        private set

    private var backHandler: BackHandler? = null

    /** 无障碍最近一次读到的语音界面文字（桌面设置-声音 里显示，用于调试） */
    @Volatile
    var lastVoiceText: String? = null
        private set

    /** 上面那条文字的采集时间（毫秒时间戳） */
    @Volatile
    var lastVoiceTextAt: Long = 0L
        private set

    fun setLastVoiceText(text: String) {
        lastVoiceText = text
        lastVoiceTextAt = System.currentTimeMillis()
    }

    /**
     * 前台探测：窗口事件缓存（[currentPackage]）会被自家悬浮窗冲掉
     * （悬浮地图/天气弹窗一发窗口事件，缓存就变回 NUI 自己），
     * 所以需要无障碍服务按窗口列表实时判断。
     */
    private var foregroundProbe: ((String) -> Boolean)? = null

    fun setForegroundProbe(probe: ((String) -> Boolean)?) {
        foregroundProbe = probe
    }

    /** [pkg] 是否是当前前台应用：先看事件缓存，再问无障碍服务要窗口列表 */
    fun isForeground(pkg: String): Boolean {
        if (currentPackage == pkg) return true
        return runCatching { foregroundProbe?.invoke(pkg) ?: false }.getOrDefault(false)
    }

    /** NUI 自己（桌面）是否在前台 */
    fun isSelfForeground(selfPkg: String): Boolean = isForeground(selfPkg)

    fun updateForeground(pkg: String?) {
        if (currentPackage != pkg) currentPackage = pkg
    }

    fun setBackHandler(handler: BackHandler?) {
        backHandler = handler
    }

    fun requestGlobalBack(): Boolean = backHandler?.performBack() ?: false

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun addCommandListener(listener: CommandListener) {
        if (!commandListeners.contains(listener)) commandListeners.add(listener)
    }

    fun removeCommandListener(listener: CommandListener) {
        commandListeners.remove(listener)
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        listeners.forEach { runCatching { it.onVoiceAssistActiveChanged(value) } }
    }

    /** 分发指令；返回是否有接收者（false 说明桌面 Activity 不在，需要走进程级兜底） */
    fun dispatchCommand(command: VoiceCommand): Boolean {
        val hasListener = commandListeners.isNotEmpty()
        commandListeners.forEach { runCatching { it.onVoiceCommand(command) } }
        return hasListener
    }
}