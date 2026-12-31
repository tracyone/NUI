package com.nui.launcher

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.nui.launcher.music.MusicHost
import com.nui.launcher.music.MusicListenerService
import com.nui.launcher.voice.VoiceAssist

/**
 * 首次安装后的设置引导：
 * - 逐项跳转系统页面完成默认桌面 / 悬浮窗 / 无障碍 / 音乐通知使用权授权，返回后自动刷新状态；
 * - 申请读取视频媒体权限（自带视频播放器需要）；
 * - 选择地图 App 与音乐 App；
 * - 单独控制“启动桌面后自动启动地图/音乐”，默认关闭，避免自动拉起的 App 干扰设置；
 * - 提供地图/音乐自动启动与返回桌面的时刻配置。
 */
class OnboardingDialog(context: Context) : Dialog(context) {

    companion object {
        private const val PREFS = "nui_onboarding"
        private const val KEY_DONE = "done"
        private const val KEY_VIDEO_PERM_ASKED = "video_perm_asked"
        const val REQ_VIDEO_PERMISSION = 1002

        fun shouldShow(context: Context): Boolean {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (sp.getBoolean(KEY_DONE, false)) return false
            // 旧版本升级（没有引导完成标记）且四项权限都已授权：直接视为已完成，避免打扰老用户
            if (isUpgradedInstall(context) && allPermissionsGranted(context)) {
                sp.edit().putBoolean(KEY_DONE, true).apply()
                return false
            }
            return true
        }

        fun markDone(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_DONE, true).apply()
        }

        /** 覆盖安装时 lastUpdateTime 会晚于 firstInstallTime；全新安装两者相同（留 60 秒容差） */
        private fun isUpgradedInstall(context: Context): Boolean = runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            pi.lastUpdateTime - pi.firstInstallTime > 60_000L
        }.getOrDefault(false)

        private fun allPermissionsGranted(context: Context): Boolean {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val homeResolved = context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            val isHome = homeResolved?.activityInfo?.packageName == context.packageName
            val overlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
            val accessibility = VoiceAssist.isServiceEnabled(context)
            val expected = ComponentName(context, MusicListenerService::class.java)
            val listeners = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull().orEmpty()
            val hasNotification = listeners.split(':').any { entry ->
                if (entry.isBlank()) return@any false
                val cn = runCatching { ComponentName.unflattenFromString(entry) }.getOrNull()
                if (cn != null) {
                    cn.packageName == context.packageName && cn.className == expected.className
                } else {
                    entry == context.packageName || entry == expected.flattenToString()
                }
            }
            return isHome && overlay && accessibility && hasNotification
        }
    }

    /** 当前绑定地图名（由 MainActivity 注入） */
    var mapLabelProvider: (() -> String?)? = null
    /** 点击选择地图 App（由 MainActivity 注入，只切换绑定不启动地图） */
    var onPickMap: (() -> Unit)? = null
    /** 弹窗内任意触摸，用于重置桌面闲置计时 */
    var onUserTouch: (() -> Unit)? = null

    private val p = UiTheme.settingsPalette(context)
    private val density = context.resources.displayMetrics.density

    private data class PermissionItem(
        val status: TextView,
        val check: () -> Boolean,
        val open: () -> Unit,
    )

    private val permissionItems = mutableListOf<PermissionItem>()

    private lateinit var tvMapValue: TextView
    private lateinit var tvMusicValue: TextView
    private lateinit var tvMapAutoStatus: TextView
    private lateinit var tvMusicAutoStatus: TextView
    private lateinit var edMapLaunch: EditText
    private lateinit var edMapReturn: EditText
    private lateinit var edMusicLaunch: EditText
    private lateinit var edMusicReturn: EditText

    init {
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        setCancelable(false)
        setCanceledOnTouchOutside(false)
        buildUi()
        refresh()
    }

    private fun dp(v: Int): Int = (v * density).toInt()

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun buildUi() {
        val dm = context.resources.displayMetrics
        val root = FrameLayout(context).apply {
            setBackgroundColor(0xCC000000.toInt())
        }
        val cardW = minOf(dp(820), dm.widthPixels - dp(48))
        val cardH = dm.heightPixels - dp(48)
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(p.bg, 20)
            setPadding(dp(24), dp(18), dp(24), dp(18))
        }
        root.addView(
            card,
            FrameLayout.LayoutParams(cardW, cardH, Gravity.CENTER)
        )
        setContentView(root)

        val title = TextView(context).apply {
            text = "欢迎使用 NUI"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.label)
        }
        card.addView(title)
        card.addView(TextView(context).apply {
            text = "首次启动请完成以下设置。授权项会依次跳转系统页面，返回后会自动刷新状态；未完成的权限可稍后在设置中开启。"
            textSize = 13f
            setTextColor(p.value)
            setPadding(0, dp(4), 0, dp(4))
        })

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(6) }
            isVerticalScrollBarEnabled = true
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(2), dp(8))
        }
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(scroll)

        // ---------- 权限 ----------
        content.addView(sectionTitle("必要权限"))
        val permCard = sectionCard()
        content.addView(permCard)

        addPermissionRow(
            permCard,
            "设为默认桌面",
            "按 Home 键回到 NUI 桌面",
            { isDefaultHome() },
            { openDefaultHomeSettings() }
        )
        addPermissionRow(
            permCard,
            "显示在其他应用上层",
            "悬浮地图、音乐歌词等浮窗需要此权限",
            { isOverlayGranted() },
            { openOverlaySettings() }
        )
        addPermissionRow(
            permCard,
            "无障碍服务",
            "语音助手感知与窗口联动需要此权限",
            { VoiceAssist.isServiceEnabled(context) },
            { openAccessibilitySettings() }
        )
        addPermissionRow(
            permCard,
            "音乐通知使用权",
            "读取音乐播放状态、歌名与歌词",
            { isMusicNotificationAccessEnabled() },
            { openNotificationListenerSettings() }
        )
        addPermissionRow(
            permCard,
            "读取视频文件",
            "自带播放器浏览和播放本地视频需要此权限",
            { isVideoMediaPermissionGranted() },
            { requestVideoMediaPermission() }
        )

        // ---------- 地图 ----------
        content.addView(sectionTitle("地图"))
        val mapCard = sectionCard()
        content.addView(mapCard)
        tvMapValue = addPickerRow(mapCard, "地图 App", { onPickMap?.invoke() })
        addDivider(mapCard)
        tvMapAutoStatus = addToggleRow(mapCard, "启动桌面后自动启动地图") {
            UiTheme.setMapAutoLaunchEnabled(context, !UiTheme.mapAutoLaunchEnabled(context))
            refreshAutoLaunch()
        }
        addDivider(mapCard)
        edMapLaunch = addTimeRow(mapCard, "自动启动时刻（秒）", UiTheme.mapLaunchDelaySec(context)) {
            UiTheme.setMapLaunchDelaySec(context, it)
        }
        addDivider(mapCard)
        edMapReturn = addTimeRow(mapCard, "返回桌面时刻（秒）", UiTheme.mapReturnDelaySec(context)) {
            UiTheme.setMapReturnDelaySec(context, it)
        }
        content.addView(hint("默认关闭。开启后桌面启动后第 N 秒自动启动绑定地图，第 M 秒返回桌面；0 表示立即启动。"))

        // ---------- 音乐 ----------
        content.addView(sectionTitle("音乐"))
        val musicCard = sectionCard()
        content.addView(musicCard)
        tvMusicValue = addPickerRow(musicCard, "音乐 App", {
            MusicHost.pickMusicApp(context) { refresh() }
        })
        addDivider(musicCard)
        tvMusicAutoStatus = addToggleRow(musicCard, "启动桌面后自动启动音乐") {
            UiTheme.setMusicAutoLaunchEnabled(context, !UiTheme.musicAutoLaunchEnabled(context))
            refreshAutoLaunch()
        }
        addDivider(musicCard)
        edMusicLaunch = addTimeRow(musicCard, "自动启动时刻（秒）", UiTheme.musicAutoLaunchDelaySec(context)) {
            UiTheme.setMusicAutoLaunchDelaySec(context, it)
        }
        addDivider(musicCard)
        edMusicReturn = addTimeRow(musicCard, "返回桌面时刻（秒）", UiTheme.musicAutoReturnDelaySec(context)) {
            UiTheme.setMusicAutoReturnDelaySec(context, it)
        }
        content.addView(hint("默认关闭。开启后桌面启动后第 N 秒自动启动绑定音乐并尝试播放，第 M 秒返回桌面。"))

        // ---------- 底部按钮 ----------
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val btnSkip = TextView(context).apply {
            text = "跳过"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(p.label)
            background = rounded(p.btnBg, 12)
            isClickable = true
            setOnClickListener { finishAndMarkDone(saveTimings = false) }
        }
        btnRow.addView(btnSkip, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
            marginEnd = dp(10)
        })
        val btnDone = TextView(context).apply {
            text = "保存并完成"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(p.accent, 12)
            isClickable = true
            setOnClickListener { finishAndMarkDone(saveTimings = true) }
        }
        btnRow.addView(btnDone, LinearLayout.LayoutParams(0, dp(46), 1.4f))
        card.addView(btnRow)
    }

    private fun sectionTitle(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTextColor(p.value)
        setPadding(dp(4), dp(14), 0, dp(6))
    }

    private fun sectionCard(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(p.card, 14)
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun addDivider(parent: LinearLayout) {
        val divider = View(context).apply { setBackgroundColor(p.divider) }
        parent.addView(divider, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 1
        ).apply {
            setMargins(dp(12), 0, dp(12), 0)
        })
    }

    private fun addPermissionRow(
        parent: LinearLayout,
        title: String,
        subtitle: String,
        check: () -> Boolean,
        open: () -> Unit,
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            setOnClickListener { open() }
        }
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(context).apply {
            text = title
            textSize = 16f
            setTextColor(p.label)
        })
        texts.addView(TextView(context).apply {
            text = subtitle
            textSize = 12f
            setTextColor(p.value)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val status = TextView(context).apply {
            textSize = 14f
            setPadding(dp(8), dp(4), 0, dp(4))
        }
        row.addView(status)
        row.addView(TextView(context).apply {
            text = " ›"
            textSize = 20f
            setTextColor(p.value)
        })
        parent.addView(row)
        addDivider(parent)
        permissionItems.add(PermissionItem(status, check, open))
    }

    private fun addPickerRow(parent: LinearLayout, title: String, onClick: () -> Unit): TextView {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            setOnClickListener { onClick() }
        }
        row.addView(TextView(context).apply {
            text = title
            textSize = 16f
            setTextColor(p.label)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val value = TextView(context).apply {
            textSize = 14f
            setTextColor(p.accent)
            setPadding(dp(8), 0, 0, 0)
        }
        row.addView(value)
        row.addView(TextView(context).apply {
            text = " ›"
            textSize = 20f
            setTextColor(p.value)
        })
        parent.addView(row)
        return value
    }

    private fun addToggleRow(parent: LinearLayout, title: String, onClick: () -> Unit): TextView {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            setOnClickListener { onClick() }
        }
        row.addView(TextView(context).apply {
            text = title
            textSize = 16f
            setTextColor(p.label)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val status = TextView(context).apply {
            textSize = 13f
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = rounded(p.btnBg, 8)
        }
        row.addView(status)
        parent.addView(row)
        return status
    }

    private fun addTimeRow(
        parent: LinearLayout,
        title: String,
        initial: Int,
        onChanged: (Int) -> Unit,
    ): EditText {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        row.addView(TextView(context).apply {
            text = title
            textSize = 16f
            setTextColor(p.label)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val edit = EditText(context).apply {
            setText(initial.toString())
            textSize = 16f
            setTextColor(p.label)
            gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_NUMBER
            maxLines = 1
            background = rounded(p.btnBg, 8)
            setPadding(0, 0, 0, 0)
        }
        row.addView(edit, LinearLayout.LayoutParams(dp(84), dp(38)))
        row.addView(TextView(context).apply {
            text = " 秒"
            textSize = 14f
            setTextColor(p.value)
        })
        fun commit() {
            val v = edit.text.toString().toIntOrNull() ?: return
            onChanged(v)
        }
        edit.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) commit() }
        edit.setOnEditorActionListener { _, _, _ -> commit(); true }
        parent.addView(row)
        return edit
    }

    private fun hint(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 12f
        setTextColor(p.value)
        setPadding(dp(4), dp(6), dp(4), dp(2))
    }

    /** 刷新权限状态、绑定 App 名称、自动启动开关状态 */
    fun refresh() {
        if (!::tvMapValue.isInitialized) return
        for (item in permissionItems) {
            val ok = runCatching { item.check() }.getOrDefault(false)
            item.status.text = if (ok) "已开启" else "未开启"
            item.status.setTextColor(if (ok) p.accent else 0xFFFF9500.toInt())
        }
        tvMapValue.text = mapLabelProvider?.invoke()?.takeIf { it.isNotBlank() } ?: "内置地图（OpenStreetMap）"
        tvMusicValue.text = MusicHost.boundAppLabel(context) ?: "未选择"
        refreshAutoLaunch()
    }

    private fun refreshAutoLaunch() {
        styleAutoStatus(tvMapAutoStatus, UiTheme.mapAutoLaunchEnabled(context))
        styleAutoStatus(tvMusicAutoStatus, UiTheme.musicAutoLaunchEnabled(context))
    }

    private fun styleAutoStatus(tv: TextView, enabled: Boolean) {
        tv.text = if (enabled) "已开启" else "未开启"
        tv.setTextColor(if (enabled) p.accent else p.value)
    }

    private fun saveTimings() {
        edMapLaunch.text.toString().toIntOrNull()?.let { UiTheme.setMapLaunchDelaySec(context, it) }
        edMapReturn.text.toString().toIntOrNull()?.let { UiTheme.setMapReturnDelaySec(context, it) }
        edMusicLaunch.text.toString().toIntOrNull()?.let { UiTheme.setMusicAutoLaunchDelaySec(context, it) }
        edMusicReturn.text.toString().toIntOrNull()?.let { UiTheme.setMusicAutoReturnDelaySec(context, it) }
    }

    private fun finishAndMarkDone(saveTimings: Boolean) {
        if (saveTimings) saveTimings()
        OnboardingDialog.markDone(context)
        dismiss()
    }

    // ---------- 权限状态与跳转 ----------

    private fun isDefaultHome(): Boolean {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        return resolved?.activityInfo?.packageName == context.packageName
    }

    private fun openDefaultHomeSettings() {
        val i = Intent(Settings.ACTION_HOME_SETTINGS)
        if (!startSafely(i)) startSafely(Intent(Settings.ACTION_SETTINGS))
    }

    private fun isOverlayGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    private fun openOverlaySettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val i = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            if (!startSafely(i)) {
                startSafely(Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                ))
            }
        }
    }

    private fun openAccessibilitySettings() {
        startSafely(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun isMusicNotificationAccessEnabled(): Boolean {
        val expected = ComponentName(context, MusicListenerService::class.java)
        val raw = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            )
        }.getOrNull() ?: return false
        return raw.split(':').any { entry ->
            if (entry.isBlank()) return@any false
            val cn = runCatching { ComponentName.unflattenFromString(entry) }.getOrNull()
            if (cn != null) {
                cn.packageName == context.packageName && cn.className == expected.className
            } else {
                entry == context.packageName || entry == expected.flattenToString()
            }
        }
    }

    private fun openNotificationListenerSettings() {
        val i = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
        if (!startSafely(i)) startSafely(Intent(Settings.ACTION_SETTINGS))
    }

    private fun videoMediaPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun isVideoMediaPermissionGranted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return context.checkSelfPermission(videoMediaPermission()) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestVideoMediaPermission() {
        if (isVideoMediaPermissionGranted()) return
        val activity = context as? Activity ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val perm = videoMediaPermission()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val asked = prefs.getBoolean(KEY_VIDEO_PERM_ASKED, false)
        // 已请求过且系统不再允许弹窗（拒绝两次/不再询问）：跳到应用详情页让用户手动开启
        if (asked && !activity.shouldShowRequestPermissionRationale(perm)) {
            startSafely(Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ))
            return
        }
        prefs.edit().putBoolean(KEY_VIDEO_PERM_ASKED, true).apply()
        activity.requestPermissions(arrayOf(perm), REQ_VIDEO_PERMISSION)
    }

    private fun startSafely(intent: Intent): Boolean =
        runCatching { context.startActivity(intent) }.isSuccess

    override fun onStart() {
        super.onStart()
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            setDimAmount(0f)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        onUserTouch?.invoke()
        return super.dispatchTouchEvent(ev)
    }
}
