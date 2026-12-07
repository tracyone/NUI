package com.nui.launcher

import com.nui.launcher.NuiToast

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.util.Log
import android.view.View
import android.widget.Toast
import java.io.File

/**
 * 桌面壁纸控制器（白天 / 晚上双槽位）。
 *
 * - 白天壁纸用于浅色外观，晚上壁纸用于深色外观（跟随 [UiTheme.isDark]）。
 * - 回退规则：晚上未设置 → 用白天壁纸；白天未设置 → 用默认壁纸。
 * - 选图方式：ACTION_GET_CONTENT（系统图库选择器，免存储权限，临时授权）。
 * - 持久化：选中图片复制到 app 内部存储（filesDir/wallpaper_day.jpg 与 wallpaper_night.jpg），
 *   重启后从内部文件加载，稳定可靠。
 * - 渲染：居中裁剪到屏幕尺寸，设为根布局背景；默认壁纸为 default_wallpaper 深色渐变。
 *
 * 入口：桌面设置 → 外观 → 壁纸（原长按时钟区入口已移除）。
 */
class WallpaperController(
    private val activity: Activity,
    private val root: View,
) {
    enum class Slot(val fileName: String) {
        DAY("wallpaper_day.jpg"),
        NIGHT("wallpaper_night.jpg"),
    }

    /** 负一屏壁纸变更回调（选完图片/视频后通知 MainActivity 重新应用） */
    var onMinusWallpaperChanged: (() -> Unit)? = null

    companion object {
        private const val TAG = "WallpaperController"
        const val REQ_PICK = 0x1011
        /** 负一屏白天壁纸选图（图片/视频均可，按 MIME 自动存为 .jpg/.mp4） */
        const val REQ_PICK_MINUS_DAY = 0x1012
        /** 负一屏晚上壁纸选图（图片/视频均可） */
        const val REQ_PICK_MINUS_NIGHT = 0x1013
        /** 负一屏「随机壁纸」选择文件夹（SAF 目录选择器，日夜共用一套） */
        const val REQ_PICK_MINUS_DIR = 0x1014
        private const val PREFS = "nui_wallpaper"
        private const val MINUS_DAY_BASE = "minus_day"
        private const val MINUS_NIGHT_BASE = "minus_night"
        /** 随机壁纸文件夹（SAF tree uri）：日夜共用，随机优先级高于白天/晚上壁纸 */
        private const val KEY_RANDOM_DIR = "minus_random_dir"

        /**
         * 本次 App 进程（= 一次 NUI 启动）内已为各外观随机选中的媒体，
         * 保证同一次启动里反复进出负一屏壁纸不变；进程重启才重新抽签。
         */
        private val sessionPick = HashMap<String, Uri?>()
        private val sessionPicked = HashSet<String>()
    }

    /** 弹菜单/选图前隐藏悬浮地图，关闭后恢复（由外部注入，同 NavHost/MusicHost 模式） */
    var onHideFloat: (() -> Unit)? = null
    var onShowFloat: (() -> Unit)? = null

    /** 当前正在设置哪个槽位的壁纸（选图结果回填用） */
    private var currentSlot: Slot = Slot.DAY

    /** 选图会打开系统选择器：菜单关闭时若选择器将接管，则不恢复浮窗 */
    private var followUpPending = false

    /** 启动系统图库选择器。需在宿主 Activity.onActivityResult 接收回调。 */
    fun pick(slot: Slot) {
        currentSlot = slot
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        runCatching {
            activity.startActivityForResult(Intent.createChooser(intent, "选择壁纸"), REQ_PICK)
        }.onFailure {
            onShowFloat?.invoke()
            NuiToast.show(activity, "无法打开图库选择器", Toast.LENGTH_SHORT)
            Log.e(TAG, "pick failed", it)
        }
    }

    /** 在 onActivityResult 中调用，处理选图结果。 */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_PICK) return
        onShowFloat?.invoke() // 系统选择器已关闭，恢复悬浮地图
        if (resultCode != Activity.RESULT_OK || data == null) return
        val uri = data.data ?: return
        if (copyToInternal(uri, currentSlot)) {
            NuiToast.show(activity, "${slotLabel(currentSlot)}已设置", Toast.LENGTH_SHORT)
        } else {
            NuiToast.show(activity, "壁纸加载失败", Toast.LENGTH_SHORT)
        }
    }

    /** 把选中图片复制到对应槽位内部文件，然后应用。 */
    private fun copyToInternal(uri: Uri, slot: Slot): Boolean {
        return try {
            val target = File(activity.filesDir, slot.fileName)
            activity.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
            } ?: return false
            // 保存原始文件名供设置页显示
            queryDisplayName(uri)?.let { name ->
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString("name_${slot.name}", name).apply()
            }
            applyForAppearance(UiTheme.isDark(activity))
            true
        } catch (e: Exception) {
            Log.e(TAG, "copyToInternal failed", e)
            false
        }
    }

    /** 从 Uri 查询原始文件名（DISPLAY_NAME），失败返回 null。 */
    private fun queryDisplayName(uri: Uri): String? {
        return try {
            activity.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c: Cursor ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) { null }
    }

    /** 设置页显示用：壁纸原始文件名（已裁剪到 24 字符），未设置返回 null。 */
    fun wallpaperDisplayName(slot: Slot): String? {
        if (!hasCustom(slot)) return null
        val name = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("name_${slot.name}", null)
        return name?.let { cropName(it) } ?: activity.getString(com.nui.launcher.R.string.wallpaper_set)
    }

    /** 设置页显示用：负一屏白天/晚上壁纸状态（手工选择的文件名），未设置返回 null。 */
    fun minusWallpaperDisplayName(day: Boolean): String? {
        if (!hasMinusCustom(day)) return null
        val key = "name_minus_${if (day) "day" else "night"}"
        val name = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, null)
        return name?.let { cropName(it) } ?: "已设置"
    }

    private fun cropName(name: String): String {
        val max = 24
        return if (name.length <= max) name else name.take(max - 1) + "…"
    }

    /** 启动时应用壁纸（自动迁移旧版单壁纸 → 白天壁纸）。 */
    fun applyOnStart() {
        migrateLegacy()
        applyForAppearance(UiTheme.isDark(activity))
    }

    /** 按当前外观深浅重新解析并应用壁纸（主题切换 / 系统深浅切换时调用）。 */
    fun applyForAppearance(dark: Boolean) {
        val file = resolveFile(dark)
        if (file == null || !applyFromFile(file)) applyDefault()
    }

    /** 当前槽位是否已自定义壁纸。 */
    fun hasCustom(slot: Slot): Boolean = File(activity.filesDir, slot.fileName).exists()

    /** 恢复默认壁纸（指定槽位；默认双槽位全清）。 */
    fun reset(slot: Slot? = null) {
        val slots = slot?.let { listOf(it) } ?: Slot.values().toList()
        val ed = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        for (s in slots) {
            File(activity.filesDir, s.fileName).delete()
            ed.remove("name_${s.name}")
        }
        ed.apply()
        applyForAppearance(UiTheme.isDark(activity))
        NuiToast.show(activity, "已恢复默认壁纸", Toast.LENGTH_SHORT)
    }

    /** 弹菜单：选择新壁纸 / 恢复默认（按槽位）。 */
    fun showMenu(slot: Slot) {
        val has = hasCustom(slot)
        val items = if (has) arrayOf("选择新壁纸", "恢复默认壁纸") else arrayOf("选择壁纸")
        onHideFloat?.invoke()
        followUpPending = false
        val d = AlertDialog.Builder(activity)
            .setTitle(slotLabel(slot))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> { followUpPending = true; pick(slot) } // 选择器将接管，浮窗保持隐藏
                    1 -> reset(slot)
                }
            }.create()
        d.setOnDismissListener { if (!followUpPending) onShowFloat?.invoke() }
        d.show()
    }

    // ==================== 负一屏壁纸 ====================
    // 设计：白天/晚上两个独立槽位，每槽位"跟随桌面"或"选择壁纸"（图片/视频自动识别）。
    // 文件命名：minus_day.jpg / minus_day.mp4、minus_night.jpg / minus_night.mp4
    // 应用时按当前外观深浅取对应槽位的文件；无文件则跟随桌面。

    private fun minusBase(day: Boolean) = if (day) MINUS_DAY_BASE else MINUS_NIGHT_BASE

    /** 查找指定槽位已存在的壁纸文件（先找 .jpg 再找 .mp4），不存在返回 null。 */
    private fun minusFile(day: Boolean): File? {
        val base = minusBase(day)
        val jpg = File(activity.filesDir, "$base.jpg")
        if (jpg.exists()) return jpg
        val mp4 = File(activity.filesDir, "$base.mp4")
        return if (mp4.exists()) mp4 else null
    }

    /** 当前外观应使用的负一屏壁纸文件（null=跟随桌面）。 */
    private fun currentMinusFile(): File? = minusFile(!UiTheme.isDark(activity))

    // ---------- 随机壁纸（日夜共用一套文件夹，每次 NUI 启动随机一张） ----------

    /** 是否启用了随机壁纸（已选择文件夹）；启用后优先级高于白天/晚上壁纸。 */
    fun isMinusRandom(): Boolean = randomTreeUri() != null

    /** 随机壁纸文件夹（SAF tree uri），未配置返回 null。 */
    fun randomTreeUri(): Uri? =
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_RANDOM_DIR, null)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    /** 本次启动抽中的随机壁纸；未启用或文件夹为空返回 null。 */
    private fun currentMinusRandomUri(): Uri? = ensureRandomPick()

    /**
     * 取本次启动的随机结果：同一进程内只抽一次（NUI 启动时随机一张），
     * 之后进出负一屏/切换主题都不会再变；文件夹为空或读取失败返回 null（回退白天/晚上壁纸）。
     */
    private fun ensureRandomPick(): Uri? {
        if (!sessionPicked.contains("random")) {
            sessionPicked.add("random")
            sessionPick["random"] = runCatching { pickRandomFromFolder(randomTreeUri()) }
                .onFailure { Log.e(TAG, "random pick failed", it) }
                .getOrNull()
        }
        return sessionPick["random"]
    }

    /** 重新抽签（用户更换/取消文件夹后调用，立即生效而不必等下次启动）。 */
    private fun resetRandomPick() {
        sessionPicked.remove("random")
        sessionPick.remove("random")
    }

    /** 列出文件夹内可用的 mp4 视频与静态图片，随机取一个。 */
    private fun pickRandomFromFolder(tree: Uri?): Uri? {
        if (tree == null) return null
        val cr = activity.contentResolver
        val docId = android.provider.DocumentsContract.getTreeDocumentId(tree)
        val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val list = ArrayList<Uri>()
        cr.query(
            children,
            arrayOf(
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val mime = (c.getString(1) ?: "").lowercase()
                if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) continue
                val name = (c.getString(2) ?: "").lowercase()
                val isVideo = mime.startsWith("video/") && (name.endsWith(".mp4") || name.endsWith(".m4v") || mime == "video/mp4")
                val isImage = mime.startsWith("image/")
                if (isVideo || isImage) list.add(
                    android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id)
                )
            }
        }
        if (list.isEmpty()) return null
        return list[java.util.Random().nextInt(list.size)]
    }

    /** 随机壁纸文件夹的显示名（设置页状态文字用）。 */
    fun minusRandomFolderName(): String? {
        val tree = randomTreeUri() ?: return null
        val name = runCatching {
            val cr = activity.contentResolver
            val docId = android.provider.DocumentsContract.getTreeDocumentId(tree)
            val docUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            cr.query(docUri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        return "随机：${name?.let { cropName(it) } ?: "已选文件夹"}"
    }

    /** 打开系统目录选择器，设置「随机壁纸」文件夹（日夜共用）。 */
    fun pickMinusDir() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
        runCatching {
            activity.startActivityForResult(Intent.createChooser(intent, "选择随机壁纸文件夹"), REQ_PICK_MINUS_DIR)
        }.onFailure {
            NuiToast.show(activity, "系统不支持选择文件夹", Toast.LENGTH_SHORT)
            Log.e(TAG, "pick minus dir failed", it)
        }
    }

    /** 处理随机壁纸文件夹选择结果：持久化授权 + 保存目录 + 立即抽一张。 */
    fun onMinusDirActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_PICK_MINUS_DIR) return
        onShowFloat?.invoke()
        if (resultCode != Activity.RESULT_OK || data?.data == null) return
        val tree = data.data!!
        try {
            // 持久化授权，重启后仍可读取（部分 ROM 不支持，失败不影响本次使用）
            runCatching {
                activity.contentResolver.takePersistableUriPermission(
                    tree, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_RANDOM_DIR, tree.toString()).apply()
            resetRandomPick()
            val picked = ensureRandomPick()
            if (picked == null) {
                NuiToast.show(activity, "文件夹里没有 mp4 视频或图片", Toast.LENGTH_LONG)
            } else {
                NuiToast.show(activity, "负一屏壁纸：每次启动从文件夹随机", Toast.LENGTH_SHORT)
            }
            onMinusWallpaperChanged?.invoke()
        } catch (e: Exception) {
            Log.e(TAG, "set random dir failed", e)
            NuiToast.show(activity, "随机壁纸设置失败", Toast.LENGTH_SHORT)
        }
    }

    /** 关闭随机壁纸（回到白天/晚上壁纸）。 */
    fun clearMinusRandom() {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_RANDOM_DIR).apply()
        resetRandomPick()
        onMinusWallpaperChanged?.invoke()
    }

    /** 当前负一屏视频壁纸（随机模式抽到视频）Uri，非随机/非视频返回 null。 */
    fun minusWallpaperVideoUri(): Uri? {
        if (!isMinusRandom()) return null
        val uri = currentMinusRandomUri() ?: return null
        val mime = runCatching { activity.contentResolver.getType(uri) }.getOrNull() ?: ""
        return if (mime.startsWith("video/")) uri else null
    }

    /** 负一屏当前是否为视频壁纸（手工视频文件 或 随机抽到视频）。 */
    fun hasMinusVideo(): Boolean =
        minusWallpaperPath() != null || minusWallpaperVideoUri() != null

    /** 随机模式下抽到的是否为图片。 */
    private fun randomPickIsImage(): Boolean {
        if (!isMinusRandom()) return false
        val uri = currentMinusRandomUri() ?: return false
        val mime = runCatching { activity.contentResolver.getType(uri) }.getOrNull() ?: ""
        return mime.startsWith("image/")
    }

    /** 解码随机图片（带采样 + 居中裁剪到屏幕尺寸）。 */
    private fun decodeRandomBitmap(uri: Uri): Bitmap? {
        return try {
            val sw = activity.resources.displayMetrics.widthPixels
            val sh = activity.resources.displayMetrics.heightPixels
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            activity.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val sample = calcSample(bounds.outWidth, bounds.outHeight, sw, sh)
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = activity.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null
            centerCrop(bmp, sw, sh)
        } catch (e: Exception) {
            Log.e(TAG, "decode random bitmap failed", e); null
        }
    }

    /** 当前负一屏壁纸是否为视频（文件存在且扩展名为 .mp4）。 */
    private fun isVideoFile(f: File?): Boolean =
        f != null && f.extension.equals("mp4", ignoreCase = true)

    /** 负一屏视频壁纸路径（当前槽位为视频时）。 */
    fun minusWallpaperPath(): String? {
        // 随机壁纸优先级最高：开启后完全忽略白天/晚上壁纸的手工文件
        if (isMinusRandom()) return null
        return currentMinusFile()?.takeIf { isVideoFile(it) }?.absolutePath
    }

    /** 负一屏静态壁纸 Bitmap（当前槽位为图片时，居中裁剪到屏幕尺寸）。
     *  随机壁纸优先：开启后只认随机抽到的图片，不再回退到白天/晚上壁纸。 */
    fun minusWallpaperBitmap(): Bitmap? {
        if (isMinusRandom()) {
            // 抽到视频时由 minusWallpaperVideoUri() 负责播放，这里返回 null
            if (!randomPickIsImage()) return null
            val uri = currentMinusRandomUri() ?: return null
            return decodeRandomBitmap(uri)
        }
        val file = currentMinusFile() ?: return null
        if (isVideoFile(file)) return null
        return try {
            val sw = activity.resources.displayMetrics.widthPixels
            val sh = activity.resources.displayMetrics.heightPixels
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            val sample = calcSample(opts.outWidth, opts.outHeight, sw, sh)
            val decode = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, decode) ?: return null
            centerCrop(bmp, sw, sh)
        } catch (e: Exception) {
            Log.e(TAG, "minus bitmap failed", e); null
        }
    }

    /** 负一屏白天/晚上壁纸是否已自定义（设置页状态显示用）。 */
    fun hasMinusCustom(day: Boolean): Boolean = minusFile(day) != null

    /** 弹负一屏指定槽位的壁纸菜单：跟随桌面 / 选择壁纸。 */
    fun showMinusMenu(day: Boolean) {
        val label = if (day) "白天" else "晚上"
        val has = minusFile(day) != null
        val items = if (has) arrayOf("跟随桌面", "选择新壁纸") else arrayOf("跟随桌面", "选择壁纸")
        onHideFloat?.invoke()
        followUpPending = false
        val d = AlertDialog.Builder(activity)
            .setTitle("负一屏${label}壁纸")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> resetMinus(day)
                    1 -> { followUpPending = true; pickMinus(day) }
                }
            }.create()
        d.setOnDismissListener { if (!followUpPending) onShowFloat?.invoke() }
        d.show()
    }

    /** 弹「随机壁纸」菜单：选择/更换文件夹、关闭随机。 */
    fun showMinusRandomMenu() {
        val has = isMinusRandom()
        val items = if (has) arrayOf("更换文件夹", "关闭随机壁纸")
        else arrayOf("选择文件夹")
        onHideFloat?.invoke()
        followUpPending = false
        val d = AlertDialog.Builder(activity)
            .setTitle("负一屏随机壁纸")
            .setItems(items) { _, which ->
                // has=true 时第 2 项才是"关闭"；只有一个"选择文件夹"时点哪一项都要去选目录
                if (has && which == 1) {
                    clearMinusRandom()
                    NuiToast.show(activity, "已关闭随机壁纸", Toast.LENGTH_SHORT)
                } else {
                    followUpPending = true
                    pickMinusDir()
                }
            }.create()
        d.setOnDismissListener { if (!followUpPending) onShowFloat?.invoke() }
        d.show()
    }

    private fun pickMinus(day: Boolean) {
        val label = if (day) "白天" else "晚上"
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"  // 图片/视频均可，按 MIME 自动识别
        }
        val req = if (day) REQ_PICK_MINUS_DAY else REQ_PICK_MINUS_NIGHT
        runCatching {
            activity.startActivityForResult(Intent.createChooser(intent, "选择负一屏${label}壁纸"), req)
        }.onFailure { Log.e(TAG, "pick minus failed", it) }
    }

    /** 处理负一屏选图结果（MainActivity.onActivityResult 转发）。按 MIME 存为 .jpg/.mp4。 */
    fun onMinusActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val isDay = requestCode == REQ_PICK_MINUS_DAY
        val isNight = requestCode == REQ_PICK_MINUS_NIGHT
        if (!isDay && !isNight) return
        onShowFloat?.invoke()
        if (resultCode != Activity.RESULT_OK || data == null) return
        val uri = data.data ?: return
        val day = isDay
        try {
            // 先清掉该槽位旧文件（无论 .jpg 还是 .mp4）
            File(activity.filesDir, "${minusBase(day)}.jpg").delete()
            File(activity.filesDir, "${minusBase(day)}.mp4").delete()
            val mime = activity.contentResolver.getType(uri) ?: ""
            val ext = if (mime.startsWith("video/")) "mp4" else "jpg"
            val target = File(activity.filesDir, "${minusBase(day)}.$ext")
            activity.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: return
            queryDisplayName(uri)?.let { name ->
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString("name_minus_${if (day) "day" else "night"}", name).apply()
            }
            // 手工指定了白天/晚上壁纸：随机模式让位，否则新设置看起来"没生效"
            if (isMinusRandom()) {
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_RANDOM_DIR).apply()
                resetRandomPick()
            }
            NuiToast.show(activity, "负一屏${if (day) "白天" else "晚上"}壁纸已设置", Toast.LENGTH_SHORT)
            if (ext == "mp4") warnIfVideoOversized(target)
            onMinusWallpaperChanged?.invoke()
        } catch (e: Exception) {
            Log.e(TAG, "copy minus failed", e)
            NuiToast.show(activity, "负一屏壁纸设置失败", Toast.LENGTH_SHORT)
        }
    }

    /** 恢复负一屏指定槽位为跟随桌面（删除该槽位文件）。 */
    private fun resetMinus(day: Boolean) {
        File(activity.filesDir, "${minusBase(day)}.jpg").delete()
        File(activity.filesDir, "${minusBase(day)}.mp4").delete()
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("name_minus_${if (day) "day" else "night"}").apply()
        NuiToast.show(activity, "负一屏${if (day) "白天" else "晚上"}壁纸：跟随桌面", Toast.LENGTH_SHORT)
        onMinusWallpaperChanged?.invoke()
        onShowFloat?.invoke()
    }
    /** 探测视频分辨率，仅当视频明显超出屏幕（单边 2 倍以上，如 4K 在 1080p 屏）才提示软解可能卡顿。 */
    private fun warnIfVideoOversized(file: File) {
        runCatching {
            val mmr = android.media.MediaMetadataRetriever()
            mmr.setDataSource(file.absolutePath)
            val vw = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val vh = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            mmr.release()
            val dm = activity.resources.displayMetrics
            // 视频单边超过屏幕对应边 2 倍才可能在软解设备上卡顿；1080p 视频在 720p/1080p 屏均不提示
            if (vw > 0 && vh > 0 && (vw > dm.widthPixels * 2 || vh > dm.heightPixels * 2)) {
                NuiToast.show(
                    activity,
                    "视频分辨率 ${vw}×${vh} 较高，若播放卡顿建议使用不超过 1080p 的视频",
                    Toast.LENGTH_LONG,
                )
            }
        }
    }

    private fun migrateLegacy() {
        val legacy = File(activity.filesDir, "wallpaper.jpg")
        val day = File(activity.filesDir, Slot.DAY.fileName)
        if (legacy.exists() && !day.exists()) {
            runCatching { legacy.copyTo(day, overwrite = false) }
            legacy.delete()
        }
        // 旧版负一屏单图/单视频 → 迁移到白天槽位（minus_day.jpg / minus_day.mp4）
        val oldMinusImg = File(activity.filesDir, "minus_image.jpg")
        val minusDayJpg = File(activity.filesDir, "$MINUS_DAY_BASE.jpg")
        if (oldMinusImg.exists() && !minusDayJpg.exists()) {
            runCatching { oldMinusImg.copyTo(minusDayJpg, overwrite = false) }
            oldMinusImg.delete()
        }
        val oldMinusVid = File(activity.filesDir, "minus_video.mp4")
        val minusDayMp4 = File(activity.filesDir, "$MINUS_DAY_BASE.mp4")
        if (oldMinusVid.exists() && !minusDayMp4.exists()) {
            runCatching { oldMinusVid.copyTo(minusDayMp4, overwrite = false) }
            oldMinusVid.delete()
        }
        // 上一版的 minus_image_day/night.jpg 迁移到 minus_day/night.jpg
        mapOf(
            "minus_image_day.jpg" to "$MINUS_DAY_BASE.jpg",
            "minus_image_night.jpg" to "$MINUS_NIGHT_BASE.jpg",
        ).forEach { (old, new) ->
            val o = File(activity.filesDir, old)
            val n = File(activity.filesDir, new)
            if (o.exists() && !n.exists()) {
                runCatching { o.copyTo(n, overwrite = false) }
                o.delete()
            }
        }
    }

    /** 解析当前外观应使用的壁纸文件（null = 用默认）。 */
    private fun resolveFile(dark: Boolean): File? {
        val day = File(activity.filesDir, Slot.DAY.fileName)
        val night = File(activity.filesDir, Slot.NIGHT.fileName)
        return if (dark) {
            // 晚上：晚上壁纸 → 白天壁纸 → 默认
            night.takeIf { it.exists() } ?: day.takeIf { it.exists() }
        } else {
            // 白天：白天壁纸 → 默认
            day.takeIf { it.exists() }
        }
    }

    private fun slotLabel(slot: Slot) =
        if (slot == Slot.DAY) "白天壁纸" else "晚上壁纸"

    /** 从内部文件解码 + 居中裁剪到屏幕尺寸，设为根背景。 */
    private fun applyFromFile(file: File): Boolean {
        val sw = activity.resources.displayMetrics.widthPixels
        val sh = activity.resources.displayMetrics.heightPixels
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            val sample = calcSample(opts.outWidth, opts.outHeight, sw, sh)
            val decode = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, decode) ?: return false
            val fitted = centerCrop(bmp, sw, sh)
            root.background = BitmapDrawable(activity.resources, fitted)
            true
        } catch (e: Exception) {
            Log.e(TAG, "applyFromFile failed", e)
            false
        }
    }

    private fun applyDefault() {
        root.background = activity.getDrawable(R.drawable.default_wallpaper)
            ?: activity.getDrawable(R.drawable.bg_launch)
            ?: ColorDrawable(Color.parseColor("#0B0D11"))
    }

    private fun calcSample(ow: Int, oh: Int, tw: Int, th: Int): Int {
        var s = 1
        if (ow <= 0 || oh <= 0) return s
        while (ow / s > tw * 2 || oh / s > th * 2) s *= 2
        return s
    }

    /** 居中裁剪到目标比例（不拉伸变形）。 */
    private fun centerCrop(src: Bitmap, tw: Int, th: Int): Bitmap {
        val sw = src.width
        val sh = src.height
        val scale = maxOf(tw.toFloat() / sw, th.toFloat() / sh)
        val scaledW = sw * scale
        val scaledH = sh * scale
        val matrix = Matrix().apply { postScale(scale, scale) }
        val scaled = Bitmap.createBitmap(src, 0, 0, sw, sh, matrix, true)
        val x = ((scaledW - tw) / 2f).toInt().coerceAtLeast(0)
        val y = ((scaledH - th) / 2f).toInt().coerceAtLeast(0)
        val cw = tw.coerceAtMost(scaled.width - x)
        val ch = th.coerceAtMost(scaled.height - y)
        return Bitmap.createBitmap(scaled, x, y, cw, ch)
    }
}
