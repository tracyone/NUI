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

        /** 收藏夹本地过滤：命中任意一种匹配方式即可。 */
        fun matchesKeyword(poi: NavPoi, keyword: String): Boolean =
            favoriteMatchScore(poi, keyword) > 0

        /**
         * 收藏夹匹配打分（0 表示不匹配，越大越优先）：
         * 1. 名称/地址包含关键词；
         * 2. 关键词包含完整收藏名称（用户多说了一截）；
         * 3. 名称乱序/省略匹配：例如「饶平江门银行」->「江门农商银行（饶平支行）」。
         *    要求关键词字符基本全部出现在名称中，且相邻二字片段（bigram）有足够重叠，
         *    既支持换序和省略“农商/支行”等词，又避免只靠零散单字误匹配。
         */
        fun favoriteMatchScore(poi: NavPoi, keyword: String): Int {
            val kw = normalize(keyword)
            if (kw.isEmpty()) return 1
            val name = normalize(poi.name)
            val addr = normalize(poi.address)
            // 中文地名常见“万达广场 珠海店”这类分隔，去掉常见后缀再尝试一次
            val trimmedKw = kw.removeSuffix("附近").removeSuffix("这边").removeSuffix("那里")
            val queries = listOf(kw, trimmedKw).filter { it.isNotEmpty() }.distinct()
            for (q in queries) {
                if (name == q) return 10000
                if (name.contains(q)) {
                    return 9000 - (name.length - q.length).coerceIn(0, 100) + q.length
                }
                if (addr.contains(q)) {
                    return 8000 - (addr.length - q.length).coerceIn(0, 100) + q.length
                }
                if (q.contains(name) && name.length >= 2) {
                    return 7000 + name.length.coerceAtMost(100)
                }
            }
            val fuzzyKeyword = trimmedKw.ifEmpty { kw }
            return fuzzyNameScore(fuzzyKeyword, name)
        }

        /** 名称的乱序/省略模糊匹配打分；只对长度 >=4 的关键词启用，避免单字误命中。 */
        private fun fuzzyNameScore(kw: String, name: String): Int {
            if (kw.length < 4 || name.length < 3) return 0
            val counts = HashMap<Char, Int>()
            for (c in name) counts[c] = (counts[c] ?: 0) + 1
            var matchedChars = 0
            for (c in kw) {
                val left = counts[c] ?: 0
                if (left > 0) {
                    matchedChars++
                    counts[c] = left - 1
                }
            }
            val charRatio = matchedChars.toFloat() / kw.length
            if (charRatio < 0.8f) return 0

            val kwBigrams = (0 until kw.length - 1).map { kw.substring(it, it + 2) }.toSet()
            val nameBigrams = (0 until name.length - 1).map { name.substring(it, it + 2) }.toSet()
            val shared = kwBigrams.count { it in nameBigrams }
            val bigramRatio = shared.toFloat() / kwBigrams.size
            val minBigramRatio = when {
                kw.length <= 4 -> 0.66f
                kw.length <= 6 -> 0.5f
                else -> 0.45f
            }
            if (shared < 2 || bigramRatio < minBigramRatio) return 0
            // 有缺字时要求更多连续片段证据，降低偏长句子的误匹配概率
            if (charRatio < 0.99f && shared < 3) return 0
            return 5000 + (charRatio * 1000).toInt() + (bigramRatio * 1000).toInt() + shared
        }

        private fun normalize(s: String): String =
            s.lowercase(Locale.ROOT).replace(Regex("[\\s\\p{Punct}，。！？、·（）()\\[\\]【】]"), "")
    }
}