package com.nui.launcher.map

import android.content.Context
import android.util.Log

/**
 * 构建可选的悬浮地图数据源列表：
 * 1. 内置 OSM 地图（无 Key，开箱即用）
 * 2. 动态发现设备上已安装的地图应用（不写死包名）：
 *    - 高德车机版协议兼容包（悬浮广播浮窗模式）
 *    - 其它地图应用（入口卡模式）
 *
 * 仅返回设备上实际存在的数据源。
 */
object MapSources {
    private const val TAG = "NUI.MapSources"
    const val EMBEDDED_OSM_ID = "builtin_osm"

    fun build(context: Context): List<MapSource> {
        val result = mutableListOf<MapSource>()

        // 内置 OSM
        result += MapSource(
            id = EMBEDDED_OSM_ID,
            label = "内置地图（OpenStreetMap）",
            type = MapSource.Type.EMBEDDED_OSM,
        )

        // 已安装地图应用（动态发现，改包名/车机版/手机版都在内）
        for (pkg in MapApps.discoverPackages(context)) {
            val source = sourceFor(context, pkg)
            if (source.launchIntent == null) {
                Log.w(TAG, "地图候选无启动入口（仍保留绑定）: $pkg (${source.label},${source.type})")
            }
            result += source
        }
        Log.i(TAG, "地图候选: " + result.joinToString { "${it.packageName ?: it.id}(${it.label},${it.type})" })
        return result
    }

    /** 把任意已安装包名转换成地图数据源；即使没有可启动入口也保留，保证能绑定广播浮窗。 */
    fun sourceFor(context: Context, pkg: String): MapSource {
        val label = MapApps.label(context, pkg) ?: pkg
        val launch = MapApps.resolveLaunchIntent(context, pkg)
        val isAmap = MapApps.isAmapCompatible(context, pkg)
        return MapSource(
            id = pkg,
            label = label,
            type = if (isAmap) MapSource.Type.EXTERNAL_FLOAT else MapSource.Type.EXTERNAL,
            packageName = pkg,
            launchIntent = launch,
            icon = MapApps.icon(context, pkg),
            floatShowAction = if (isAmap) MapApps.ACTION_AMAP_FLOAT_SHOW else null,
            floatCloseAction = if (isAmap) MapApps.ACTION_AMAP_FLOAT_CLOSE else null,
        )
    }
}
