package com.nui.launcher.fuel

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.nui.launcher.AppModel
import com.nui.launcher.R

/**
 * 油耗分析页在桌面内的虚拟条目（与内置视频播放器相同的注入方式）：
 * 应用网格、Dock 选择器和 Dock 持久化都显式构造它；点击打开 [FuelAnalysisActivity]。
 */
object FuelShortcut {
    const val PKG_FUEL = "__nui_fuel_analysis__"

    fun model(context: Context): AppModel {
        val launch = Intent(context, FuelAnalysisActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return AppModel(
            label = context.getString(R.string.fuel_app_name),
            packageName = PKG_FUEL,
            icon = ContextCompat.getDrawable(context, R.drawable.ic_fuel_analysis),
            launchIntent = launch,
            onClick = { context.startActivity(launch) },
        )
    }
}