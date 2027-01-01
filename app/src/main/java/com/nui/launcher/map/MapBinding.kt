package com.nui.launcher.map

import android.content.Context
import androidx.core.content.edit

/**
 * 地图绑定的单一来源：所有“发广播/启动/导航”都跟随用户在地图选择器里绑定的包名。
 *
 * 历史版本把悬浮地图绑定存在 nui_map.float_map_source_id，导航地图另存在
 * nui_nav.nav_app；现在两者统一：绑定地图时同步写入 nav_app，导航侧优先读取绑定值。
 */
object MapBinding {
    private const val MAP_PREFS = "nui_map"
    private const val KEY_SOURCE = "float_map_source_id"
    private const val NAV_PREFS = "nui_nav"
    private const val KEY_NAV_APP = "nav_app"

    /** 兼容由 MapHost 直接引用的 prefs 名/键（避免重复硬编码）。 */
    const val PREFS_NAME = MAP_PREFS
    const val KEY_SOURCE_ID = KEY_SOURCE

    @Volatile
    private var cachedFallbackPackage: String? = null

    fun savedSourceId(context: Context): String? =
        context.getSharedPreferences(MAP_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SOURCE, null)

    /** 用户当前绑定的外部地图包名（内置地图/未安装返回 null）。 */
    fun boundPackage(context: Context): String? {
        val id = savedSourceId(context) ?: return null
        if (id == MapSources.EMBEDDED_OSM_ID) return null
        return id.takeIf { MapApps.isInstalled(context, it) }
    }

    /** 绑定地图源：同时更新导航侧 nav_app，保证后续高德广播/语音导航使用同一个包名。 */
    fun bind(context: Context, sourceId: String) {
        context.getSharedPreferences(MAP_PREFS, Context.MODE_PRIVATE)
            .edit { putString(KEY_SOURCE, sourceId) }
        val nav = context.getSharedPreferences(NAV_PREFS, Context.MODE_PRIVATE)
        if (sourceId != MapSources.EMBEDDED_OSM_ID && MapApps.isInstalled(context, sourceId)) {
            nav.edit { putString(KEY_NAV_APP, sourceId) }
        } else {
            nav.edit { remove(KEY_NAV_APP) }
        }
    }

    fun bindPackage(context: Context, pkg: String) {
        if (pkg.isNotBlank()) bind(context, pkg)
    }

    private fun storedNavPackage(context: Context): String? =
        context.getSharedPreferences(NAV_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_NAV_APP, null)
            ?.takeIf { MapApps.isInstalled(context, it) }

    /**
     * 导航/广播/语音统一使用的目标包名：
     * 绑定地图 → 旧版 nav_app（兼容升级）→ 已安装地图探测兜底。
     */
    fun navigationPackage(context: Context): String? {
        boundPackage(context)?.let { return it }
        storedNavPackage(context)?.let { return it }
        val found = cachedFallbackPackage
            ?.takeIf { MapApps.isInstalled(context, it) }
            ?: MapApps.findFirstMapPackage(context)?.also { cachedFallbackPackage = it }
        return found
    }
}
