package com.nui.launcher.voice

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.widget.Toast
import com.nui.launcher.NuiToast
import com.nui.launcher.music.MusicHost
import java.util.Locale

/**
 * NUI 通用语音服务（系统语音唯一通道）。
 *
 * 使用 Android 原生 TextToSpeech，引擎由系统/车机预装（如 Pico / 厂商引擎），
 * 免模型加载、响应快，适合低性能车机。内置两套音色偏好（女声小雅 / 男声超文，
 * 以系统引擎声音为准），可在设置中切换；切换瞬间播报自我介绍。
 *
 * 引擎不可用 / 无中文语音包时给出一次性提示，不做任何引擎切换（无备用引擎）。
 * 任何场景（天气、导航、按键反馈等）都可直接调用：
 * ```
 * NuiTts(context).speak("你好")
 * ```
 */
class NuiTts(context: Context) {
    private val core = NuiTtsCore.apply { ensure(context) }

    /** 合成并播放一段文本（后台线程，自动顶掉当前播报） */
    fun speak(text: String) = core.speak(text)

    /** 合成并播放文本；系统引擎不可用/初始化失败/无中文语音包/speak 失败时执行 fallback */
    fun speakOrFallback(text: String, fallback: () -> Unit) = core.speakOrFallback(text, fallback)

    /** 系统引擎不可用时的兜底：播放内置音频资源（同时负责暂停/恢复音乐与 isSpeaking 状态） */
    fun playFallbackAudio(resId: Int, label: String = "") = core.playFallbackAudio(resId, label)

    /** 播放用户从本地文件选择的音频 URI；加载失败时回退到内置兜底音频 */
    fun playCustomAudio(uri: String, label: String, fallbackRes: Int, fallbackLabel: String = "") =
        core.playCustomAudio(uri, label, fallbackRes, fallbackLabel)

    /** 后台预热引擎：提前绑定系统 TTS 引擎，避免首次播报/点击时长时间等待 */
    fun warmUp() = core.warmUp()

    /** 切换音色：立即停止当前播放，用新音色播报自我介绍 */
    fun switchVoice(gender: String) = core.switchVoice(gender)

    /** 停止当前播报 */
    fun stop() = core.stop()

    /** 系统 TTS 引擎是否支持指定音色（male/female）。
     *  引擎未就绪返回 null（未知，调用方应等待后重查）；引擎不可用返回 false；就绪后按实际 voices 判定。 */
    fun supportsVoice(gender: String): Boolean? = core.supportsVoice(gender)

    /** 系统 TTS 引擎可用状态：null=初始化中（未知），true=可用，false=不可用（无引擎/绑定失败/超时） */
    fun isSystemAvailable(): Boolean? = core.isSystemAvailable()

    companion object {
        /** 是否正在播报（静态入口，供音乐歌词在语音打断期间冻结进度）。 */
        fun isSpeaking(): Boolean = NuiTtsCore.isSpeaking()

        /** 熄屏屏蔽：由 MainActivity 收到 SCREEN_OFF/ON 时设置，屏蔽期间不再发起新的语音/兜底音频播放 */
        fun setScreenOffSuppressed(suppressed: Boolean) {
            NuiTtsCore.setScreenOffFlag(suppressed)
        }

        private const val PREFS = "nui_voice"
        private const val KEY_VOICE = "voice_gender"
        const val VOICE_FEMALE = "female"
        const val VOICE_MALE = "male"

        /** 当前选中的音色 */
        fun voiceGender(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_VOICE, VOICE_FEMALE) ?: VOICE_FEMALE

        /** 保存音色选择 */
        fun setVoiceGender(context: Context, gender: String) {
            val v = if (gender == VOICE_MALE) VOICE_MALE else VOICE_FEMALE
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_VOICE, v).apply()
        }
    }
}

/** 单例核心：全局共享同一份系统 TTS 引擎，各场景只占一份 */
private object NuiTtsCore {
    private const val TAG = "NuiTts"
    private const val BIND_TIMEOUT_MS = 5000L

    /** 音色偏好 → 自我介绍用名 */
    private fun selfNameFor(gender: String): String =
        if (gender == NuiTts.VOICE_MALE) "超文" else "小雅"

    private lateinit var appContext: Context

    // ---------- 系统引擎（Android TextToSpeech）状态 ----------
    private var sysTts: TextToSpeech? = null

    @Volatile
    private var sysReady = false

    /** 引擎就绪前排队的播报文本（单条，新文本覆盖旧的） */
    @Volatile
    private var sysPending: String? = null

    /** 与 sysPending 对应的兜底回调：引擎初始化失败/无中文包/播报失败时调用 */
    private var sysPendingFallback: (() -> Unit)? = null

    /** 系统引擎是否真的可用中文（绑定成功但缺中文语音包也算不可用，走兜底） */
    @Volatile
    private var sysZhUsable = false

    /** 正在播放的兜底音频 */
    private var fallbackPlayer: MediaPlayer? = null

    /** pending 入队时刻：引擎绑定慢时，几秒前的旧话再播出来会驴唇不对马嘴
     *  （典型症状：地名导航时嘴里说的是上一次"正在发起回家的导航"），超时直接丢弃 */
    @Volatile
    private var sysPendingAt = 0L

    /** pending 有效期：超过就不播 */
    private const val PENDING_TTL_MS = 8000L

    @Volatile
    private var sysInitFailed = false

    @Volatile
    private var noZhNotified = false

    @Volatile
    private var failNotified = false

    /** 引擎就绪后的声音列表缓存（"语言|名称"字符串，避开 TextToSpeech.Voice 泛型解析问题）：
     *  供 supportsVoice 能力检测（就绪前为 null=未知） */
    @Volatile
    private var sysVoices: List<String>? = null

    /** 播报结束时刻（elapsedRealtime，0=未在播报）。恢复音乐完全按估算时间，
     *  不使用引擎的完成回调。 */
    @Volatile
    private var speakingUntil = 0L
    /** 当前播报 id：用于判断延迟恢复时是否已被新播报覆盖 */
    @Volatile
    private var activeUttId: String? = null
    /** 到期恢复音乐的定时器（新播报/stop 时不残留） */
    private var finishRunnable: Runnable? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 估算：准备时间统一 2s，语速每字 240ms，再留 1s 尾部余量。
     *  只用估算，不依赖引擎的完成回调。 */
    private const val PREP_MS = 2_000L
    private const val SPEECH_MS_PER_CHAR = 240L
    private const val TAIL_MS = 1_000L

    private val worker: HandlerThread by lazy {
        HandlerThread("nui-tts").apply { start() }
    }
    private val handler: Handler by lazy { Handler(worker.looper) }

    fun ensure(context: Context) {
        if (!::appContext.isInitialized) appContext = context.applicationContext
    }

    // ---------- 对外接口 ----------

    fun speak(text: String) = speakInternal(text, null)

    fun speakOrFallback(text: String, fallback: () -> Unit) = speakInternal(text, fallback)

    /** 屏幕已关闭：不再发起新的语音/兜底音频播放（熄屏后任何播放都要停止） */
    @Volatile private var screenOffFlag = false

    fun setScreenOffFlag(suppressed: Boolean) {
        screenOffFlag = suppressed
    }

    private fun isScreenOff(): Boolean {
        if (screenOffFlag) return true
        if (!::appContext.isInitialized) return false
        return runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            pm != null && !pm.isInteractive
        }.getOrDefault(false)
    }

    private fun speakInternal(text: String, fallback: (() -> Unit)?) {
        if (isScreenOff()) {
            Log.i(TAG, "屏幕已关闭，跳过语音播报: $text")
            return
        }
        Log.i(TAG, "speak: $text${if (fallback != null) " (with fallback)" else ""}")
        // 新播报顶掉旧的兜底音频
        mainHandler.post { releaseFallbackPlayer() }
        if (sysInitFailed) {
            fallback?.invoke()
            return
        }
        val t = sysTts
        if (t == null) {
            sysPending = text
            sysPendingFallback = fallback
            sysPendingAt = SystemClock.elapsedRealtime()
            handler.post { initSystemTts() }
            return
        }
        if (!sysReady) {
            sysPending = text
            sysPendingFallback = fallback
            sysPendingAt = SystemClock.elapsedRealtime()
            return
        }
        sysPending = null
        sysPendingFallback = null
        if (!sysZhUsable) {
            Log.w(TAG, "系统语音无中文语音包，改走兜底")
            fallback?.invoke()
            return
        }
        val ok = speakWithSystem(t, text)
        if (!ok) fallback?.invoke()
    }

    /** 后台预热引擎：绑定系统 TTS 引擎（秒级） */
    fun warmUp() {
        if (sysTts == null) handler.post { initSystemTts() }
    }

    fun stop() {
        runCatching { sysTts?.stop() }
        releaseFallbackPlayer()
        cancelFinish()
        speakingUntil = 0L
        if (activeUttId != null) {
            activeUttId = null
            MusicHost.ttsPauseHook?.invoke(false)
        }
    }

    /** 是否正在播报：按播放结束时刻判断，播放完成会提前复位 */
    fun isSpeaking(): Boolean {
        val until = speakingUntil
        if (until == 0L) return false
        if (SystemClock.elapsedRealtime() >= until) {
            speakingUntil = 0L
            return false
        }
        return true
    }

    /** 切换音色：立即用新音色播报自我介绍 */
    fun switchVoice(gender: String) {
        speak("主人好，我是${selfNameFor(gender)}")
    }

    /** 系统引擎是否含指定性别音色（zh 优先，name 含 gender 关键词，与 applySystemVoice 同规则）。
     *  引擎不可用返回 false；初始化中（voices 未知）返回 null。 */
    fun supportsVoice(gender: String): Boolean? {
        if (sysInitFailed) return false
        val voices = sysVoices ?: return null
        val zh = voices.filter { it.startsWith("zh|") }
        val pool = if (zh.isNotEmpty()) zh else voices
        return pool.any { it.substringAfter("|").contains(gender, true) }
    }

    /** 引擎可用状态：初始化中 null、就绪 true、失败/超时 false */
    fun isSystemAvailable(): Boolean? = when {
        sysInitFailed -> false
        sysReady -> true
        else -> null
    }

    // ---------- 系统引擎实现（Android TextToSpeech） ----------

    /** 初始化系统 TTS 引擎。必须在 worker 线程调用（回调同线程，就绪后可立即出声）。
     *  引擎绑定可能超时/失败（设备无系统引擎），5 秒未就绪判定不可用并提示一次。 */
    private fun initSystemTts() {
        if (sysTts != null) return
        Log.i(TAG, "初始化系统语音引擎")
        var created: TextToSpeech? = null
        created = try {
            TextToSpeech(appContext) { status ->
                val t = created ?: sysTts ?: return@TextToSpeech
                if (status == TextToSpeech.SUCCESS) {
                    // 标准做法：初始化时就设置中文并校验支持（避免每次 speak 重复 setLanguage）
                    val lang = t.setLanguage(Locale.SIMPLIFIED_CHINESE)
                    val noZh = lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED
                    // 显式语速/音调（默认 1.0，与引擎行为对齐）
                    t.setSpeechRate(1.0f)
                    t.setPitch(1.0f)
                    val langs = runCatching { t.availableLanguages }.getOrNull()
                    sysVoices = runCatching { t.voices.map { "${it.locale?.language ?: ""}|${it.name}" } }
                        .getOrNull().orEmpty()
                    Log.i(TAG, "系统语音就绪：${t.voice?.name} 可用语言=${langs?.map { it.toString() } ?: "null"} 中文=${!noZh} 声音数=${sysVoices?.size ?: 0}")
                    // 慢引擎可能在 5 秒超时后才完成绑定，此时成功回调要恢复可用状态
                    sysInitFailed = false
                    sysReady = true
                    sysZhUsable = !noZh
                    applySystemVoice()
                    if (noZh && !noZhNotified) {
                        noZhNotified = true
                        Handler(Looper.getMainLooper()).post {
                            NuiToast.show(appContext, "系统语音无中文语音包，无法播报", Toast.LENGTH_SHORT)
                        }
                    }
                    val pendingText = sysPending
                    val pendingFallback = sysPendingFallback
                    sysPending = null
                    sysPendingFallback = null
                    if (pendingText != null) {
                        val age = SystemClock.elapsedRealtime() - sysPendingAt
                        if (age > PENDING_TTL_MS) {
                            Log.w(TAG, "丢弃过期播报(${age}ms): $pendingText")
                        } else if (!sysZhUsable) {
                            pendingFallback?.invoke()
                        } else if (!speakWithSystem(t, pendingText)) {
                            pendingFallback?.invoke()
                        }
                    }
                } else {
                    Log.w(TAG, "系统语音初始化失败: $status")
                    sysInitFailed = true
                    notifyUnavailable()
                    invokePendingFallback()
                }
            }
        } catch (t0: Throwable) {
            Log.w(TAG, "系统语音创建异常: ${t0.message}")
            sysInitFailed = true
            notifyUnavailable()
            invokePendingFallback()
            null
        }
        sysTts = created
        // 超时保护：引擎绑定一直不回回调（设备无系统 TTS 引擎）时，5 秒后判定不可用
        if (created != null) {
            handler.postDelayed({
                if (!sysReady && !sysInitFailed && sysTts === created) {
                    Log.w(TAG, "系统语音引擎绑定超时")
                    sysInitFailed = true
                    notifyUnavailable()
                    invokePendingFallback()
                }
            }, BIND_TIMEOUT_MS)
        }
    }

    /** 用已就绪的系统引擎直接播报。
     *  音乐暂停/恢复不依赖引擎回调：发声前按「暂停按钮」暂停，
     *  按估算（准备 2s + 每字 240ms + 1s）到点后按「播放按钮」恢复。 */
    private fun speakWithSystem(t: TextToSpeech, text: String): Boolean {
        mainHandler.post { releaseFallbackPlayer() }
        val t0 = SystemClock.elapsedRealtime()
        val uttId = "nui_$t0"
        activeUttId = uttId

        // 1) 发声前立即暂停音乐（与点暂停按钮同路径）
        MusicHost.ttsPauseHook?.invoke(true)

        // 2) 估算并定时恢复
        val est = PREP_MS + speechMs(text)
        speakingUntil = t0 + est
        scheduleFinish(uttId, est)

        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            /** 引擎若晚于估算才出声，从出声时刻重新起算，保证不会早恢复 */
            override fun onStart(id: String?) {
                if (id != uttId) return
                val speech = speechMs(text)
                val until = SystemClock.elapsedRealtime() + speech
                if (until > speakingUntil) {
                    speakingUntil = until
                    scheduleFinish(uttId, speech)
                }
            }

            override fun onDone(id: String?) {}

            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {}
        })
        val result = runCatching { t.speak(text, TextToSpeech.QUEUE_FLUSH, null, uttId) }
            .getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            Log.w(TAG, "系统语音 speak 失败: $result text=$text")
            finishSpeaking(uttId)
            return false
        }
        return true
    }

    /** 语音时长估算：每字 240ms + 1s 尾部余量 */
    private fun speechMs(text: String): Long =
        text.length.coerceAtLeast(1).toLong() * SPEECH_MS_PER_CHAR + TAIL_MS

    private fun scheduleFinish(uttId: String, delayMs: Long) {
        cancelFinish()
        val r = Runnable { finishSpeaking(uttId) }
        finishRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelFinish() {
        finishRunnable?.let { mainHandler.removeCallbacks(it) }
        finishRunnable = null
    }

    /** 内置音频兜底播放：与系统 TTS 共用音乐暂停/恢复与 isSpeaking 状态 */
    fun playFallbackAudio(resId: Int, label: String) {
        if (isScreenOff()) {
            Log.i(TAG, "屏幕已关闭，跳过兜底音频: $label")
            return
        }
        Log.i(TAG, "playFallbackAudio: $label res=$resId")
        mainHandler.post {
            val mp = if (resId != 0) runCatching { MediaPlayer.create(appContext, resId) }.getOrNull() else null
            if (mp == null) {
                Log.w(TAG, "兜底音频创建失败 res=$resId")
                activeUttId?.let { finishSpeaking(it) }
                return@post
            }
            startAudioPlayback(mp, label)
        }
    }

    /** 播放用户选择的本地音频文件；失败时回退到内置兜底音频 */
    fun playCustomAudio(uri: String, label: String, fallbackRes: Int, fallbackLabel: String) {
        if (isScreenOff()) {
            Log.i(TAG, "屏幕已关闭，跳过自定义音频: $label")
            return
        }
        Log.i(TAG, "playCustomAudio: $label uri=$uri")
        mainHandler.post {
            val custom = runCatching { MediaPlayer.create(appContext, android.net.Uri.parse(uri)) }.getOrNull()
            if (custom != null) {
                startAudioPlayback(custom, label)
                return@post
            }
            Log.w(TAG, "自定义音频创建失败 uri=$uri，回退 $fallbackLabel res=$fallbackRes")
            val fb = if (fallbackRes != 0) runCatching { MediaPlayer.create(appContext, fallbackRes) }.getOrNull() else null
            if (fb == null) {
                activeUttId?.let { finishSpeaking(it) }
                return@post
            }
            startAudioPlayback(fb, fallbackLabel)
        }
    }

    /** 统一接管一次音频播放（内置或自定义） */
    private fun startAudioPlayback(mp: MediaPlayer, label: String) {
        releaseFallbackPlayer()
        // 停掉可能正在进行的系统 TTS，避免叠加
        runCatching { sysTts?.stop() }
        cancelFinish()
        val t0 = SystemClock.elapsedRealtime()
        val dur = runCatching { mp.duration }.getOrDefault(0).let {
            if (it > 0) it.toLong() else 3000L
        }
        val uttId = "nui_fallback_$t0"
        activeUttId = uttId
        MusicHost.ttsPauseHook?.invoke(true)
        speakingUntil = t0 + dur + 250L
        scheduleFinish(uttId, dur + 250L)
        fallbackPlayer = mp
        mp.setOnCompletionListener { finishSpeaking(uttId) }
        mp.setOnErrorListener { _, _, _ ->
            finishSpeaking(uttId)
            true
        }
        if (!runCatching { mp.start() }.isSuccess) {
            finishSpeaking(uttId)
        }
    }

    private fun releaseFallbackPlayer() {
        val mp = fallbackPlayer ?: return
        fallbackPlayer = null
        runCatching { mp.stop() }
        runCatching { mp.release() }
    }

    private fun invokePendingFallback() {
        val fb = sysPendingFallback
        sysPending = null
        sysPendingFallback = null
        fb?.invoke()
    }

    /** 结束一次播报：解冻歌词 + 恢复音乐（只有当前播报仍有效时才生效） */
    private fun finishSpeaking(uttId: String) {
        if (activeUttId != uttId) return
        cancelFinish()
        activeUttId = null
        releaseFallbackPlayer()
        speakingUntil = 0L
        MusicHost.ttsPauseHook?.invoke(false)
    }

    /** 按当前音色偏好选择系统引擎的声音（zh 优先，name 含 female/male 匹配，找不到用默认） */
    private fun applySystemVoice() {
        val t = sysTts ?: return
        val want = if (NuiTts.voiceGender(appContext) == NuiTts.VOICE_MALE) "male" else "female"
        val voices = runCatching { t.voices }.getOrNull().orEmpty()
        if (voices.isEmpty()) return
        val zh = voices.filter { it.locale?.language.equals("zh", true) }
        val pool = if (zh.isNotEmpty()) zh else voices
        val target = pool.firstOrNull { it.name.contains(want, true) }
            ?: pool.firstOrNull()
        if (target != null && target != t.voice) {
            runCatching { t.voice = target }
            Log.i(TAG, "系统语音音色：${target.name}")
        }
    }

    /** 引擎不可用提示（一次） */
    private fun notifyUnavailable() {
        if (failNotified) return
        failNotified = true
        Handler(Looper.getMainLooper()).post {
            NuiToast.show(appContext, "系统语音不可用", Toast.LENGTH_SHORT)
        }
    }
}
