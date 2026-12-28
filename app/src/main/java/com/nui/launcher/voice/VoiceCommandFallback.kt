package com.nui.launcher.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.nui.launcher.AutoReturn
import com.nui.launcher.NuiToast
import com.nui.launcher.car.CarProps
import com.nui.launcher.nav.AmapKeywordNav
import com.nui.launcher.nav.NavHost

/**
 * 语音指令的进程级兜底执行器。
 *
 * 正常路径是 MainActivity 通过 [VoiceAssistBus] 收指令再执行；但导航中高德占前台时，
 * NUI 的 MainActivity 可能不在栈里（只剩无障碍服务在跑），这时没有任何监听者，
 * 指令会被解析出来却没人执行。服务检测到"无人接收"就转到这里，保证导航/打开应用仍可用。
 *
 * 只做导航与打开应用两类，车身控制等本来就不由 NUI 接管。
 */
object VoiceCommandFallback {
    private const val TAG = "NuiVoiceFallback"
    private const val PREFS = "nui_nav"
    private const val KEY_HOME = "home"
    private const val KEY_COMPANY = "company"
    private const val KEY_APP = "nav_app"
    private const val APP_AMAP = "com.autonavi.amapauto"
    private const val APP_BAIDU = "com.baidu.BaiduMap"
    private const val ACTION_RECV = "AUTONAVI_STANDARD_BROADCAST_RECV"
    private const val AMAP_AUTO_RECEIVER =
        "com.autonavi.amapauto.adapter.internal.AmapAutoBroadcastReceiver"
    private const val KEY_TYPE_NAVI_PLAN = 10007
    private const val AMAP_PREPARE_MS = 3000L
    private const val AMAP_RETURN_MS = 12000L

    private val handler = Handler(Looper.getMainLooper())
    private var amapNav: AmapKeywordNav? = null

    fun execute(context: Context, command: VoiceCommand) {
        val app = context.applicationContext
        Log.i(TAG, "execute (no desktop activity): $command")
        when (command) {
            VoiceCommand.NaviHome -> naviSpecial(app, "home", "回家")
            VoiceCommand.NaviCompany -> naviSpecial(app, "crop", "去公司")
            is VoiceCommand.NaviSearch -> search(app, command.dest)
            VoiceCommand.NaviStop -> NavHost.stopNavigation(app)
            is VoiceCommand.OpenApp -> VoiceAppLauncher.launch(app, command.name)
            VoiceCommand.OpenLauncherSettings -> {
                val intent = Intent(app, com.nui.launcher.MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                    putExtra(com.nui.launcher.MainActivity.EXTRA_OPEN_SETTINGS, true)
                }
                runCatching { app.startActivity(intent) }
                    .onFailure { Log.w(TAG, "打开桌面设置失败: ${it.message}") }
            }
            VoiceCommand.SummerMode -> {
                CarProps.armSummerMode(app)
                NuiToast.show(app, "夏天模式已开启：下次锁车四窗留缝（仅一次）", Toast.LENGTH_LONG)
            }
            is VoiceCommand.MusicSearch -> VoiceMusicSearch.search(app, command.query)
            is VoiceCommand.MusicPlay -> VoiceMusicSearch.playIfNotPlaying(app)
        }
    }

    // ---------------- 导航 ----------------

    /** 回家/去公司：有存储坐标走 10007 路线规划，否则用高德自己保存的家庭/公司地址 */
    private fun naviSpecial(ctx: Context, dest: String, label: String) {
        val app = preferredMap(ctx)
        if (!installed(ctx, app)) {
            NuiToast.show(ctx, "未安装导航地图", Toast.LENGTH_LONG)
            return
        }
        if (app == APP_BAIDU) {
            launchPackage(ctx, APP_BAIDU)
            return
        }
        val target = loadTarget(ctx, if (dest == "home") KEY_HOME else KEY_COMPANY)
        if (target != null) {
            planAmap(ctx, target.first, target.second, target.third)
            return
        }
        val uri = "androidauto://navi2SpecialDest?sourceApplication=NUI&dest=$dest"
        if (startUri(ctx, uri, APP_AMAP, withCategory = true)) {
            NuiToast.show(ctx, "已发起$label", Toast.LENGTH_SHORT)
            returnToDesktop(ctx, 4000L)
            return
        }
        launchPackage(ctx, APP_AMAP)
        handler.postDelayed({
            if (startUri(ctx, uri, APP_AMAP, withCategory = true)) {
                NuiToast.show(ctx, "已发起$label", Toast.LENGTH_SHORT)
                returnToDesktop(ctx, 4000L)
            } else {
                NuiToast.show(ctx, "导航失败，请在高德中手动发起", Toast.LENGTH_LONG)
            }
        }, AMAP_PREPARE_MS)
    }

    /** 关键字搜索 → 10007 路线规划（带倒计时，结束后自动导航） */
    private fun search(ctx: Context, keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val app = preferredMap(ctx)
        if (!installed(ctx, app)) {
            NuiToast.show(ctx, "未安装导航地图", Toast.LENGTH_LONG)
            return
        }
        if (app == APP_BAIDU) {
            val uri = "baidumap://map/place/search?query=${Uri.encode(kw)}&src=com.nui.launcher"
            if (!startUri(ctx, uri, APP_BAIDU)) launchPackage(ctx, APP_BAIDU)
            return
        }
        val nav = amapNav ?: AmapKeywordNav(
            context = ctx,
            handler = handler,
            onNavigating = { name ->
                NuiToast.show(ctx, "开始导航至$name", Toast.LENGTH_SHORT)
                returnToDesktop(ctx, 1200L)
            },
            onFailed = { name ->
                NuiToast.show(ctx, "没能确认「$name」导航是否开始，请在导航中查看", Toast.LENGTH_LONG)
            },
            launchMapUi = { launchPackage(ctx, APP_AMAP) },
        ).also { amapNav = it }
        nav.navigate(kw)
    }

    /** 有坐标：拉起高德预热后发 10007；等不到 STATE=8 也按倒计时结束回桌面 */
    private fun planAmap(ctx: Context, name: String, lat: Double, lon: Double) {
        if (!installed(ctx, APP_AMAP)) {
            NuiToast.show(ctx, "未安装高德地图", Toast.LENGTH_LONG)
            return
        }
        launchPackage(ctx, APP_AMAP)
        handler.postDelayed({
            val i = Intent(ACTION_RECV).apply {
                component = ComponentName(APP_AMAP, AMAP_AUTO_RECEIVER)
                setPackage(APP_AMAP)
                putExtra("KEY_TYPE", KEY_TYPE_NAVI_PLAN)
                putExtra("EXTRA_DNAME", name)
                putExtra("EXTRA_DLAT", lat)
                putExtra("EXTRA_DLON", lon)
                putExtra("ENTRY_LAT", lat)
                putExtra("ENTRY_LON", lon)
                putExtra("EXTRA_DEV", 0)
                putExtra("EXTRA_M", -1)
                putExtra("SOURCE_APP", "NUI")
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            }
            runCatching { ctx.sendBroadcast(i) }
                .onFailure { Log.w(TAG, "发送 10007 失败: ${it.message}") }
            Log.i(TAG, "路线规划导航(10007): $name")
            NuiToast.show(ctx, "导航至$name", Toast.LENGTH_SHORT)
            returnToDesktop(ctx, AMAP_RETURN_MS)
        }, AMAP_PREPARE_MS)
    }

    // ---------------- 工具 ----------------

    private fun preferredMap(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getString(KEY_APP, null) ?: when {
            installed(ctx, APP_AMAP) -> APP_AMAP
            installed(ctx, APP_BAIDU) -> APP_BAIDU
            else -> APP_AMAP
        }
    }

    private fun installed(ctx: Context, pkg: String): Boolean =
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    /** 存储格式：label\nlat\nlon（与 NavHost 一致） */
    private fun loadTarget(ctx: Context, key: String): Triple<String, Double, Double>? {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null)
            ?: return null
        val parts = raw.split('\n')
        if (parts.size < 3) return null
        val lat = parts[1].toDoubleOrNull() ?: return null
        val lon = parts[2].toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (lat == 0.0 && lon == 0.0) return null
        return Triple(parts[0], lat, lon)
    }

    private fun startUri(ctx: Context, uri: String, pkg: String, withCategory: Boolean = false): Boolean {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            setPackage(pkg)
            if (withCategory) addCategory(Intent.CATEGORY_DEFAULT)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        AutoReturn.onUserLaunchedExternal()
        return runCatching { ctx.startActivity(i) }.isSuccess
    }

    private fun launchPackage(ctx: Context, pkg: String) {
        AutoReturn.onUserLaunchedExternal()
        if (pkg == APP_AMAP) {
            val fill = Intent().apply {
                component = ComponentName(pkg, "com.autonavi.auto.remote.fill.UsbFillActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { ctx.startActivity(fill) }.isSuccess) return
        }
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return
        runCatching { ctx.startActivity(i) }
    }

    /** 用 HOME intent 把 NUI 带回桌面页，并强制切 page0；由 AutoReturn 守护重试 */
    private fun returnToDesktop(ctx: Context, delayMs: Long) {
        AutoReturn.schedule(ctx, delayMs, forceDesktop = true)
    }
}
