package com.nui.launcher.voice

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.nui.launcher.NuiToast

/**
 * 语音「打开XX」的应用匹配与启动。
 *
 * 放在独立 object 里，是为了让 [VoiceCommandFallback] 也能用：
 * 导航中高德占前台时 NUI 的 MainActivity 可能不在（栈里只剩服务），
 * 指令不能再依赖 Activity 执行。
 */
object VoiceAppLauncher {
    private const val TAG = "NuiVoiceAssist"

    fun launch(context: Context, name: String) {
        val app = context.applicationContext
        val query = name.trim()
        if (query.isEmpty()) return
        Thread {
            val pm = app.packageManager
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = runCatching { pm.queryIntentActivities(main, 0) }.getOrElse {
                Log.e(TAG, "queryIntentActivities failed", it)
                emptyList()
            }
            val launchers = resolved
                .filter { it.activityInfo.packageName != app.packageName }
                .associateBy { it.activityInfo.packageName }

            // ① 常用别名（中文口语名 → 包名）：车机上不少应用显示名是英文。
            // 只要求"已安装"，不能要求出现在 LAUNCHER 列表里（高德车机版就没有 LAUNCHER 入口）。
            fun installed(p: String): Boolean =
                runCatching { pm.getPackageInfo(p, 0); true }.getOrDefault(false)
            var target: Pair<String, String>? = null // label to pkg
            val keys = VoiceAppAliases.matchKeys(query)
            val normQuery = VoiceAppAliases.normalize(query)
            VoiceAppAliases.candidatesFor(normQuery)
                .firstOrNull { installed(it) }?.let { pkg ->
                    val label = launchers[pkg]?.let {
                        runCatching { it.loadLabel(pm).toString() }.getOrNull()
                    } ?: query
                    target = label to pkg
                }
            // ② 显示名匹配（归一化后：忽略大小写/空格/标点，剥掉"车机版"等后缀）
            if (target == null) {
                val best = launchers.values.mapNotNull { ri ->
                    val pkg = ri.activityInfo.packageName
                    val label = ri.loadLabel(pm).toString()
                    val score = keys.maxOfOrNull { matchScore(it, label) } ?: 0
                    if (score <= 0) null else Triple(score, label, pkg)
                }.sortedWith(
                    compareByDescending<Triple<Int, String, String>> { it.first }
                        .thenBy { it.second.length }
                ).firstOrNull()
                if (best != null) target = best.second to best.third
            }
            val chosen = target
            Log.i(TAG, "app match: query=$query -> ${chosen?.second ?: "none"} (candidates=${launchers.size})")
            Handler(Looper.getMainLooper()).post {
                if (chosen == null) {
                    NuiToast.show(app, "没找到应用：$query", Toast.LENGTH_SHORT)
                    return@post
                }
                val pkg = chosen.second
                // 打开顺序：LAUNCHER 入口优先 → 高德车机版兜底走 UsbFillActivity
                var intent = pm.getLaunchIntentForPackage(pkg)
                if (intent == null && pkg == "com.autonavi.amapauto") {
                    intent = Intent().apply {
                        component = android.content.ComponentName(
                            pkg, "com.autonavi.auto.remote.fill.UsbFillActivity"
                        )
                    }
                }
                if (intent == null && pkg == "com.android.settings") {
                    intent = Intent(android.provider.Settings.ACTION_SETTINGS)
                }
                if (intent == null) {
                    // 车机包常见：没有 LAUNCHER 入口，但有 MAIN activity。取该包里第一个 MAIN。
                    val mains = runCatching {
                        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).setPackage(pkg), 0)
                    }.getOrDefault(emptyList())
                    mains.firstOrNull()?.let { ri ->
                        intent = Intent(Intent.ACTION_MAIN).apply {
                            component = android.content.ComponentName(pkg, ri.activityInfo.name)
                        }
                    }
                }
                if (intent == null) intent = Intent(Intent.ACTION_MAIN).setPackage(pkg)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // 用户主动用语音打开 App：取消之前自动返回流程的守护，避免把用户强行拉回桌面
                com.nui.launcher.AutoReturn.onUserLaunchedExternal()
                runCatching { app.startActivity(intent) }
                    .onSuccess {
                        Log.i(TAG, "打开应用成功: $pkg")
                        NuiToast.show(app, "打开 ${chosen.first}", Toast.LENGTH_SHORT)
                    }
                    .onFailure {
                        Log.e(TAG, "打开应用失败: $pkg ${it.message}")
                        NuiToast.show(app, "无法打开 ${chosen.first}", Toast.LENGTH_SHORT)
                    }
            }
        }.start()
    }

    /** 语音名称与应用名的匹配分：精确 1000，开头 800，包含 600，被包含 400；都不沾 0。
     *  两边先归一化（去空格/标点、剥"车机版/车载版/HD"等后缀）。 */
    private fun matchScore(query: String, label: String): Int {
        val q = VoiceAppAliases.normalize(query)
        val l = VoiceAppAliases.normalize(label)
        if (q.isEmpty() || l.isEmpty()) return 0
        if (q == l) return 1000
        if (l.startsWith(q)) return 800
        if (l.contains(q)) return 600
        if (q.contains(l)) return 400
        return 0
    }
}
