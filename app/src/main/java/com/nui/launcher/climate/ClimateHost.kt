package com.nui.launcher.climate

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.nui.launcher.AppModel
import com.nui.launcher.NuiToast
import com.nui.launcher.R
import com.nui.launcher.voice.VoiceAssistBus
import android.util.Log

/**
 * 车机自带的空调面板（Humax climate）。
 *
 * 面板是系统应用，没有 LAUNCHER 入口，只能按"包名 + Activity 名"显式拉起；
 * 关闭时没有可用的 Intent（面板自己只吃 BACK），所以复用无障碍服务的全局返回。
 */
object ClimateHost {

    const val PKG = "com.humaxdigital.automotive.climate"
    const val ACT = "com.humaxdigital.automotive.climate.MainActivity2"

    private const val TAG = "NuiClimate"
    private const val DUPLICATE_MS = 250L

    enum class Result { OPENED, CLOSED, OPEN_FAILED, CLOSE_NEEDS_ACCESSIBILITY }

    /** 本机是否装了空调面板（不是所有车机/模拟器都有） */
    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(PKG, 0)
        true
    }.getOrDefault(false)

    fun open(context: Context): Boolean {
        val component = ComponentName(PKG, ACT)
        // 先按正常启动（带 MAIN/LAUNCHER），失败再裸 component：两类系统应用都遇到过
        val intents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(component),
            Intent().setComponent(component),
        )
        intents.forEach { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
        return false
    }

    /** 同一次按键可能同时被桌面和无障碍服务看到，250ms 内只认第一下 */
    @Volatile
    private var lastToggleAt = 0L

    /** 面板在前台就关掉，否则打开 */
    fun toggle(context: Context): Result {
        val now = SystemClock.elapsedRealtime()
        if (now - lastToggleAt < DUPLICATE_MS) return Result.OPENED
        lastToggleAt = now
        val inClimate = VoiceAssistBus.isForeground(PKG)
        if (inClimate) {
            val back = VoiceAssistBus.requestGlobalBack()
            Log.d(TAG, "toggle: 面板在前台, 发返回=$back")
            return if (back) Result.CLOSED else Result.CLOSE_NEEDS_ACCESSIBILITY
        }
        Log.d(TAG, "toggle: 面板不在前台 -> 打开")
        return if (open(context)) Result.OPENED else Result.OPEN_FAILED
    }

    /** 方向盘按键用：失败时给一句人话提示，不静默 */
    fun toggleWithFeedback(context: Context) {
        when (toggle(context)) {
            Result.OPENED, Result.CLOSED -> Unit
            Result.OPEN_FAILED ->
                NuiToast.show(context, context.getString(R.string.climate_open_failed))
            Result.CLOSE_NEEDS_ACCESSIBILITY ->
                NuiToast.show(context, context.getString(R.string.climate_close_needs_accessibility))
        }
    }

    /** 应用网格里的「空调」入口 */
    fun model(context: Context): AppModel {
        val launch = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(PKG, ACT))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return AppModel(
            label = context.getString(R.string.climate_app_name),
            packageName = PKG,
            icon = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_climate),
            launchIntent = launch,
            onClick = {
                if (!open(context)) NuiToast.show(context, context.getString(R.string.climate_open_failed))
            },
        )
    }
}