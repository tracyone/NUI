package com.nui.launcher.weather

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 车机自带"百度车载天气"接口客户端。
 *
 * 来源：伊兰特 CN7c 固件里 DuerOS（com.baidu.che.codriver）的
 *      `com.baidu.che.codriver.request.b#w()` + `i.c.a#b()` + `h.b.d#a()`。
 *
 * 为什么要用它：车机 SIM 只放行白名单域名，公网天气源（Open-Meteo 等）拿不到网，
 * 而 `vehicle.baidu.com` 是原车天气自己在用的域名，必然放行。
 *
 * 特点：
 *  - 不需要登录态、不需要 token；签名只是"证明知道渠道密钥"，密钥是 APK 里明文的固定串
 *  - 坐标必须是 BD09（coordtype=2），本类内部自动做 WGS84 → BD09 转换
 *  - 返回：当前实况 + 5 天预报 + 生活指数 + 行车提示（没有逐小时数据）
 */
object BaiduWeatherApi {

    private const val TAG = "NUI.Weather.Baidu"

    private const val ENDPOINT = "https://vehicle.baidu.com/iovservice/weather/weathersearch"
    private const val USER_AGENT = "dueros/okhttp/3.9.0"

    // 渠道常量：来自 DuerOS.apk 的 assets/channel_config
    // 1004007003,hyundai_dn8c,jTJdctVrHu,0OuGq#p%v6,154786
    //     cn          ak       prefix      suffix      serviceId
    private const val CHANNEL_CN = "1004007003"
    private const val CHANNEL_AK = "hyundai_dn8c"
    private const val SIGN_PREFIX = "jTJdctVrHu"
    private const val SIGN_SUFFIX = "0OuGq#p%v6"
    private const val ORIGIN_PKG = "com.baidu.che.codriver"

    /** 单日预报 */
    data class Day(
        val date: String,      // "2026-12-10"
        val text: String,      // "雷阵雨转暴雨"
        val minC: Float,
        val maxC: Float,
    )

    /** 接口解析结果 */
    data class Weather(
        val city: String,          // "珠海市"
        val county: String,        // "香洲区"
        val tempC: Float,          // 当前温度
        val condition: String,     // 当前天气现象文本，如 "阴"
        val humidity: Int,         // %
        val windLevel: Int,        // 风力等级
        val windDirText: String,   // "东北风"
        val precipitation: Float,  // 当前降水量（mm），-1 = 无数据
        val precipitationType: String, // 当前降水类型，如 "无雨雪" / "小雨"
        val pm25: Int,             // -1 = 无数据
        val pm25Level: String,     // "优"
        val updateTime: String,    // "2026-12-10 13:50"
        val daily: List<Day>,      // 5 天
        val driverTips: String,    // 行车提示（可能为空）
    )

    /**
     * 拉取天气。失败返回 null（网络异常、签名错、errno != 0 都归为 null）。
     *
     * @param lat WGS84 纬度（Android LocationManager 给的原值）
     * @param lon WGS84 经度
     */
    fun fetch(lat: Double, lon: Double, timeoutMs: Int = 8000): Weather? {
        val bd = wgs84ToBd09(lat, lon)
        val crd = String.format(java.util.Locale.US, "%.6f_%.6f", bd[1], bd[0])  // 经度_纬度

        val params = linkedMapOf(
            "coordtype" to "2",
            "word" to "weather",
            "crd" to crd,
            "av" to "5",
            "ak" to CHANNEL_AK,
            "cn" to CHANNEL_CN,
            "pkg" to ORIGIN_PKG,
            "packagename" to ORIGIN_PKG,
        )
        params["sign"] = sign(params)

        val body = params.entries.joinToString("&") { (k, v) ->
            "$k=${URLEncoder.encode(v, "UTF-8")}"
        }

        return try {
            val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()

            if (text.isBlank()) {
                Log.w(TAG, "响应为空 http=$code")
                return null
            }
            val json = JSONObject(text)
            val errno = json.optInt("errno", -1)
            if (errno != 0) {
                Log.w(TAG, "接口返回错误 errno=$errno msg=${json.optString("err_msg")}")
                return null
            }
            parse(json)
        } catch (e: Exception) {
            Log.w(TAG, "请求失败: ${e.message}")
            null
        }
    }

    // ==================== 解析 ====================

    private fun parse(root: JSONObject): Weather? {
        val arr = root.optJSONArray("result") ?: return null
        if (arr.length() == 0) return null
        val r = arr.getJSONObject(0)

        val cur = r.optJSONObject("weather") ?: JSONObject()
        val tempRaw = cur.optString("temperature").ifBlank { r.optString("current_temp") }
        val temp = numOr(tempRaw, Float.NaN)

        val daily = mutableListOf<Day>()
        val list = r.optJSONObject("data")?.optJSONArray("list")
        if (list != null) {
            for (i in 0 until list.length()) {
                val d = list.getJSONObject(i)
                val (lo, hi) = parseTempRange(d.optString("temp"))
                daily += Day(
                    date = d.optString("date"),
                    text = d.optString("weather"),
                    minC = lo,
                    maxC = hi,
                )
            }
        }

        val condition = cur.optString("weather").ifBlank {
            daily.firstOrNull()?.text ?: ""
        }
        val tips = r.optJSONObject("mind_tts")?.optString("driver_tips")
            .orEmpty()
            .trim()
            .let { if (it == "null") "" else it }

        return Weather(
            city = r.optString("city"),
            county = r.optString("county"),
            tempC = if (temp.isNaN()) (daily.firstOrNull()?.maxC ?: 0f) else temp,
            condition = condition,
            humidity = numOr(cur.optString("humidity"), 0f).toInt(),
            windLevel = numOr(cur.optString("wind_power_num"), 0f).toInt(),
            windDirText = cur.optString("wind_direction"),
            precipitation = numOr(cur.optString("precipitation"), -1f),
            precipitationType = cur.optString("precipitation_type").trim(),
            pm25 = numOr(r.optString("pm25"), -1f).toInt(),
            pm25Level = r.optString("pm25_level"),
            updateTime = cur.optString("update_time"),
            daily = daily,
            driverTips = tips,
        )
    }

    /** "16℃~20℃" → (16, 20)；单值时两个都取该值 */
    private fun parseTempRange(s: String): Pair<Float, Float> {
        val parts = s.replace("℃", "").split("~", "-", "～").filter { it.isNotBlank() }
        val lo = parts.getOrNull(0)?.let { numOr(it, 0f) } ?: 0f
        val hi = if (parts.size > 1) numOr(parts[1], lo) else lo
        return lo to hi
    }

    /** "19" / "19℃" / "73" / "-1" → Float；失败返回 fallback */
    private fun numOr(s: String, fallback: Float): Float {
        if (s.isBlank()) return fallback
        val cleaned = s.trim().removeSuffix("℃").removeSuffix("°C").trim()
        return cleaned.toFloatOrNull() ?: fallback
    }

    // ==================== 签名 ====================

    /**
     * sign = md5(prefix + "k=URLEncode(v)" 按 key 升序直接相连 + suffix)，32 位小写。
     * 注意：段之间不能加 & 之类的分隔符，加了服务端就 100120 sign error。
     */
    private fun sign(params: Map<String, String>): String {
        val raw = StringBuilder()
        for (k in params.keys.sorted()) {
            raw.append(k).append('=').append(URLEncoder.encode(params[k], "UTF-8"))
        }
        val md = MessageDigest.getInstance("MD5")
        val digest = md.digest((SIGN_PREFIX + raw + SIGN_SUFFIX).toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    // ==================== 坐标转换 WGS84 → BD09 ====================

    private const val PI = 3.1415926535897932384626
    private const val AXIS = 6378245.0
    private const val EE = 0.00669342162296594323
    private const val X_PI = PI * 3000.0 / 180.0

    /** @return doubleArrayOf(lat, lon) BD09 */
    fun wgs84ToBd09(lat: Double, lon: Double): DoubleArray {
        if (lat < 0.0 || lat > 55.0 || lon < 70.0 || lon > 140.0) {
            return doubleArrayOf(lat, lon)   // 境外不做偏移
        }
        val gcj = wgs84ToGcj02(lat, lon)
        val z = sqrt(gcj[0] * gcj[0] + gcj[1] * gcj[1]) + 0.00002 * sin(gcj[0] * X_PI)
        val theta = kotlin.math.atan2(gcj[0], gcj[1]) + 0.000003 * cos(gcj[1] * X_PI)
        val bdLat = z * sin(theta) + 0.006
        val bdLon = z * cos(theta) + 0.0065
        return doubleArrayOf(bdLat, bdLon)
    }

    private fun wgs84ToGcj02(lat: Double, lon: Double): DoubleArray {
        var dLat = transformLat(lon - 105.0, lat - 35.0)
        var dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((AXIS * (1 - EE)) / (magic * sqrtMagic) * PI)
        dLon = (dLon * 180.0) / (AXIS / sqrtMagic * cos(radLat) * PI)
        return doubleArrayOf(lat + dLat, lon + dLon)
    }

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLon(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }
}