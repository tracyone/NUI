package com.nui.launcher.car

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.nui.launcher.R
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

    private val DOOR_ID_PREFIX = mapOf(
        AREA_DRIVER to "driver",
        AREA_PASSENGER to "passenger",
        AREA_REAR_LEFT to "rear_left",
        AREA_REAR_RIGHT to "rear_right"
    )

    /** 左右转向盲区对应的语音配置 ID（顺序与设置页一致） */
    val TURN_VOICE_IDS: List<String> = listOf("left", "right")

    /** 四个车门开关状态对应的语音配置 ID（顺序与设置页一致） */
    val DOOR_VOICE_IDS: List<String> = listOf(
        "driver_open", "driver_close",
        "passenger_open", "passenger_close",
        "rear_left_open", "rear_left_close",
        "rear_right_open", "rear_right_close"
    )

    private const val KEY_GEAR_VOICE_P = "gear_voice_text_p"
    private const val KEY_GEAR_VOICE_D = "gear_voice_text_d"
    private const val KEY_GEAR_VOICE_N = "gear_voice_text_n"
    private const val KEY_GEAR_VOICE_R = "gear_voice_text_r"
    private const val KEY_TURN_VOICE_LEFT = "turn_voice_text_left"
    private const val KEY_TURN_VOICE_RIGHT = "turn_voice_text_right"
    private const val KEY_TURN_VOICE_ENABLED = "turn_voice_enabled"
    const val DEFAULT_TURN_VOICE_LEFT = "请看左边"
    const val DEFAULT_TURN_VOICE_RIGHT = "请看右边"
    private const val KEY_AUTO_HOLD_VOICE_ENABLED = "auto_hold_voice_enabled"
    private const val KEY_AUTO_HOLD_VOICE_TEXT = "auto_hold_voice_text"

    // 播报方式（旧版全局设置，仅作为未单独配置项的默认值迁移）
    const val VOICE_MODE_TTS = "tts"
    const val VOICE_MODE_AUDIO = "audio"
    const val VOICE_MODE_OFF = "off"
    private const val KEY_VOICE_MODE = "car_voice_mode"
    private const val KEY_VOICE_ITEM_MODE_PREFIX = "car_voice_item_mode_"

    // 转向自定义音频（每个方向独立）
    private const val KEY_TURN_AUDIO_URI_LEFT = "turn_audio_uri_left"
    private const val KEY_TURN_AUDIO_URI_RIGHT = "turn_audio_uri_right"
    private const val KEY_TURN_AUDIO_NAME_LEFT = "turn_audio_name_left"
    private const val KEY_TURN_AUDIO_NAME_RIGHT = "turn_audio_name_right"

    // 档位 / AutoHold 自定义音频文件（用户通过系统文件浏览器选择，持久 URI 授权）
    private const val KEY_GEAR_AUDIO_URI_P = "gear_audio_uri_p"
    private const val KEY_GEAR_AUDIO_URI_D = "gear_audio_uri_d"
    private const val KEY_GEAR_AUDIO_URI_N = "gear_audio_uri_n"
    private const val KEY_GEAR_AUDIO_URI_R = "gear_audio_uri_r"
    private const val KEY_GEAR_AUDIO_NAME_P = "gear_audio_name_p"
    private const val KEY_GEAR_AUDIO_NAME_D = "gear_audio_name_d"
    private const val KEY_GEAR_AUDIO_NAME_N = "gear_audio_name_n"
    private const val KEY_GEAR_AUDIO_NAME_R = "gear_audio_name_r"
    private const val KEY_AUTO_HOLD_AUDIO_URI = "auto_hold_audio_uri"
    private const val KEY_AUTO_HOLD_AUDIO_NAME = "auto_hold_audio_name"

    const val DEFAULT_AUTO_HOLD_VOICE_TEXT = "自动驻车已激活"

    /** 内置预置音频（res/raw Ogg Vorbis）：默认档位提示音 + 车门兜底提示音 */
    data class PresetAudio(val id: String, val resId: Int, val label: String)

    val PRESET_AUDIOS: List<PresetAudio> = listOf(
        PresetAudio("gear_p", R.raw.gear_p, "动力系统已经断开"),
        PresetAudio("gear_d", R.raw.gear_d, "动力系统就绪"),
        PresetAudio("gear_n", R.raw.gear_n, "进入滑行状态"),
        PresetAudio("gear_r", R.raw.gear_r, "倒车请注意"),
        PresetAudio("auto_hold", R.raw.auto_hold, "自动驻车已激活"),
        PresetAudio("door_driver_open", R.raw.door_driver_open, "主驾舱门已开启"),
        PresetAudio("door_driver_close", R.raw.door_driver_close, "主驾舱门已关闭"),
        PresetAudio("door_passenger_open", R.raw.door_passenger_open, "副驾舱门已开启"),
        PresetAudio("door_passenger_close", R.raw.door_passenger_close, "副驾舱门已关闭"),
        PresetAudio("door_rear_left_open", R.raw.door_rear_left_open, "左后门已开启"),
        PresetAudio("door_rear_left_close", R.raw.door_rear_left_close, "左后门已关闭"),
        PresetAudio("door_rear_right_open", R.raw.door_rear_right_open, "右后门已开启"),
        PresetAudio("door_rear_right_close", R.raw.door_rear_right_close, "右后门已关闭")
    )

    private val PRESET_AUDIO_MAP: Map<String, PresetAudio> = PRESET_AUDIOS.associateBy { it.id }

    fun presetAudio(id: String): PresetAudio? = PRESET_AUDIO_MAP[id]

    fun voiceMode(ctx: Context): String {
        val m = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_VOICE_MODE, VOICE_MODE_TTS)
        return when (m) {
            VOICE_MODE_AUDIO, VOICE_MODE_OFF -> m
            else -> VOICE_MODE_TTS
        }
    }

    fun setVoiceMode(ctx: Context, mode: String) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_VOICE_MODE, normalizeVoiceMode(mode)).apply()
    }

    private fun normalizeVoiceMode(mode: String): String = when (mode) {
        VOICE_MODE_AUDIO, VOICE_MODE_OFF -> mode
        else -> VOICE_MODE_TTS
    }

    /** 每一项语音的独立配置 ID（档位 / 车门 / 转向 / 自动驻车） */
    fun gearVoiceId(gear: String): String = "gear_$gear"
    fun doorVoiceId(id: String): String = "door_$id"
    fun turnVoiceId(direction: String): String = "turn_$direction"
    const val AUTO_HOLD_VOICE_ID = "auto_hold"

    private fun itemVoiceModeKey(id: String): String = KEY_VOICE_ITEM_MODE_PREFIX + id

    /**
     * 单项播报方式：语音引擎 / 播放音频 / 关闭。
     * 未单独配置过的旧数据按旧全局开关迁移：转向默认关闭、自动驻车默认开启、其余跟随旧全局方式。
     */
    fun itemVoiceMode(ctx: Context, id: String): String {
        val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(itemVoiceModeKey(id), null)
        if (saved == VOICE_MODE_TTS || saved == VOICE_MODE_AUDIO || saved == VOICE_MODE_OFF) {
            return saved
        }
        if ((id == turnVoiceId("left") || id == turnVoiceId("right")) && !isTurnVoiceEnabled(ctx)) {
            return VOICE_MODE_OFF
        }
        if (id == AUTO_HOLD_VOICE_ID && !isAutoHoldVoiceEnabled(ctx)) {
            return VOICE_MODE_OFF
        }
        return voiceMode(ctx)
    }

    fun setItemVoiceMode(ctx: Context, id: String, mode: String) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(itemVoiceModeKey(id), normalizeVoiceMode(mode)).apply()
    }

    fun gearVoiceMode(ctx: Context, gear: String): String = itemVoiceMode(ctx, gearVoiceId(gear))
    fun doorVoiceMode(ctx: Context, id: String): String = itemVoiceMode(ctx, doorVoiceId(id))
    fun turnVoiceMode(ctx: Context, direction: String): String = itemVoiceMode(ctx, turnVoiceId(direction))
    fun autoHoldVoiceMode(ctx: Context): String = itemVoiceMode(ctx, AUTO_HOLD_VOICE_ID)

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

    private fun gearAudioUriKey(gear: String): String? = when (gear) {
        "P" -> KEY_GEAR_AUDIO_URI_P
        "D" -> KEY_GEAR_AUDIO_URI_D
        "N" -> KEY_GEAR_AUDIO_URI_N
        "R" -> KEY_GEAR_AUDIO_URI_R
        else -> null
    }

    private fun gearAudioNameKey(gear: String): String? = when (gear) {
        "P" -> KEY_GEAR_AUDIO_NAME_P
        "D" -> KEY_GEAR_AUDIO_NAME_D
        "N" -> KEY_GEAR_AUDIO_NAME_N
        "R" -> KEY_GEAR_AUDIO_NAME_R
        else -> null
    }

    fun defaultGearAudioId(gear: String): String = when (gear) {
        "P" -> "gear_p"
        "D" -> "gear_d"
        "N" -> "gear_n"
        "R" -> "gear_r"
        else -> ""
    }

    fun defaultGearAudioLabel(gear: String): String =
        presetAudio(defaultGearAudioId(gear))?.label.orEmpty()

    /** 是否已为该档位选择自定义音频文件（非空 URI） */
    fun gearCustomAudioUri(ctx: Context, gear: String): String {
        val key = gearAudioUriKey(gear) ?: return ""
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty()
    }

    fun gearCustomAudioName(ctx: Context, gear: String): String {
        val key = gearAudioNameKey(gear) ?: return ""
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty()
    }

    /** 选择框显示文字：已选自定义文件显示文件名（带扩展名），否则显示内置默认音频名 */
    fun gearAudioLabel(ctx: Context, gear: String): String {
        if (gearCustomAudioUri(ctx, gear).isNotEmpty()) {
            return gearCustomAudioName(ctx, gear).ifBlank { "自定义音频" }
        }
        return defaultGearAudioLabel(gear)
    }

    fun setGearCustomAudio(ctx: Context, gear: String, uri: String, name: String) {
        val uk = gearAudioUriKey(gear) ?: return
        val nk = gearAudioNameKey(gear) ?: return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(uk, uri).putString(nk, name).apply()
    }

    fun clearGearCustomAudio(ctx: Context, gear: String) {
        val uk = gearAudioUriKey(gear) ?: return
        val nk = gearAudioNameKey(gear) ?: return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(uk).remove(nk).apply()
    }

    fun defaultAutoHoldAudioId(): String = "auto_hold"

    fun defaultAutoHoldAudioLabel(): String =
        presetAudio(defaultAutoHoldAudioId())?.label.orEmpty()

    fun autoHoldCustomAudioUri(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_AUTO_HOLD_AUDIO_URI, "").orEmpty()

    fun autoHoldCustomAudioName(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_AUTO_HOLD_AUDIO_NAME, "").orEmpty()

    fun autoHoldAudioLabel(ctx: Context): String {
        if (autoHoldCustomAudioUri(ctx).isNotEmpty()) {
            return autoHoldCustomAudioName(ctx).ifBlank { "自定义音频" }
        }
        return defaultAutoHoldAudioLabel()
    }

    fun setAutoHoldCustomAudio(ctx: Context, uri: String, name: String) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_AUTO_HOLD_AUDIO_URI, uri)
            .putString(KEY_AUTO_HOLD_AUDIO_NAME, name).apply()
    }

    fun clearAutoHoldCustomAudio(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_AUTO_HOLD_AUDIO_URI).remove(KEY_AUTO_HOLD_AUDIO_NAME).apply()
    }

    private fun doorVoicePrefKey(id: String): String = "door_voice_text_$id"
    private fun doorAudioUriPrefKey(id: String): String = "door_audio_uri_$id"
    private fun doorAudioNamePrefKey(id: String): String = "door_audio_name_$id"

    private fun doorStateId(area: Int, open: Boolean): String? {
        val prefix = DOOR_ID_PREFIX[area] ?: return null
        return prefix + if (open) "_open" else "_close"
    }

    fun defaultDoorAudioId(id: String): String = "door_$id"

    fun defaultDoorVoiceText(id: String): String =
        presetAudio(defaultDoorAudioId(id))?.label.orEmpty()

    fun defaultDoorAudioLabel(id: String): String =
        presetAudio(defaultDoorAudioId(id))?.label.orEmpty()

    /** 车门语音文字；未配置返回默认值，用户清空则返回空串（表示不播报） */
    fun doorVoiceText(ctx: Context, id: String): String {
        if (id !in DOOR_VOICE_IDS) return ""
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(doorVoicePrefKey(id), defaultDoorVoiceText(id)).orEmpty()
    }

    fun setDoorVoiceText(ctx: Context, id: String, text: String) {
        if (id !in DOOR_VOICE_IDS) return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(doorVoicePrefKey(id), text).apply()
    }

    /** 是否已为该车门状态选择自定义音频文件（非空 URI） */
    fun doorCustomAudioUri(ctx: Context, id: String): String {
        if (id !in DOOR_VOICE_IDS) return ""
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(doorAudioUriPrefKey(id), "").orEmpty()
    }

    fun doorCustomAudioName(ctx: Context, id: String): String {
        if (id !in DOOR_VOICE_IDS) return ""
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(doorAudioNamePrefKey(id), "").orEmpty()
    }

    /** 选择框显示文字：已选自定义文件显示文件名，否则显示内置默认音频名 */
    fun doorAudioLabel(ctx: Context, id: String): String {
        if (doorCustomAudioUri(ctx, id).isNotEmpty()) {
            return doorCustomAudioName(ctx, id).ifBlank { "自定义音频" }
        }
        return defaultDoorAudioLabel(id)
    }

    fun setDoorCustomAudio(ctx: Context, id: String, uri: String, name: String) {
        if (id !in DOOR_VOICE_IDS) return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(doorAudioUriPrefKey(id), uri)
            .putString(doorAudioNamePrefKey(id), name).apply()
    }

    fun clearDoorCustomAudio(ctx: Context, id: String) {
        if (id !in DOOR_VOICE_IDS) return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(doorAudioUriPrefKey(id)).remove(doorAudioNamePrefKey(id)).apply()
    }

    /** 该档位的内置默认音频（未选自定义文件时使用） */
    private fun gearAudio(ctx: Context, gear: String): PresetAudio? =
        presetAudio(defaultGearAudioId(gear))

    /** AutoHold 的内置默认音频（未选自定义文件时使用） */
    private fun autoHoldAudio(ctx: Context): PresetAudio? =
        presetAudio(defaultAutoHoldAudioId())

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

    private fun turnVoiceKey(direction: String): String? = when (direction) {
        "left" -> KEY_TURN_VOICE_LEFT
        "right" -> KEY_TURN_VOICE_RIGHT
        else -> null
    }

    fun defaultTurnVoiceText(direction: String): String = when (direction) {
        "left" -> DEFAULT_TURN_VOICE_LEFT
        "right" -> DEFAULT_TURN_VOICE_RIGHT
        else -> ""
    }

    /** 转向语音开关：默认关闭（不发声），开启后按配置文字播报 */
    fun isTurnVoiceEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_TURN_VOICE_ENABLED, false)

    fun setTurnVoiceEnabled(ctx: Context, enabled: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TURN_VOICE_ENABLED, enabled).apply()
    }

    /** 转向盲区语音文字：默认“请看左边/请看右边”，清空则不播报 */
    fun turnVoiceText(ctx: Context, direction: String): String {
        val key = turnVoiceKey(direction) ?: return ""
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, defaultTurnVoiceText(direction)).orEmpty()
    }

    fun setTurnVoiceText(ctx: Context, direction: String, text: String) {
        val key = turnVoiceKey(direction) ?: return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key, text).apply()
    }

    private fun turnAudioUriKey(direction: String): String? = when (direction) {
        "left" -> KEY_TURN_AUDIO_URI_LEFT
        "right" -> KEY_TURN_AUDIO_URI_RIGHT
        else -> null
    }

    private fun turnAudioNameKey(direction: String): String? = when (direction) {
        "left" -> KEY_TURN_AUDIO_NAME_LEFT
        "right" -> KEY_TURN_AUDIO_NAME_RIGHT
        else -> null
    }

    fun turnCustomAudioUri(ctx: Context, direction: String): String {
        val key = turnAudioUriKey(direction) ?: return ""
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty()
    }

    fun turnCustomAudioName(ctx: Context, direction: String): String {
        val key = turnAudioNameKey(direction) ?: return ""
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty()
    }

    fun turnAudioLabel(ctx: Context, direction: String): String {
        if (turnCustomAudioUri(ctx, direction).isNotEmpty()) {
            return turnCustomAudioName(ctx, direction).ifBlank { "自定义音频" }
        }
        return ctx.getString(R.string.voice_audio_select)
    }

    fun setTurnCustomAudio(ctx: Context, direction: String, uri: String, name: String) {
        val uk = turnAudioUriKey(direction) ?: return
        val nk = turnAudioNameKey(direction) ?: return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(uk, uri).putString(nk, name).apply()
    }

    fun clearTurnCustomAudio(ctx: Context, direction: String) {
        val uk = turnAudioUriKey(direction) ?: return
        val nk = turnAudioNameKey(direction) ?: return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(uk).remove(nk).apply()
    }

    /** 按单项播报设置播报左右转向提示：语音引擎 / 自定义音频 / 关闭 */
    fun speakTurnVoice(ctx: Context, direction: String) {
        val tag = when (direction) {
            "left" -> "转向:左"
            "right" -> "转向:右"
            else -> return
        }
        val mode = turnVoiceMode(ctx, direction)
        if (mode == VOICE_MODE_OFF) {
            Log.i(TAG, "$tag 播报方式为关闭，不播报")
            return
        }
        val text = turnVoiceText(ctx, direction).trim()
        speak(
            ctx, tag, text, 0, tag,
            turnCustomAudioUri(ctx, direction), turnCustomAudioName(ctx, direction), mode
        )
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
    @Volatile private var gearChangeOwner: Any? = null
    @Volatile private var gearChangeListener: ((String) -> Unit)? = null
    /** 当前是否处于倒档 R（供桌面自动启动地图/音乐前检查） */
    @Volatile private var reverseGear = false
    fun isReverseGear(): Boolean = reverseGear

    /** 复用现有档位监听回调：档位实际切换时通知（P/D/N/R；不新增属性监听/检测） */
    @Synchronized
    fun setGearChangeListener(owner: Any, listener: ((String) -> Unit)?) {
        if (listener == null) {
            if (gearChangeOwner === owner) {
                gearChangeOwner = null
                gearChangeListener = null
            }
        } else {
            gearChangeOwner = owner
            gearChangeListener = listener
        }
    }

    @Synchronized
    fun start(ctx: Context): Boolean {
        if (started) return true
        val app = ctx.applicationContext
        val pm = CarProps.propertyManagerFor(app) ?: return false
        return try {
            startupGraceUntil = SystemClock.elapsedRealtime() + 1500L

            // 先读当前值做基线，避免把启动时已有状态播报出来
            val wasReverseGear = reverseGear
            val seedGearRaw = readInt(pm, PROP_GEAR_SELECTION, 0) ?: readInt(pm, PROP_CURRENT_GEAR, 0)
            lastGearRaw = seedGearRaw
            lastGear = decodeGear(seedGearRaw)
            reverseGear = lastGear == "R"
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
            // 启动时基线已经是 R 档（或重连后 R 状态变化）也要通知桌面同步关键场景保护
            if (reverseGear != wasReverseGear) {
                val seededGear = lastGear
                val cb = gearChangeListener
                if (seededGear != null && cb != null) {
                    runCatching { cb(seededGear) }
                        .onFailure { Log.w(TAG, "档位基线联动回调失败：${it.message}") }
                }
            }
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
        reverseGear = gear == "R"
        if (reverseGear) Log.i(TAG, "检测到倒档 R：后续自动启动地图/音乐将被阻止")
        val cb = gearChangeListener
        if (cb != null) {
            runCatching { cb(gear) }
                .onFailure { Log.w(TAG, "档位联动回调失败：${it.message}") }
        }
        val mode = gearVoiceMode(ctx, gear)
        if (mode == VOICE_MODE_OFF) {
            Log.i(TAG, "档位:$gear 播报方式为关闭，不播报")
            return
        }
        val text = gearVoiceText(ctx, gear).trim()
        val audio = gearAudio(ctx, gear)
        speak(
            ctx, "档位:$gear", text, audio?.resId ?: 0, audio?.label ?: "档位:$gear",
            gearCustomAudioUri(ctx, gear), gearCustomAudioName(ctx, gear), mode
        )
    }

    private fun onDoorValue(ctx: Context, area: Int, value: Any?) {
        val firstLabel = DOOR_LABELS[area] ?: return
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
        val id = doorStateId(area, open) ?: return
        val mode = doorVoiceMode(ctx, id)
        if (mode == VOICE_MODE_OFF) {
            Log.i(TAG, "车门:$area($id) 播报方式为关闭，不播报")
            return
        }
        val text = doorVoiceText(ctx, id).trim()
        val audio = presetAudio(defaultDoorAudioId(id))
        speak(
            ctx, "车门:$area", text, audio?.resId ?: 0,
            audio?.label ?: "$firstLabel${if (open) "已开启" else "已关闭"}",
            doorCustomAudioUri(ctx, id), doorCustomAudioName(ctx, id), mode
        )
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
        val mode = autoHoldVoiceMode(ctx)
        if (mode == VOICE_MODE_OFF) {
            Log.i(TAG, "AutoHold 播报方式为关闭，不播报")
            return
        }
        val text = autoHoldVoiceText(ctx).trim()
        val audio = autoHoldAudio(ctx)
        speak(
            ctx, "AutoHold", text, audio?.resId ?: 0, audio?.label ?: "AutoHold",
            autoHoldCustomAudioUri(ctx), autoHoldCustomAudioName(ctx), mode
        )
    }

    /**
     * 车控语音统一入口：
     * - 系统语音可用：按用户文字播报；
     * - 系统语音不可用（或初始化失败/无中文包）：播放预置兜底音频，忽略自定义文字；
     * - 初始化中：等待引擎就绪，若最终失败再播放兜底音频。
     */
    private fun speak(
        ctx: Context, tag: String, text: String, fallbackRes: Int, fallbackLabel: String,
        customUri: String = "", customLabel: String = "", mode: String = voiceMode(ctx)
    ) {
        if (mode == VOICE_MODE_OFF) {
            Log.i(TAG, "$tag 播报方式为关闭，不播报")
            return
        }
        Log.i(TAG, "$tag -> ${text.ifEmpty { "（空）" }} mode=$mode")
        val engine = tts ?: NuiTts(ctx.applicationContext).also {
            tts = it
            it.warmUp()
        }
        fun playChosenAudio() {
            if (customUri.isNotEmpty()) {
                Log.i(TAG, "$tag 播放自定义音频 ${customLabel.ifBlank { "自定义音频" }} uri=$customUri")
                engine.playCustomAudio(customUri, customLabel.ifBlank { "自定义音频" }, fallbackRes, fallbackLabel)
            } else if (fallbackRes != 0) {
                Log.i(TAG, "$tag 播放内置音频 $fallbackLabel res=$fallbackRes")
                engine.playFallbackAudio(fallbackRes, fallbackLabel)
            } else {
                Log.i(TAG, "$tag 未选择音频文件，跳过播放")
            }
        }
        if (mode == VOICE_MODE_AUDIO) {
            Log.i(TAG, "$tag 播报方式为播放音频")
            playChosenAudio()
            return
        }
        // 语音引擎模式：不可用时自动回退到音频文件/内置音频
        when (engine.isSystemAvailable()) {
            false -> {
                Log.i(TAG, "$tag 语音引擎不可用，自动播放音频 ${if (customUri.isNotEmpty()) customLabel else fallbackLabel}")
                playChosenAudio()
            }
            null -> {
                if (text.isEmpty()) {
                    Log.i(TAG, "$tag -> 文字为空，不播报")
                    return
                }
                engine.speakOrFallback(text) {
                    Log.i(TAG, "$tag 语音引擎不可用，自动播放音频 ${if (customUri.isNotEmpty()) customLabel else fallbackLabel}")
                    playChosenAudio()
                }
            }
            true -> {
                if (text.isEmpty()) {
                    Log.i(TAG, "$tag -> 文字为空，不播报")
                    return
                }
                engine.speakOrFallback(text) {
                    Log.i(TAG, "$tag 语音播报失败，自动播放音频 ${if (customUri.isNotEmpty()) customLabel else fallbackLabel}")
                    playChosenAudio()
                }
            }
        }
    }
}
