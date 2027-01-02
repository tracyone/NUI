package com.nui.launcher.map

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri

/**
 * 地图应用的动态发现与协议能力判断。
 *
 * 不写死高德/百度等包名：通过系统地图入口（CATEGORY_APP_MAPS）、geo:/androidauto:/baidumap:
 * 等公开 scheme，以及高德车机版广播协议（AUTONAVI_STANDARD_BROADCAST_RECV）的声明来发现
 * 设备上实际安装的地图应用；发送广播时按“用户绑定的包名”动态查找该包内实际声明的 Receiver。
 */
object MapApps {
    /** 高德车机版标准广播协议（action 属于协议，不是包名）。 */
    const val ACTION_AMAP_RECV = "AUTONAVI_STANDARD_BROADCAST_RECV"
    const val ACTION_AMAP_SEND = "AUTONAVI_STANDARD_BROADCAST_SEND"

    /** 高德悬浮地图（touka 浮窗插件）协议 action；由绑定包名决定发给哪个 App。 */
    const val ACTION_AMAP_FLOAT_SHOW = "com.autonavi.plus.showmap"
    const val ACTION_AMAP_FLOAT_CLOSE = "com.autonavi.plus.closemap"

    enum class Family { AMAP, BAIDU, OTHER }

    fun isInstalled(context: Context, pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        return runCatching {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    fun label(context: Context, pkg: String): String? =
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull()

    fun icon(context: Context, pkg: String): Drawable? =
        runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()

    /**
     * 解析应用启动 Intent。优先 PackageManager 的 LAUNCHER 入口；没有 LAUNCHER 的车机地图
     * （常见如只导出 UsbFillActivity 或某个 MAIN Activity）则动态从该包 Activity 列表中找，
     * 不依赖写死类名。
     */
    fun resolveLaunchIntent(context: Context, pkg: String): Intent? {
        if (!isInstalled(context, pkg)) return null
        val pm = context.packageManager
        pm.getLaunchIntentForPackage(pkg)?.let { launch ->
            return launch.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        }

        val activities = runCatching {
            pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES).activities
        }.getOrNull()

        // 优先 exported 的远程填充/主入口 Activity（车机地图常见只暴露这种入口）
        val preferred = activities?.firstOrNull { ai ->
            ai.exported && (ai.name.endsWith("UsbFillActivity") || ai.name.contains("remote.fill"))
        }
        if (preferred != null) {
            return Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(pkg, preferred.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        // 再退回该包中任意可解析的 MAIN Activity
        val mains = runCatching {
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).setPackage(pkg), 0)
        }.getOrDefault(emptyList())
        val main = mains.firstOrNull { ri ->
            val ai = ri.activityInfo
            ai != null && ai.packageName == pkg && ai.exported
        }
        if (main != null) {
            return Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(pkg, main.activityInfo.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        // 改包名/车机精简版可能没有 LAUNCHER 入口：从声明了 MAIN/VIEW 的导出 Activity 中找主地图页
        val namedMain = activities?.firstOrNull { ai ->
            ai.exported && (ai.name.contains("MainMap") || ai.name.contains("MainActivity") ||
                ai.name.endsWith("Main"))
        }
        if (namedMain != null) {
            return Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(pkg, namedMain.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        // 再尝试该包导出的地图 URI 入口
        val uriIntents = listOf(
            "androidauto://rootmap?sourceApplication=NUI",
            "geo:0,0?q=0,0",
        )
        for (uri in uriIntents) {
            val list = runCatching {
                pm.queryIntentActivities(
                    Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(pkg), 0
                )
            }.getOrDefault(emptyList())
            val hit = list.firstOrNull { it.activityInfo?.packageName == pkg && it.activityInfo.exported }
            if (hit != null) {
                return Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                    component = ComponentName(pkg, hit.activityInfo.name)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }

        // 最后保底：该包任意导出的 Activity（保证改名/精简包仍可绑定并尝试拉起）
        val anyExported = activities?.firstOrNull { it.exported }
        if (anyExported != null) {
            return Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(pkg, anyExported.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return null
    }

    /** 按解析到的启动入口启动应用。 */
    fun launch(context: Context, pkg: String): Boolean {
        val i = resolveLaunchIntent(context, pkg) ?: return false
        return runCatching { context.startActivity(i) }.isSuccess
    }

    /** 是否支持高德车机版广播协议（包括改包名后的高德，只要 Manifest 仍声明该 Receiver）。 */
    fun isAmapCompatible(context: Context, pkg: String): Boolean {
        if (!isInstalled(context, pkg)) return false
        // 1) Manifest 声明了高德广播 Receiver（最可靠，且可从 Receiver 的 IntentFilter 判断）
        if (amapReceiverComponent(context, pkg) != null) return true
        // 2) 能解析高德车机版 URI scheme
        val uris = listOf(
            "androidauto://rootmap?sourceApplication=NUI",
            "androidauto://navi2SpecialDest?sourceApplication=NUI&dest=home",
        )
        val schemeHit = uris.any { uri ->
            runCatching {
                context.packageManager.queryIntentActivities(
                    Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(pkg), 0
                )
            }.getOrDefault(emptyList()).isNotEmpty()
        }
        if (schemeHit) return true
        // 改包名高德可能精简了 Manifest 声明，但应用名/包名仍保留高德特征，按高德协议处理
        return looksLikeAmap(context, pkg)
    }

    /** 是否支持百度地图 URI 协议。 */
    fun isBaiduCompatible(context: Context, pkg: String): Boolean {
        if (!isInstalled(context, pkg)) return false
        val schemeHit = runCatching {
            context.packageManager.queryIntentActivities(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("baidumap://map/direction?destination=0,0&mode=driving")
                ).setPackage(pkg),
                0
            )
        }.getOrDefault(emptyList()).isNotEmpty()
        if (schemeHit) return true
        val l = label(context, pkg)?.lowercase() ?: ""
        val p = pkg.lowercase()
        return l.contains("百度") || l.contains("baidu") || p.contains("baidu")
    }

    /** 改名后的高德仍保留的识别特征（不写死具体包名）。 */
    private fun looksLikeAmap(context: Context, pkg: String): Boolean {
        val l = label(context, pkg)?.lowercase() ?: ""
        val p = pkg.lowercase()
        return l.contains("高德") || l.contains("amap") ||
            p.contains("autonavi") || p.contains("amap")
    }

    /** 应用名/包名是否像地图应用（用于兜底扫描所有已安装应用，避免改包版漏检）。 */
    private fun looksLikeMapApp(label: String, pkg: String): Boolean {
        val l = label.lowercase()
        val p = pkg.lowercase()

        // 系统导航栏/系统 UI 的标签常包含 “Navigation Bar”/“导航栏”，不能当地图候选。
        if (isSystemShellOrNavigationBar(l, p)) return false

        if (l.contains("高德") || l.contains("百度地图") || l.contains("腾讯地图") ||
            l.contains("谷歌地图") || l.contains("华为地图") || l.contains("petal maps") ||
            l.contains("凯立德") || l.contains("导航犬")) {
            return true
        }
        if (l.contains("地图")) return true
        if (l.contains("导航") &&
            !l.contains("导航栏") && !l.contains("系统导航") && !l.contains("虚拟导航")) {
            return true
        }
        if (MAP_LABEL_WORD.containsMatchIn(l)) return true
        if (p.contains("autonavi") || p.contains("amap") || p.contains("baidumap") ||
            p.contains("tencent.map") || p.contains("google.android.apps.maps") ||
            p.contains("here.app.maps") || p.contains("mapbox") || p.contains("tomtom") ||
            p.contains("waze") || p.contains("sygic")) {
            return true
        }
        return p.split('.').any {
            it == "map" || it == "maps" || it == "navi" || it == "navigation"
        }
    }

    private val MAP_LABEL_WORD = Regex(
        "(?i)(?<![a-z])(map|maps|navi|navigation|amap|autonavi|waze|sygic|tomtom)(?![a-z])"
    )

    private fun isSystemShellOrNavigationBar(label: String, pkg: String): Boolean {
        if (pkg == "android" || pkg.startsWith("com.android.internal") ||
            pkg.startsWith("com.android.systemui") || pkg.startsWith("com.android.server")) {
            return true
        }
        return label.contains("navigation bar") || label.contains("gestural navigation") ||
            label.contains("button navigation") || label.contains("导航栏") ||
            label.contains("系统导航") || label.contains("虚拟按键")
    }

    fun family(context: Context, pkg: String): Family = when {
        isAmapCompatible(context, pkg) -> Family.AMAP
        isBaiduCompatible(context, pkg) -> Family.BAIDU
        else -> Family.OTHER
    }

    /**
     * 在目标包中动态查找能接收高德标准广播的 Receiver（类名可能随改包/版本变化，
     * 因此绝不写死 AmapAutoBroadcastReceiver）。
     */
    fun amapReceiverComponent(context: Context, pkg: String): ComponentName? {
        if (!isInstalled(context, pkg)) return null
        val receivers = runCatching {
            context.packageManager.queryBroadcastReceivers(
                Intent(ACTION_AMAP_RECV).setPackage(pkg), 0
            )
        }.getOrDefault(emptyList())
        val ai = receivers.firstOrNull { ri ->
            val info = ri.activityInfo
            info != null && info.packageName == pkg && info.enabled
        }?.activityInfo ?: return null
        return ComponentName(ai.packageName, ai.name)
    }

    /**
     * 构造发往绑定地图的高德协议广播 Intent：
     * - 指定包名，避免同装多个地图或其它监听同一 action 的 App 误收；
     * - 若该包声明了 Receiver，则同时指定动态解析出的 ComponentName（兼容高德车机版需要显式组件的版本）。
     */
    fun amapBroadcastIntent(
        context: Context,
        pkg: String?,
        action: String = ACTION_AMAP_RECV,
    ): Intent? {
        if (pkg.isNullOrBlank() || !isInstalled(context, pkg)) return null
        return Intent(action).apply {
            setPackage(pkg)
            amapReceiverComponent(context, pkg)?.let { component = it }
        }
    }

    /** 地图类 URI 是否可解析；用于导航前做能力判断。 */
    fun canOpenUri(context: Context, pkg: String, uri: String, withCategory: Boolean = false): Boolean {
        if (!isInstalled(context, pkg)) return false
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            setPackage(pkg)
            if (withCategory) addCategory(Intent.CATEGORY_DEFAULT)
        }
        return runCatching {
            context.packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY) != null ||
                context.packageManager.queryIntentActivities(i, 0).isNotEmpty()
        }.getOrDefault(false)
    }

    /**
     * 发现设备上已安装的地图应用（返回包名，顺序尽量稳定）。
     * 覆盖：
     * - 声明 CATEGORY_APP_MAPS 的应用；
     * - 能处理 geo: 坐标的地图；
     * - 声明高德车机版广播 Receiver 的应用（含改包名的高德车机版）；
     * - 能处理 androidauto:// / baidumap:// 的应用。
     */
    fun discoverPackages(context: Context): List<String> {
        val pm = context.packageManager
        val pkgs = LinkedHashSet<String>()
        fun addFromActivities(intent: Intent) {
            runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList()).forEach { ri ->
                val pkg = ri.activityInfo?.packageName
                if (!pkg.isNullOrBlank() && pkg != context.packageName) pkgs.add(pkg)
            }
        }
        addFromActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MAPS))
        addFromActivities(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=0,0")))
        addFromActivities(
            Intent(Intent.ACTION_VIEW, Uri.parse("androidauto://rootmap?sourceApplication=NUI"))
        )
        addFromActivities(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse("baidumap://map/direction?destination=0,0&mode=driving")
            )
        )
        runCatching {
            pm.queryBroadcastReceivers(Intent(ACTION_AMAP_RECV), 0)
        }.getOrDefault(emptyList()).forEach { ri ->
            val pkg = ri.activityInfo?.packageName
            if (!pkg.isNullOrBlank() && pkg != context.packageName) pkgs.add(pkg)
        }
        // 兜底：扫描所有已安装应用，按应用名/包名特征补充地图应用。
        // 改包名高德如果精简了 CATEGORY_APP_MAPS/geo:// 等 Manifest 声明，仍能在这里被找到。
        runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList()).forEach { app ->
            val pkg = app.packageName ?: return@forEach
            if (pkg == context.packageName || pkgs.contains(pkg)) return@forEach
            val label = runCatching { pm.getApplicationLabel(app).toString() }.getOrNull() ?: ""
            if (looksLikeMapApp(label, pkg)) pkgs.add(pkg)
        }
        return pkgs.filter { it != context.packageName }.sortedWith(
            compareByDescending<String> { isAmapCompatible(context, it) }
                .thenBy { label(context, it) ?: it }
                .thenBy { it }
        )
    }

    fun findFirstMapPackage(context: Context): String? =
        discoverPackages(context).firstOrNull { resolveLaunchIntent(context, it) != null }
}
