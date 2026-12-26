package com.nui.launcher.nav

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.roundToInt

enum class PoiSource { FAVORITE, GLOBAL }

/** 高德搜索/收藏夹返回的候选地点（统一结构，供候选列表展示与导航）。 */
data class NavPoi(
    val name: String,
    val address: String,
    val distanceMeters: Int?,
    val latitude: Double,
    val longitude: Double,
    val source: PoiSource,
) {
    val stableKey: String
        get() = "${source.name}|$name|${"%.6f".format(Locale.US, latitude)}|${"%.6f".format(Locale.US, longitude)}"

    fun distanceText(): String = formatDistance(distanceMeters)

    fun addressText(): String = address.trim().ifEmpty { "暂无详细地址" }

    companion object {
        /** 解析高德返回的 distance 字段：可能是数字（米）或 "1.2km" / "850米" 字符串。 */
        fun parseDistance(raw: Any?): Int? {
            if (raw == null || raw == org.json.JSONObject.NULL) return null
            val meters = when (raw) {
                is Number -> raw.toDouble()
                is String -> parseDistanceString(raw)
                else -> null
            } ?: return null
            if (meters.isNaN() || meters <= 0.0) return null
            return meters.roundToInt()
        }

        private fun parseDistanceString(text: String): Double? {
            val s = text.trim().lowercase(Locale.ROOT).replace(" ", "")
            if (s.isEmpty()) return null
            val m = Regex("([0-9]+(?:\\.[0-9]+)?)(km|公里|千米|m|米)?").find(s) ?: return null
            val value = m.groupValues[1].toDoubleOrNull() ?: return null
            val unit = m.groupValues.getOrNull(2).orEmpty()
            return if (unit == "km" || unit == "公里" || unit == "千米") value * 1000.0 else value
        }

        /** 高德没给 distance 时，用最后一次已知定位估算直线距离（拿不到定位则返回 null）。 */
        fun estimateDistanceFromLocation(context: Context, lat: Double, lon: Double): Int? {
            val granted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return null
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
            val loc = runCatching {
                lm.getProviders(true).asSequence()
                    .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
                    .maxByOrNull { it.time }
            }.getOrNull() ?: return null
            val out = FloatArray(1)
            Location.distanceBetween(loc.latitude, loc.longitude, lat, lon, out)
            val meters = out[0]
            return if (meters.isFinite() && meters > 0f) meters.roundToInt() else null
        }

        fun formatDistance(meters: Int?): String {
            if (meters == null || meters <= 0) return "距离未知"
            return when {
                meters < 1000 -> "${meters} 米"
                meters < 10000 -> String.format(Locale.US, "%.1f 公里", meters / 1000.0)
                else -> "${(meters / 1000.0).roundToInt()} 公里"
            }
        }

        /** 收藏夹本地过滤：名称/地址包含关键词（或用户说的是收藏全名的核心部分）。 */
        fun matchesKeyword(poi: NavPoi, keyword: String): Boolean {
            val kw = normalize(keyword)
            if (kw.isEmpty()) return true
            val name = normalize(poi.name)
            val addr = normalize(poi.address)
            if (name.contains(kw) || addr.contains(kw)) return true
            if (kw.contains(name) && name.length >= 2) return true
            // 中文地名常见“万达广场 珠海店”这类分隔，去掉常见后缀再尝试一次
            val trimmedKw = kw.removeSuffix("附近").removeSuffix("这边").removeSuffix("那里")
            return trimmedKw.length >= 2 && (name.contains(trimmedKw) || addr.contains(trimmedKw))
        }

        private fun normalize(s: String): String =
            s.lowercase(Locale.ROOT).replace(Regex("[\\s\\p{Punct}，。！？、·（）()\\[\\]【】]"), "")
    }
}