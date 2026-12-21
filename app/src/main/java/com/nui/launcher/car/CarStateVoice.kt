package com.nui.launcher.car

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.nui.launcher.voice.NuiTts
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * 档位 / 四个车门状态变化语音播报。
 *
 * 数据来源（原车固件实机编码，不是 AOSP 标准位掩码）：
 * - 档位：`GEAR_SELECTION`(289408000)，该 ROM 的 VHAL/CarSensor 直接给厂商档位枚举
 *   （见 android.extension.car.CarSensorEventEx）：P=0、D=5、N=6、R=7；DS=4 按 D 处理。
 *   需要 Manifest 声明 android.car.permission.CAR_POWERTRAIN。
 * - 车门：厂商 `VENDOR_CANRX_DOOR_OPEN_STATUS`(641740801)，按区域分四个门：
 *   ROW_1_LEFT=1（主驾）、ROW_1_RIGHT=4（副驾）、ROW_2_LEFT=16（左后）、ROW_2_RIGHT=64（右后）。
 *   值 0=关闭，非 0=打开。本车 VHAL 配置里没有标准 DOOR_POS(373295872)，实测收不到事件。
 *
 * 只在“状态发生变化”时播报，启动先读当前值做基线，避免开机乱报；
 * 播报走 NUI 的唯一系统语音通道 NuiTts。
 */
object CarStateVoice {
    private const val TAG = "CarStateVoice"
    private const val PREFS = "nui_car_auto"

    private const val PROP_GEAR_SELECTION = 289408000
    private const val PROP_CURRENT_GEAR = 289408001
    private const val PROP_DOOR_OPEN_STATUS = 641740801
    private const val PROP_AUTO_HOLD_STATUS = 557858817

    // AVH_STAT：0=关闭，1=待机（白灯），2=已保持（绿灯），3=故障（黄灯）
    private const val AUTO_HOLD_ACTIVE = 2

    // 该 ROM 的 CarSensorEventEx 档位枚举
    private const val GEAR_P = 0
    private const val GEAR_DS = 4
    private const val GEAR_D = 5
    private const val GEAR_N = 6
    private const val GEAR_R = 7

    private const val AREA_DRIVER = 1
    private const val AREA_PASSENGER = 4
    private const val AREA_REAR_LEFT = 16
    private const val AREA_REAR_RIGHT = 64

    private val DOOR_LABELS = mapOf(
        AREA_DRIVER to "主驾舱门",
        AREA_PASSENGER to "副驾舱门",
        AREA_REAR_LEFT to "左后门",
        AREA_REAR_RIGHT to "右后门"
    )

    private val DOOR_AREAS = listOf(AREA_DRIVER, AREA_PASSENGER, AREA_REAR_LEFT, AREA_REAR_RIGHT)

    private const val KEY_GEAR_VOICE_P = "gear_voice_text_p"
    private const val KEY_GEAR_VOICE_D = "gear_voice_text_d"
    private const val KEY_GEAR_VOICE_N = "gear_voice_text_n"
    private const val KEY_GEAR_VOICE_R = "gear_voice_text_r"
    private const val KEY_AUTO_HOLD_VOICE_ENABLED = "auto_hold_voice_enabled"
    private const val KEY_AUTO_HOLD_VOICE_TEXT = "auto_hold_voice_text"

    const val DEFAULT_AUTO_HOLD_VOICE_TEXT = "自动驻车已激活"

    fun defaultGearVoiceText(gear: String): String = when (gear) {
        "P" -> "动力系统已经断开"
        "D" -> "动力系统就绪"
        "N" -> "进入滑行状态"
        "R" -> "倒车请注意"
        else -> ""
    }

    private fun gearVoiceKey(gear: String): String? = when (gear) {
        "P" -> KEY_GEAR_VOICE_P
        "D" -> KEY_GEAR_VOICE_D
        "N" -> KEY_GEAR_VOICE_N
        "R" -> KEY_GEAR_VOICE_R
        else -> null
    }

    /** 读取挂档播报文字；未配置返回默认值，用户清空则返回空串（表示不播报） */
    fun gearVoiceText(ctx: Context, gear: String): String {
        val key = gearVoiceKey(gear) ?: return ""
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, defaultGearVoiceText(gear)).orEmpty()
    }

    fun setGearVoiceText(ctx: Context, gear: String, text: String) {
        val key = gearVoiceKey(gear) ?: return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key, text).apply()
    }

    fun isAutoHoldVoiceEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_HOLD_VOICE_ENABLED, true)

    fun setAutoHoldVoiceEnabled(ctx: Context, enabled: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_HOLD_VOICE_ENABLED, enabled).apply()
    }

    fun autoHoldVoiceText(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_AUTO_HOLD_VOICE_TEXT, DEFAULT_AUTO_HOLD_VOICE_TEXT).orEmpty()

    fun setAutoHoldVoiceText(ctx: Context, text: String) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_AUTO_HOLD_VOICE_TEXT, text).apply()
    }

    private var started = false
    private var listener: Any? = null
    private var tts: NuiTts? = null
    @Volatile private var lastGear: String? = null
    @Volatile private var lastGearRaw: Int? = null
    @Volatile private var gearSeeded = false
    @Volatile private var startupGraceUntil = 0L
    @Volatile private var lastAutoHold: Int? = null
    private val doorOpen = ConcurrentHashMap<Int, Boolean>()

    @Synchronized
    fun start(ctx: Context): Boolean {
        if (started) return true
        val app = ctx.applicationContext
        val pm = CarProps.propertyManagerFor(app) ?: return false
        return try {
            startupGraceUntil = SystemClock.elapsedRealtime() + 1500L

            // 先读当前值做基线，避免把启动时已有状态播报出来
            val seedGearRaw = readInt(pm, PROP_GEAR_SELECTION, 0) ?: readInt(pm, PROP_CURRENT_GEAR, 0)
            lastGearRaw = seedGearRaw
            lastGear = decodeGear(seedGearRaw)
            gearSeeded = lastGear != null
            for (area in DOOR_AREAS) {
                val v = readInt(pm, PROP_DOOR_OPEN_STATUS, area)
                if (v != null) doorOpen[area] = v != 0
            }
            lastAutoHold = readInt(pm, PROP_AUTO_HOLD_STATUS, 0)
            val listenerCls = Class.forName(
                "android.car.hardware.property.CarPropertyManager\$CarPropertyEventListener",
                true,
                pm.javaClass.classLoader
            )
            val handler = InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onChangeEvent" -> {
                        handleEvent(app, args?.getOrNull(0))
                        null
                    }
                    "onErrorEvent" -> {
                        Log.w(TAG, "监听错误 prop=${args?.getOrNull(0)} err=${args?.getOrNull(1)}")
                        null
                    }
                    "toString" -> "NuiCarStateVoiceListener"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> null
                }
            }
            val l = Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls), handler)
            val register = pm.javaClass.getMethod(
                "registerListener",
                listenerCls,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )

            // 优先 GEAR_SELECTION；注册失败再退 CURRENT_GEAR
            val gearOk = try {
                (register.invoke(pm, l, PROP_GEAR_SELECTION, 0f) as? Boolean) ?: false
            } catch (t: Throwable) {
                Log.w(TAG, "注册 GEAR_SELECTION 失败：${t.message}")
                false
            }
            if (!gearOk) {
                try {
                    register.invoke(pm, l, PROP_CURRENT_GEAR, 0f)
                } catch (t: Throwable) {
                    Log.w(TAG, "注册 CURRENT_GEAR 失败：${t.message}")
                }
            }
            try {
                register.invoke(pm, l, PROP_DOOR_OPEN_STATUS, 0f)
            } catch (t: Throwable) {
                Log.w(TAG, "注册 DOOR_OPEN_STATUS 失败：${t.message}")
            }
            try {
                register.invoke(pm, l, PROP_AUTO_HOLD_STATUS, 0f)
            } catch (t: Throwable) {
                Log.w(TAG, "注册 AUTO_HOLD_STATUS 失败：${t.message}")
            }
            listener = l
            started = true
            tts = NuiTts(app).also { it.warmUp() }
            Log.i(TAG, "档位/车门/AutoHold 语音监听已启动")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "启动失败：${t.message}")
            false
        }
    }

    private fun readInt(pm: Any, prop: Int, area: Int): Int? {
        return try {
            val m = pm.javaClass.getMethod(
                "getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            )
            (m.invoke(pm, prop, area) as? Number)?.toInt()
        } catch (_: Throwable) {
            null
        }
    }

    private fun handleEvent(ctx: Context, rawValue: Any?) {
        try {
            if (rawValue == null) return
            val prop = rawValue.javaClass.getMethod("getPropertyId").invoke(rawValue) as Int
            val area = rawValue.javaClass.getMethod("getAreaId").invoke(rawValue) as Int
            val status = rawValue.javaClass.getMethod("getStatus").invoke(rawValue) as Int
            val value = rawValue.javaClass.getMethod("getValue").invoke(rawValue)
            if (status != 0) return
            when (prop) {
                PROP_GEAR_SELECTION, PROP_CURRENT_GEAR -> onGearValue(ctx, value)
                PROP_DOOR_OPEN_STATUS -> onDoorValue(ctx, area, value)
                PROP_AUTO_HOLD_STATUS -> onAutoHoldValue(ctx, value)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "事件解析失败：${t.message}")
        }
    }

    /** 该 ROM 的档位枚举 → P/D/N/R；非四个主档位（L/2/3、故障/中间位等）返回 null */
    private fun decodeGear(value: Any?): String? {
        val n = when (value) {
            is Number -> value.toInt()
            is Boolean -> if (value) 1 else 0
            else -> return null
        }
        return when (n) {
            GEAR_P -> "P"
            GEAR_D, GEAR_DS -> "D"
            GEAR_N -> "N"
            GEAR_R -> "R"
            else -> null
        }
    }

    private fun onGearValue(ctx: Context, value: Any?) {
        val raw = (value as? Number)?.toInt()
        if (raw != null) lastGearRaw = raw
        val gear = decodeGear(value) ?: return
        val prev = lastGear
        if (!gearSeeded) {
            if (SystemClock.elapsedRealtime() <= startupGraceUntil) {
                lastGear = gear
                gearSeeded = true
                Log.i(TAG, "档位基线 gear=$gear")
                return
            }
            gearSeeded = true
        }
        if (gear == prev) return
        lastGear = gear
        val text = gearVoiceText(ctx, gear).trim()
        if (text.isEmpty()) {
            Log.i(TAG, "档位:$gear -> 文字为空，不播报")
            return
        }
        speak(ctx, "档位:$gear", text)
    }

    private fun onDoorValue(ctx: Context, area: Int, value: Any?) {
        val label = DOOR_LABELS[area] ?: return
        val open = when (value) {
            is Boolean -> value
            is Number -> {
                val n = value.toInt()
                if (n < 0) return
                n != 0
            }
            else -> return
        }
        val prev = doorOpen.put(area, open)
        if (prev == open) return
        if (prev == null && SystemClock.elapsedRealtime() <= startupGraceUntil) {
            Log.i(TAG, "车门基线 area=$area open=$open")
            return
        }
        val text = if (open) "${label}已开启" else "${label}已关闭"
        speak(ctx, "车门:$area", text)
    }

    private fun onAutoHoldValue(ctx: Context, value: Any?) {
        val n = when (value) {
            is Number -> value.toInt()
            is Boolean -> if (value) 1 else 0
            else -> return
        }
        val prev = lastAutoHold
        if (prev == null) {
            lastAutoHold = n
            Log.i(TAG, "AutoHold 基线 value=$n")
            return
        }
        if (n == prev) return
        lastAutoHold = n
        Log.i(TAG, "AutoHold 状态 $prev -> $n")
        if (n != AUTO_HOLD_ACTIVE) return
        if (!isAutoHoldVoiceEnabled(ctx)) {
            Log.i(TAG, "AutoHold 语音开关关闭，不播报")
            return
        }
        val text = autoHoldVoiceText(ctx).trim()
        if (text.isEmpty()) {
            Log.i(TAG, "AutoHold 播报文字为空，不播报")
            return
        }
        speak(ctx, "AutoHold", text)
    }

    private fun speak(ctx: Context, tag: String, text: String) {
        Log.i(TAG, "$tag -> $text")
        val engine = tts ?: NuiTts(ctx.applicationContext).also {
            tts = it
            it.warmUp()
        }
        engine.speak(text)
    }
}
