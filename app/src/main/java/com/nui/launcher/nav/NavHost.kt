package com.nui.launcher.nav

import com.nui.launcher.AutoReturn
import com.nui.launcher.NuiToast

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import com.nui.launcher.R
import com.nui.launcher.voice.NuiTts
import com.nui.launcher.voice.VoiceAssistBus

/**
 * 右侧导航按钮：回家 / 公司。
 *
 * 双模式：
 *
 * - 默认（未设直达坐标）：点击 → 用 `androidauto://navi2SpecialDest?dest=home/crop` URI
 *   直接触发高德车机版一键回家/去公司（需 CATEGORY_DEFAULT，用户真机验证成功）。
 *   高德使用其已保存的家/公司地址自动规划路线并倒计时导航。
 * - 可选（长按设置过直达坐标）：点击 → 用 10007 广播传入坐标直接导航。
 *
 * 长按 → 设置/清除直达坐标、切换导航地图。
 *
 * 悬浮地图处理：弹任何对话框前隐藏高德浮窗，关闭后恢复（同 MusicHost 模式）。
 */
class NavHost(
    private val context: Context,
    private val homeContainer: View,
    private val companyContainer: View,
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 弹出对话框前隐藏悬浮地图，关闭后恢复（由外部注入，与 MusicHost 同模式） */
    var onHideFloat: (() -> Unit)? = null
    var onShowFloat: (() -> Unit)? = null
    /** 语音导航候选流程占用状态变化（开始搜索/显示弹窗/选中或取消） */
    var onPickerActiveChanged: ((Boolean) -> Unit)? = null
    /** 候选地点已选中、即将发起导航（用于取消地图自动启动倒计时，避免导航中被拉回桌面） */
    var onDestinationPicked: (() -> Unit)? = null
    // 菜单→子对话框链：菜单关闭时若子对话框将接管，则不恢复浮窗
    private var followUpPending = false
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private data class NavBtn(
        val container: View,
        val icon: ImageView,
        val label: TextView,
        val key: String,
        val default: NavTarget,
        val iconRes: Int,
    )

    /** 播报"正在发起回家的导航"这一类文案时，记下到底是谁调进来的（排查误触发） */
    private fun caller(): String {
        val st = Throwable().stackTrace
        return st.drop(1).take(4).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
    }

    private lateinit var homeBtn: NavBtn
    private lateinit var companyBtn: NavBtn

    // 语音导航候选列表：搜索结果在弹窗未显示前先缓存在这里
    private var pickerDialog: DestinationPickerDialog? = null
    private var pickerGeneration = 0
    private var pickerCompleted = false
    private var pickerFavorites: List<NavPoi> = emptyList()
    private var pickerGlobal: List<NavPoi> = emptyList()
    private var pickerFavoritesSet = false
    private var pickerGlobalSet = false
    private var pickerSearchDone = false
    private var pickerHasAny = false
    /** 已识别导航关键字、候选界面尚未显示（等语音退出/等高德浮窗关闭）期间也保持浮窗隐藏 */
    private var pickerPending = false
    private var pickerShowScheduled = false

    /** 语音「导航到XX」：10023 搜索 → 10007 路线规划（带倒计时，结束后自动导航） */
    private val amapKeywordNav by lazy {
        AmapKeywordNav(
            context = context,
            handler = handler,
            onNavigating = { name ->
                NuiTts(context).speak("开始为您导航到$name")
                NuiToast.show(context, "开始导航至$name", Toast.LENGTH_SHORT)
                returnToNui(1200L)
            },
            onFailed = { kw ->
                NuiToast.show(context, "没能确认「$kw」导航是否开始，请在导航中查看", Toast.LENGTH_LONG)
            },
            launchMapUi = { launchApp(APP_AMAP) },
        )
    }

    fun start() {
        homeBtn = NavBtn(
            homeContainer,
            homeContainer.findViewById(R.id.navIconHome),
            homeContainer.findViewById(R.id.navLabelHome),
            KEY_HOME, DEFAULT_HOME, R.drawable.ic_nav_home,
        )
        companyBtn = NavBtn(
            companyContainer,
            companyContainer.findViewById(R.id.navIconCompany),
            companyContainer.findViewById(R.id.navLabelCompany),
            KEY_COMPANY, DEFAULT_COMPANY, R.drawable.ic_nav_company,
        )
        bind(homeBtn)
        bind(companyBtn)
        amapKeywordNav.start()
    }

    /** 页面销毁时注销广播：MainActivity 实例可能被回收重建，漏注销会让一个广播被处理多次
     *  （实测症状：一次语音导航触发两遍导航广播、两遍"退回结果列表"）。 */
    fun stop() {
        closeDestinationPicker(cancelSearch = true, restoreFloat = false)
        amapKeywordNav.stop()
    }

    /** 候选地点界面是否正在显示（MainActivity 用来避免把悬浮地图又恢复到弹窗上面） */
    fun isDestinationPickerShowing(): Boolean = pickerDialog?.isShowing == true

    /** 候选流程是否处于占用状态（从识别关键字、等待显示到弹窗显示/关闭为止） */
    fun isDestinationPickerActive(): Boolean =
        pickerPending || pickerShowScheduled || pickerDialog?.isShowing == true

    private var lastPickerActiveNotified = false
    /** 候选流程占用状态变化时通知外部（用于暂停/恢复自动启动倒计时） */
    private fun notifyPickerActiveChanged() {
        val active = isDestinationPickerActive()
        if (active == lastPickerActiveNotified) return
        lastPickerActiveNotified = active
        runCatching { onPickerActiveChanged?.invoke(active) }
    }

    /** 一键回家（按钮/方向盘共用）：有坐标走坐标导航，无坐标走 naviSpecial */
    fun naviHome() {
        Log.i(TAG, "naviHome() 调用者=${caller()}")
        NuiTts(context).speak("正在发起回家的导航")
        loadTarget(KEY_HOME)?.let { startNavigation(it) } ?: naviSpecial(DEST_HOME)
    }

    /** 一键去公司（按钮/方向盘共用） */
    fun naviCompany() {
        Log.i(TAG, "naviCompany() 调用者=${caller()}")
        NuiTts(context).speak("正在发起往公司的导航")
        loadTarget(KEY_COMPANY)?.let { startNavigation(it) } ?: naviSpecial(DEST_COMPANY)
    }

    /** 结束当前导航（语音指令「结束导航 / 关闭导航」使用）：高德官方广播 10010 */
    fun naviStop() {
        Log.i(TAG, "naviStop() 调用者=${caller()}")
        stopNavigation(context)
    }

    /** 当前绑定的地图是否走本地候选地点界面（非百度地图）。 */
    fun willShowKeywordPicker(): Boolean = preferredApp() != APP_BAIDU

    /**
     * 关键词导航（语音指令「导航到XX」使用）。
     *
     * 高德：同时搜索收藏夹（11002）和全局地点（10023 → 10042），退出语音界面回到 NUI 后
     * 弹出候选列表（收藏夹优先、全局在后），默认选中第一项，5 秒不动自动导航；
     * 方向盘 274/275 可上下选择，也可滑动/点击。
     *
     * @param showPicker false 时走旧行为：直接取第一个结果发起导航（续航提醒使用）。
     */
    fun naviKeyword(keyword: String, showPicker: Boolean = true) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val app = preferredApp()
        if (!installedApp(app)) {
            NuiToast.show(context, "未安装 ${mapAppName(app)}", Toast.LENGTH_LONG)
            return
        }
        if (app == APP_BAIDU) {
            val uri = "baidumap://map/place/search?query=${Uri.encode(kw)}&src=com.nui.launcher"
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                .setPackage(APP_BAIDU)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(i) }.isSuccess) {
                NuiToast.show(context, "正在搜索 $kw", Toast.LENGTH_SHORT)
            } else {
                launchApp(APP_BAIDU)
            }
            return
        }
        NuiTts(context).speak("正在为您搜索$kw")
        NuiToast.show(context, "正在识别目的地…", Toast.LENGTH_SHORT)
        if (showPicker) startKeywordPicker(kw) else startDirectKeywordNavigation(kw)
    }

    /** 搜索结果弹候选列表：先缓存，等语音助手退出、回到 NUI 后再显示。 */
    private fun startKeywordPicker(kw: String) {
        closeDestinationPicker(cancelSearch = true, restoreFloat = false)
        pickerGeneration++
        val gen = pickerGeneration
        pickerPending = true
        pickerCompleted = false
        pickerFavorites = emptyList()
        pickerGlobal = emptyList()
        pickerFavoritesSet = false
        pickerGlobalSet = false
        pickerSearchDone = false
        pickerHasAny = false
        notifyPickerActiveChanged()

        // 先收起当前绑定的外部地图浮窗（如高德），避免它压在稍后出现的候选界面之上
        onHideFloat?.invoke()
        amapKeywordNav.search(kw, object : AmapKeywordNav.SearchListener {
            override fun onFavorites(items: List<NavPoi>) {
                if (gen != pickerGeneration || pickerCompleted) return
                pickerFavorites = items
                pickerFavoritesSet = true
                pickerDialog?.updateFavorites(items)
            }

            override fun onGlobal(items: List<NavPoi>) {
                if (gen != pickerGeneration || pickerCompleted) return
                pickerGlobal = items
                pickerGlobalSet = true
                pickerDialog?.updateGlobal(items)
            }

            override fun onComplete(hasAny: Boolean) {
                if (gen != pickerGeneration || pickerCompleted) return
                pickerSearchDone = true
                pickerHasAny = hasAny
                if (!hasAny) {
                    NuiToast.show(context, "未找到「$kw」相关地点", Toast.LENGTH_LONG)
                }
                pickerDialog?.finishSearch(hasAny)
            }
        })
        tryShowDestinationPicker(gen, kw, 0L)
    }

    private fun tryShowDestinationPicker(gen: Int, kw: String, waitedMs: Long) {
        if (gen != pickerGeneration || pickerCompleted || pickerShowScheduled || pickerDialog?.isShowing == true) return
        // 等语音助手窗口真正退出再弹，避免被语音界面盖住；最多等 6 秒
        if (VoiceAssistBus.active && waitedMs < 6000L) {
            handler.postDelayed({ tryShowDestinationPicker(gen, kw, waitedMs + 100L) }, 100L)
            return
        }
        showDestinationPicker(gen, kw)
    }

    private fun showDestinationPicker(gen: Int, kw: String) {
        if (gen != pickerGeneration || pickerCompleted) return
        onHideFloat?.invoke()
        pickerShowScheduled = true
        notifyPickerActiveChanged()
        // 外部地图浮窗（高德）的关闭是跨进程广播，先隐藏再等一小会儿让浮窗真正退出，
        // 然后才显示候选界面，避免弹窗被更高层级的悬浮窗盖住。
        handler.postDelayed({
            pickerShowScheduled = false
            notifyPickerActiveChanged()
            if (gen != pickerGeneration || pickerCompleted) return@postDelayed
            lateinit var dlg: DestinationPickerDialog
            dlg = DestinationPickerDialog(
                context = context,
                keyword = kw,
                onPick = { poi -> onPickerPicked(gen, poi) },
                onCancel = { onPickerCancelled(gen) },
            )
            pickerDialog = dlg
            dlg.show()
            if (pickerFavoritesSet) dlg.updateFavorites(pickerFavorites)
            if (pickerGlobalSet) dlg.updateGlobal(pickerGlobal)
            if (pickerSearchDone) dlg.finishSearch(pickerHasAny)
            Log.i(TAG, "显示目的地候选界面: keyword=$kw fav=${pickerFavorites.size} global=${pickerGlobal.size} done=$pickerSearchDone")
        }, PICKER_HIDE_FLOAT_SETTLE_MS)
    }

    private fun onPickerPicked(gen: Int, poi: NavPoi) {
        if (gen != pickerGeneration || pickerCompleted) return
        pickerCompleted = true
        pickerGeneration++
        pickerPending = false
        pickerShowScheduled = false
        pickerDialog = null
        runCatching { onDestinationPicked?.invoke() }
        notifyPickerActiveChanged()
        Log.i(TAG, "候选列表选中: ${poi.name} source=${poi.source} distance=${poi.distanceMeters} address=${poi.address}")
        NuiToast.show(context, "正在导航至${poi.name}", Toast.LENGTH_SHORT)
        // 导航结束后由 onNavigating 的 returnToNui 恢复浮窗，这里保持浮窗隐藏
        amapKeywordNav.navigateTo(poi)
    }

    private fun onPickerCancelled(gen: Int) {
        if (gen != pickerGeneration || pickerCompleted) return
        closeDestinationPicker(cancelSearch = true, restoreFloat = true)
    }

    private fun closeDestinationPicker(cancelSearch: Boolean, restoreFloat: Boolean) {
        pickerGeneration++
        pickerCompleted = true
        pickerPending = false
        pickerShowScheduled = false
        val dlg = pickerDialog
        pickerDialog = null
        notifyPickerActiveChanged()
        if (dlg != null) runCatching { dlg.dismiss() }
        if (cancelSearch) amapKeywordNav.cancelSearch()
        if (restoreFloat) onShowFloat?.invoke()
    }

    /** 旧行为：不弹候选界面，直接取第一个结果导航（续航不足提醒等场景）。 */
    private fun startDirectKeywordNavigation(kw: String) {
        var favorites: List<NavPoi> = emptyList()
        var global: List<NavPoi> = emptyList()
        amapKeywordNav.search(kw, object : AmapKeywordNav.SearchListener {
            override fun onFavorites(items: List<NavPoi>) {
                favorites = items
            }

            override fun onGlobal(items: List<NavPoi>) {
                global = items
            }

            override fun onComplete(hasAny: Boolean) {
                val first = favorites.firstOrNull() ?: global.firstOrNull()
                if (first != null) {
                    NuiToast.show(context, "正在导航至${first.name}", Toast.LENGTH_SHORT)
                    amapKeywordNav.navigateTo(first)
                } else {
                    NuiToast.show(context, "未找到「$kw」相关地点", Toast.LENGTH_LONG)
                }
            }
        })
    }



    /** 绑定按钮：有坐标→10007 广播导航；无坐标→navi2SpecialDest?dest=home/crop 一键导航。 */
    private fun bind(b: NavBtn) {
        b.icon.setImageResource(b.iconRes)
        val t = loadTarget(b.key)
        if (t == null) {
            // 未设坐标：用 navi2SpecialDest?dest=home/crop 直接触发高德已保存的家/公司地址
            b.label.text = b.default.label
        } else {
            // 有坐标：10007 广播直接导航
            b.label.text = t.label
        }
        // 点击统一走 naviHome/naviCompany（内部按是否设坐标选择导航方式），并播报语音
        b.container.setOnClickListener {
            if (b.key == KEY_HOME) naviHome() else naviCompany()
        }
        b.container.setOnLongClickListener { editTarget(b, t ?: b.default); true }
    }

    /** 校验并加载坐标：lat/lon 必须在有效范围内，否则视为无效（避免"路线获取失败"）。 */
    private fun loadTarget(key: String): NavTarget? {
        val raw = prefs.getString(key, null) ?: return null
        val p = raw.split('\n')
        if (p.size < 3) return null
        val label = p[0]
        val lat = p[1].toDoubleOrNull() ?: return null
        val lon = p[2].toDoubleOrNull() ?: return null
        // 有效范围：纬度 [-90, 90]，经度 [-180, 180]，且不能是 (0,0)（默认占位）
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (lat == 0.0 && lon == 0.0) return null
        return NavTarget(label, lat, lon)
    }

    /** 发送 10007 直接导航广播（高德车机版 AmapAuto 标准协议，真机验证成功）。
     *  参数名严格按官方文档：EXTRA_DLAT/EXTRA_DLON/EXTRA_DNAME/EXTRA_DEV/EXTRA_M/ENTRY_LAT/ENTRY_LON。
     *  返回 true 表示广播投递成功。 */
    private fun sendNaviBroadcast(t: NavTarget): Boolean {
        val intent = Intent(ACTION_RECV).apply {
            component = ComponentName(APP_AMAP, AMAP_AUTO_RECEIVER)
            setPackage(APP_AMAP)
            putExtra("KEY_TYPE", KEY_TYPE_NAVI)           // 10007
            putExtra("EXTRA_DNAME", t.label)             // 终点名称
            putExtra("EXTRA_DLAT", t.lat)                 // 终点纬度 (double)
            putExtra("EXTRA_DLON", t.lon)                 // 终点经度 (double)
            putExtra("ENTRY_LAT", t.lat)                  // 到达点纬度
            putExtra("ENTRY_LON", t.lon)                  // 到达点经度
            putExtra("EXTRA_DEV", 0)                       // 0=gcj02 已加密
            putExtra("EXTRA_M", -1)                       // -1=默认规划策略
            putExtra("SOURCE_APP", "NUI")
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        return runCatching { context.sendBroadcast(intent) }.isSuccess
    }

    /** 一键回家/公司：用 navi2SpecialDest?dest=home/crop URI（用户真机验证成功）。
     *  发起导航后延迟 4s 自动返回 NUI，高德浮窗恢复显示导航画面。
     *  需加 CATEGORY_DEFAULT，否则高德不响应。百度不支持，直接打开主界面。 */
    private fun naviSpecial(dest: String) {
        val app = preferredApp()
        if (!installedApp(app)) {
            NuiToast.show(context, "未安装 ${mapAppName(app)}", Toast.LENGTH_LONG)
            return
        }
        if (app == APP_BAIDU) { launchApp(APP_BAIDU); return }

        val label = if (dest == DEST_HOME) "回家" else "去公司"
        val uri = "androidauto://navi2SpecialDest?sourceApplication=NUI&dest=$dest"
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            setPackage(APP_AMAP)
            addCategory(Intent.CATEGORY_DEFAULT)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(i) }.isSuccess) {
            NuiToast.show(context, "已发起$label", Toast.LENGTH_SHORT)
            returnToNui(4000L)
        } else {
            // 兜底：启动高德后再试一次，成功后同样返回 NUI
            launchApp(APP_AMAP)
            handler.postDelayed({
                if (runCatching { context.startActivity(i) }.isSuccess) {
                    NuiToast.show(context, "已发起$label", Toast.LENGTH_SHORT)
                    returnToNui(4000L)
                } else {
                    val mapUri = "androidauto://rootmap?sourceApplication=NUI"
                    val mapI = Intent(Intent.ACTION_VIEW, Uri.parse(mapUri))
                        .setPackage(APP_AMAP)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(mapI) }
                    NuiToast.show(context, "${label}失败，请在高德中手动发起", Toast.LENGTH_LONG)
                }
            }, 3000L)
        }
    }

    /** 发起导航后延迟返回 NUI，并恢复高德浮窗（用户可在悬浮窗看到导航画面）。
     *  带 [EXTRA_BACK_DESKTOP] 标记：无论从哪页发起（如负一屏），返回后强制切到桌面页——
     *  导航卡/悬浮地图都在桌面页，停在负一屏看不到导航状态。
     *  自动返回交给 [AutoReturn] 守护：高德冷启动晚于首次 HOME 时会持续重试拉回。 */
    private fun returnToNui(delayMs: Long) {
        AutoReturn.schedule(
            context = context,
            delayMs = delayMs,
            forceDesktop = true,
            onDone = {
                // 回 NUI 后恢复浮窗，高德在后台继续导航
                handler.postDelayed({ onShowFloat?.invoke() }, 500L)
            },
        )
    }

    /** 坐标导航：高德首选 10007 广播（真机验证成功），URI 方式在车机版上无效仅作兜底。百度用 URI。 */
    private fun startNavigation(t: NavTarget) {
        val app = preferredApp()
        if (!installedApp(app)) {
            NuiToast.show(context, "未安装 ${mapAppName(app)}，长按按钮可切换", Toast.LENGTH_LONG)
            return
        }
        when (app) {
            APP_AMAP -> startAmapNav(t)
            APP_BAIDU -> {
                val uri = "baidumap://map/direction?destination=${t.lat},${t.lon}" +
                    "&destination_name=${Uri.encode(t.label)}&coord_type=gcj02&mode=driving&src=com.nui.launcher"
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                    .setPackage(APP_BAIDU)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(i) }
                    .onFailure { launchApp(app) }
            }
        }
    }

    /** 高德车机版坐标导航：10007 广播为主（真机验证成功→路线规划+5s倒计时自动导航），
     *  发起后延迟返回 NUI 恢复浮窗。URI 方式仅兜底。 */
    private fun startAmapNav(t: NavTarget) {
        // 首选：10007 直接导航广播（需高德在前台，先启动预热）
        launchApp(APP_AMAP)
        handler.postDelayed({
            if (sendNaviBroadcast(t)) {
                NuiToast.show(context, "导航至${t.label}", Toast.LENGTH_SHORT)
                returnToNui(5000L)
            } else {
                // 兜底①：androidauto://navi URI（车机版实测无效，保留兜底）
                val naviUri = "androidauto://navi?sourceApplication=NUI" +
                    "&lat=${t.lat}&lon=${t.lon}&poiname=${Uri.encode(t.label)}&dev=0"
                val naviIntent = Intent(Intent.ACTION_VIEW, Uri.parse(naviUri))
                    .setPackage(APP_AMAP)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { context.startActivity(naviIntent) }.isSuccess) {
                    NuiToast.show(context, "导航至${t.label}", Toast.LENGTH_SHORT)
                    returnToNui(5000L)
                    return@postDelayed
                }

                // 兜底②：androidauto://route URI
                val routeUri = "androidauto://route?sourceApplication=NUI" +
                    "&dlat=${t.lat}&dlon=${t.lon}&dname=${Uri.encode(t.label)}&dev=0&m=0"
                val routeIntent = Intent(Intent.ACTION_VIEW, Uri.parse(routeUri))
                    .setPackage(APP_AMAP)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { context.startActivity(routeIntent) }.isSuccess) {
                    NuiToast.show(context, "导航至${t.label}", Toast.LENGTH_SHORT)
                    returnToNui(5000L)
                    return@postDelayed
                }

                // 兜底③：rootmap 打开主图
                val mapUri = "androidauto://rootmap?sourceApplication=NUI"
                val mapI = Intent(Intent.ACTION_VIEW, Uri.parse(mapUri))
                    .setPackage(APP_AMAP)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(mapI) }
                NuiToast.show(context, "导航失败，请在高德中手动发起", Toast.LENGTH_LONG)
            }
        }, 3000L)
    }

    private fun launchApp(pkg: String) {
        if (pkg == APP_AMAP) {
            // 高德车机版：优先用 UsbFillActivity（官方推荐启动入口，第三方调用更可靠）
            val fillI = Intent().apply {
                component = ComponentName(pkg, "com.autonavi.auto.remote.fill.UsbFillActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(fillI) }.isSuccess) return
        }
        val i = context.packageManager.getLaunchIntentForPackage(pkg) ?: run {
            NuiToast.show(context, "无法启动 ${mapAppName(pkg)}", Toast.LENGTH_SHORT)
            return
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(i) }
            .onFailure { NuiToast.show(context, "无法启动 ${mapAppName(pkg)}", Toast.LENGTH_SHORT) }
    }

    private fun installedApp(pkg: String): Boolean =
        runCatching { context.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    private fun preferredApp(): String {
        var app = prefs.getString(KEY_APP, null)
        if (app == null) {
            app = when {
                installedApp(APP_AMAP) -> APP_AMAP
                installedApp(APP_BAIDU) -> APP_BAIDU
                else -> APP_AMAP
            }
            prefs.edit { putString(KEY_APP, app) }
        }
        return app
    }

    /** 长按菜单：设置/清除直达坐标、切换地图。 */
    private fun editTarget(b: NavBtn, current: NavTarget) {
        val hasCoords = prefs.contains(b.key)
        val items = mutableListOf(
            "设置直达坐标（可选，一键导航）",
            "切换地图（当前: ${mapAppName(preferredApp())}）",
        )
        if (hasCoords) items.add("清除坐标")
        onHideFloat?.invoke()
        followUpPending = false
        val d = AlertDialog.Builder(context)
            .setTitle(b.default.label)
            .setItems(items.toTypedArray()) { _, which ->
                followUpPending = true
                when (which) {
                    0 -> showEditDialog(b, current)
                    1 -> showAppPicker()
                    2 -> {
                        followUpPending = false // 不弹子对话框，直接恢复浮窗
                        prefs.edit { remove(b.key) }
                        bind(b)
                        NuiToast.show(context, "已清除坐标", Toast.LENGTH_SHORT)
                    }
                }
            }.create()
        d.setOnDismissListener { if (!followUpPending) onShowFloat?.invoke() }
        d.show()
    }

    private fun showEditDialog(b: NavBtn, current: NavTarget = b.default) {
        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }
        val etName = EditText(context).apply { hint = "名称（如：家）"; setText(current.label) }
        val etLat = EditText(context).apply {
            hint = "纬度（如 39.9042）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(if (current.lat == 0.0) "" else current.lat.toString())
        }
        val etLon = EditText(context).apply {
            hint = "经度（如 116.4074）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(if (current.lon == 0.0) "" else current.lon.toString())
        }
        wrap.addView(etName)
        wrap.addView(etLat)
        wrap.addView(etLon)
        onHideFloat?.invoke()
        val d = AlertDialog.Builder(context)
            .setTitle("设置直达坐标")
            .setMessage("设好后点击按钮将用坐标直达导航；留空清除则改用高德一键回家/去公司")
            .setView(wrap)
            .setPositiveButton("保存") { _, _ ->
                val name = etName.text.toString().trim().ifEmpty { current.label }
                val lat = etLat.text.toString().trim().toDoubleOrNull()
                val lon = etLon.text.toString().trim().toDoubleOrNull()
                if (lat == null || lon == null) {
                    NuiToast.show(context, "经纬度格式错误", Toast.LENGTH_SHORT)
                    return@setPositiveButton
                }
                prefs.edit { putString(b.key, "$name\n$lat\n$lon") }
                NuiToast.show(context, "已保存，点击将一键导航", Toast.LENGTH_SHORT)
                bind(b)
            }
            .setNegativeButton("取消", null)
            .create()
        d.setOnDismissListener { onShowFloat?.invoke() }
        d.show()
    }

    private fun showAppPicker() {
        val apps = mutableListOf<String>()
        if (installedApp(APP_AMAP)) apps.add(APP_AMAP)
        if (installedApp(APP_BAIDU)) apps.add(APP_BAIDU)
        if (apps.isEmpty()) {
            NuiToast.show(context, "未安装高德或百度地图", Toast.LENGTH_LONG)
            return
        }
        val labels = apps.map { mapAppName(it) }.toTypedArray()
        onHideFloat?.invoke()
        val d = AlertDialog.Builder(context)
            .setTitle("导航地图")
            .setItems(labels) { _, which ->
                prefs.edit { putString(KEY_APP, apps[which]) }
                NuiToast.show(context, "已切换为 ${labels[which]}", Toast.LENGTH_SHORT)
            }.create()
        d.setOnDismissListener { onShowFloat?.invoke() }
        d.show()
    }

    private fun mapAppName(pkg: String) = when (pkg) {
        APP_AMAP -> "高德地图"
        APP_BAIDU -> "百度地图"
        else -> pkg
    }

    private data class NavTarget(val label: String, val lat: Double, val lon: Double)

    companion object {
        private const val PICKER_HIDE_FLOAT_SETTLE_MS = 180L

        /** 返回 NUI 时强制切到桌面页（负一屏发起导航后返回必须落在桌面页） */
        const val EXTRA_BACK_DESKTOP = "nui_back_desktop"

        private const val TAG = "NUI.Nav"
        private const val PREFS = "nui_nav"
        private const val KEY_HOME = "home"
        private const val KEY_COMPANY = "company"
        private const val KEY_APP = "nav_app"
        const val APP_AMAP = "com.autonavi.amapauto"
        const val APP_BAIDU = "com.baidu.BaiduMap"
        // 高德车机版标准广播协议
        private const val ACTION_RECV = "AUTONAVI_STANDARD_BROADCAST_RECV"
        private const val AMAP_AUTO_RECEIVER =
            "com.autonavi.amapauto.adapter.internal.AmapAutoBroadcastReceiver"
        // 10007 = 直接导航（传入终点坐标+名称，真机验证成功：进入路线规划+5s倒计时自动开始导航）
        private const val KEY_TYPE_NAVI = 10007
        // 10010 = 结束导航（高德车机版官方控制接口，真机/测试验证成功）
        private const val KEY_TYPE_NAVI_STOP = 10010
        // navi2SpecialDest 正确参数：dest=home（回家）/ dest=crop（去公司）
        // 真机验证成功：am start -a VIEW -d "androidauto://navi2SpecialDest?sourceApplication=NUI&dest=home" -p com.autonavi.amapauto
        private const val DEST_HOME = "home"
        private const val DEST_COMPANY = "crop"
        // 旧 destType 参数已弃用（0~10 全指向同一终点）
        // 仅作为未设置时的标签占位，不再作为导航默认目的地
        private val DEFAULT_HOME = NavTarget("回家", 0.0, 0.0)
        private val DEFAULT_COMPANY = NavTarget("公司", 0.0, 0.0)

        /**
         * 给高德车机版发送结束导航广播（KEY_TYPE=10010）。
         * 桌面 Activity 不在（导航中停在高德）时，语音兜底路径也直接调用这里。
         */
        fun stopNavigation(context: Context, showToast: Boolean = true): Boolean {
            val installed = runCatching {
                context.packageManager.getPackageInfo(APP_AMAP, 0)
                true
            }.getOrDefault(false)
            if (!installed) {
                if (showToast) NuiToast.show(context, "未安装高德地图", Toast.LENGTH_LONG)
                return false
            }
            val intent = Intent(ACTION_RECV).apply {
                component = ComponentName(APP_AMAP, AMAP_AUTO_RECEIVER)
                setPackage(APP_AMAP)
                putExtra("KEY_TYPE", KEY_TYPE_NAVI_STOP)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            }
            val ok = runCatching { context.sendBroadcast(intent) }
                .onFailure { Log.w(TAG, "发送 10010 失败: ${it.message}") }
                .isSuccess
            Log.i(TAG, "结束导航(10010) 发送${if (ok) "成功" else "失败"}")
            if (showToast) {
                NuiToast.show(
                    context,
                    if (ok) "已结束导航" else "结束导航失败",
                    if (ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                )
            }
            return ok
        }
    }
}
