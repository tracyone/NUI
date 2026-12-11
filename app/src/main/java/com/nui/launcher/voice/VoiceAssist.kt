package com.nui.launcher.voice

import android.content.ComponentName
import android.content.Context
import android.provider.Settings

/**
 * 语音感知（无障碍）配置与状态判断。
 *
 * 车机语音助手（百度 CoDriver）是以独立 Activity 弹出的，弹出后会盖在高德悬浮地图上。
 * 这里只负责两件事：
 *  1. 记录"语音唤醒时隐藏悬浮地图"开关；
 *  2. 判断窗口是否属于该语音助手（包名固定，车机实测为 com.baidu.che.codriver）。
 */
object VoiceAssist {

    private const val PREFS = "nui_voice_assist"
    private const val KEY_ENABLED = "hide_float_on_voice"
    private const val KEY_COMMANDS = "voice_commands"

    /** 车机语音助手包名（百度 CoDriver），实测语音窗口来自该包 */
    const val VOICE_PACKAGE = "com.baidu.che.codriver"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 语音唤醒时是否隐藏悬浮地图：**恒为开**。
     * 设置页已不再暴露这个开关（行为固定），老版本留下的 false 也不再生效，
     * 保证语音助手弹出时一定先收起悬浮地图/暂停音乐。
     */
    fun enabled(context: Context): Boolean = true

    /** 保留以兼容旧调用；开关已固定为开，写入不再生效。 */
    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, true).apply()
    }

    /** 是否解析语音界面文字并执行指令（导航 / 打开应用，默认开） */
    fun commandEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_COMMANDS, true)

    fun setCommandEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_COMMANDS, value).apply()
    }

    /** 判断某个窗口是否属于语音助手 */
    fun isVoiceWindow(pkg: String?): Boolean = pkg == VOICE_PACKAGE

    /** NUI 的无障碍服务是否已在系统里打开 */
    fun isServiceEnabled(context: Context): Boolean {
        val expected = ComponentName(context, VoiceAssistService::class.java)
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull() ?: return false
        return raw.split(':').any { entry ->
            val cn = runCatching { ComponentName.unflattenFromString(entry) }.getOrNull()
            cn != null && cn.packageName == expected.packageName && cn.className == expected.className
        }
    }
}