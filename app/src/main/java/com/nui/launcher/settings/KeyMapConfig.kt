package com.nui.launcher.settings

import android.content.Context
import com.nui.launcher.car.AudioSourceTracker
import com.nui.launcher.music.MusicHost
import org.json.JSONArray
import org.json.JSONObject

/** 方向盘按键映射：keycode -> 操作，持久化在 prefs */
data class KeyMapRecord(val keyCode: Int, val action: String)

object KeyMapConfig {
    private const val PREFS = "nui_keymap"
    private const val KEY = "records"

    const val ACTION_MUSIC_NEXT = "music_next"
    const val ACTION_MUSIC_PREV = "music_prev"
    const val ACTION_MUSIC_TOGGLE = "music_toggle"
    const val ACTION_NAV_HOME = "nav_home"
    const val ACTION_NAV_COMPANY = "nav_company"
    const val ACTION_TOGGLE_DOCK = "toggle_dock"
    const val ACTION_CLIMATE_TOGGLE = "climate_toggle"

    /** 方向盘上一首/下一首按键 */
    const val KEY_MEDIA_PREV = 274
    const val KEY_MEDIA_NEXT = 275

    /**
     * 车机自带 QQ 音乐场景下，274/275 不接管映射，交回系统/QQ 音乐处理：
     *  1. 当前主音频源就是自带 QQ 音乐（LAS=4 且 LAST_MEDIA_MODE=10）；
     *  2. “我的音乐”绑定的 App 是固件自带 QQ 音乐（com.humaxdigital.automotive.qqmusic）。
     */
    fun isKeyMapBlocked(context: Context?, keyCode: Int): Boolean {
        if (keyCode != KEY_MEDIA_PREV && keyCode != KEY_MEDIA_NEXT) return false
        if (AudioSourceTracker.isBuiltInQqMusic()) return true
        return context != null && MusicHost.isBuiltInQqBound(context)
    }

    val ACTIONS = linkedMapOf(
        ACTION_MUSIC_NEXT to "音乐·下一首",
        ACTION_MUSIC_PREV to "音乐·上一首",
        ACTION_MUSIC_TOGGLE to "音乐·暂停/播放",
        ACTION_NAV_HOME to "导航·回家",
        ACTION_NAV_COMPANY to "导航·去公司",
        ACTION_TOGGLE_DOCK to "系统·切换Dock栏",
        ACTION_CLIMATE_TOGGLE to "空调·开关面板",
    )

    fun actionName(action: String): String = ACTIONS[action] ?: action

    /** 新安装默认映射：方向盘下一首/上一首按键 */
    private val DEFAULT_RECORDS = listOf(
        KeyMapRecord(275, ACTION_MUSIC_NEXT),
        KeyMapRecord(274, ACTION_MUSIC_PREV),
    )

    fun load(ctx: Context): List<KeyMapRecord> {
        // 首次安装（从未保存过映射）返回默认方向盘下一首/上一首；
        // 用户保存过（包括清空为空数组）则以持久化结果为准，避免删掉的默认映射又复活。
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return DEFAULT_RECORDS
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                KeyMapRecord(o.getInt("key"), o.getString("action"))
            }
        }.getOrDefault(emptyList())
    }

    private fun save(ctx: Context, records: List<KeyMapRecord>) {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(JSONObject().put("key", r.keyCode).put("action", r.action))
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    fun add(ctx: Context, rec: KeyMapRecord) {
        save(ctx, load(ctx).filter { it.keyCode != rec.keyCode } + rec)
    }

    fun update(ctx: Context, rec: KeyMapRecord) = add(ctx, rec)

    fun remove(ctx: Context, rec: KeyMapRecord) {
        save(ctx, load(ctx).filter { it != rec })
    }
}
