package com.nui.launcher.voice

/**
 * 语音助手界面里识别出的指令。
 *
 * 车机语音助手（百度 CoDriver）把用户说的话显示在自己的界面上，NUI 通过无障碍读到这些文字，
 * 再转成下面几种可以执行的动作。只做保守解析：认不出的一律忽略，不猜。
 */
sealed interface VoiceCommand {

    /** 回家：高德已保存的家庭地址 */
    data object NaviHome : VoiceCommand

    /** 去公司：高德已保存的公司地址 */
    data object NaviCompany : VoiceCommand

    /** 导航到某地：把地名交给高德搜索（具体路线由高德自己算） */
    data class NaviSearch(val dest: String) : VoiceCommand

    /** 结束导航：给高德发送 KEY_TYPE=10010 结束当前导航 */
    data object NaviStop : VoiceCommand

    /** 打开应用：按应用名称匹配已安装应用 */
    data class OpenApp(val name: String) : VoiceCommand

    /** 打开 NUI 自己的桌面设置弹窗 */
    data object OpenLauncherSettings : VoiceCommand

    /** 夏天模式：下一次锁车四窗精确留一条最小缝隙（一次性） */
    data object SummerMode : VoiceCommand

    /** 点歌：把“我想听/我要听/播放”后面的文字交给绑定的音乐 App 搜索 */
    data class MusicSearch(val query: String) : VoiceCommand

    /** 泛化听歌（如“我要听歌”“播放音乐”）：未在播放时让绑定的音乐 App 开始播放 */
    data object MusicPlay : VoiceCommand
}

/**
 * 语音文本 → 指令。
 *
 * 规则（按优先级）：
 *  0. 含「结束导航 / 关闭导航」→ 结束高德当前导航；
 *  1. 含「导航到 / 导航去 / 导航至」，取其后文字；文字含「回家」→ 回家，含「公司」→ 去公司，
 *     其余当地名交给高德搜索；
 *  2. 含「打开 / 启动 / 运行」，取其后文字，匹配已安装应用。
 *
 * 语音界面里常有「你可以说：导航到xxx」这类提示语，解析前先按句剔除，避免把提示当指令执行。
 */
object VoiceCommandParser {

    private val STOP_NAVI_KEYS = listOf("结束导航", "关闭导航")
    private val NAV_KEYS = listOf("导航到", "导航去", "导航至", "导航回")
    private val OPEN_KEYS = listOf("打开", "启动", "运行")
    private val MUSIC_KEYS = listOf(
        "我想听", "我要听", "我想放", "我要放", "播放", "播一首",
        "来一首", "放一首", "来首", "放首",
    )
    private val SUMMER_MODE_KEYS = listOf("打开夏天模式", "开启夏天模式", "启动夏天模式")
    /** 没有具体搜索内容的泛化说法，不交给酷我搜成一首叫“歌/音乐”的歌 */
    private val GENERIC_MUSIC_QUERIES = setOf("歌", "歌曲", "音乐", "首歌", "一首歌", "听歌", "点歌")

    /**
     * 车身控制类说法：这些由车机语音助手自己执行（车窗/座椅/空调/灯光…），
     * 不属于"打开应用"，遇到要整条忽略，否则"打开座椅加热"会被当成找应用。
     */
    private val CAR_CONTROL_WORDS = listOf(
        "车窗", "天窗", "遮阳帘", "窗帘", "座椅", "加热", "通风", "制冷", "除霜", "除雾",
        "后视镜", "雨刮", "雨刷", "大灯", "远光", "近光", "灯光", "氛围灯", "阅读灯",
        "驾驶模式", "空气净化", "内循环", "外循环", "空调", "温度", "风量", "风速", "风向",
        "音量", "蓝牙", "热点", "wifi", "WiFi", "雷达", "尾门", "后备箱", "充电口",
        "方向盘", "档位", "手刹", "巡航", "泊车", "喇叭", "童锁", "阅读",
    )

    /**
     * 语音界面的提示语标记：含这些词的整句丢弃。
     * 原有：你可以说/您可以说/你可以试试/例如/比如说/试试说；
     * 本次按原车 DuerOS 资源补充：
     *  - item_conversation_nlp_guide.xml：「您可以这样问我：」
     *  - arrays.xml screenTips：「您可以问小度：」
     */
    private val HINT_MARKS = listOf(
        "你可以说", "您可以说", "你可以试试", "例如", "比如说", "试试说",
        "您可以这样问我", "您可以问小度",
    )

    /**
     * 帮助提示里跟听歌/放音相关的示例指令黑名单。
     *
     * 只在当前整屏快照带提示语标记时才过滤（见 [stripHints]）：
     * 语音助手停留时会把「我要听刘德华的歌」「播放蓝牙音乐」「我要听歌」当成帮助文案显示，
     * 这些句子现在会被听歌关键字匹配，变成自动搜歌/放歌；但用户自己真的说「我要听歌」时不能拦。
     */
    private val MUSIC_HINT_BLACKLIST = listOf(
        // dialog_main.xml / screenTips / item_conversation_nlp_guide.xml
        "我要听歌",
        "播放音乐",
        "播放蓝牙音乐",
        "我要听刘德华的歌",
        // strings.xml help_music_content
        "我要听李荣浩的歌",
        "我要听几个你",
        "我要听张磊的南山南",
        // arrays.xml help_child_text_cn7c / help_group_text
        "播放usb音乐",
        "播放qq音乐",
        "播放我的收藏",
        "播放推荐歌单",
        "我想听xxx",
        "播放xxx",
        "我想听我的歌单",
        "我想听车载歌单",
        "我想听最近的播放列表",
        "我想听qq音乐",
        "我想听相声评书",
        "我要听广播",
        "我要听fm",
        "我要听am",
        "我要听xx新闻",
        "播放xx新闻",
        "搜索xx新闻",
    )

    /**
     * 演示地名黑名单。
     *
     * 语音助手的"你可以说"提示里写死了「导航到百度国际大厦」这类示例，而且常常单独成行
     * （"你可以说："那一行会被 [stripHints] 丢掉，剩下这行就成了一条"看起来像指令"的文字）。
     * 命中就整条忽略，不交给高德搜，免得把演示文案变成一次真实导航。
     */
    private val DEMO_PLACE_BLACKLIST = listOf("百度国际大厦")

    /** 末尾的语气词/标点，避免地名里带上"吧""呢"之类 */
    private const val TAIL_PUNCT = "，。！？、,.!?;；:：\"'“”‘’ 　"

    fun parse(raw: String): VoiceCommand? {
        val text = stripHints(raw)
        if (text.isEmpty()) return null

        if (isSummerMode(text)) return VoiceCommand.SummerMode
        if (STOP_NAVI_KEYS.any { text.contains(it) }) return VoiceCommand.NaviStop
        findKeyword(text, NAV_KEYS)?.let { (index, key) ->
            val dest = trimTail(text.substring(index + key.length))
            if (dest.isNotEmpty() && !isBlacklisted(dest)) return navCommand(dest)
        }
        if (isLauncherSettings(text)) return VoiceCommand.OpenLauncherSettings
        findKeyword(text, OPEN_KEYS)?.let { (index, key) ->
            val name = trimTail(text.substring(index + key.length))
            if (name.isNotEmpty() && !isCarControl(name)) return VoiceCommand.OpenApp(name)
        }
        findKeyword(text, MUSIC_KEYS)?.let { (index, key) ->
            val query = trimTail(text.substring(index + key.length))
            if (query.isEmpty() || query in GENERIC_MUSIC_QUERIES) {
                if (!isCarControl(query)) return VoiceCommand.MusicPlay
            } else if (!isCarControl(query)) {
                return VoiceCommand.MusicSearch(query)
            }
        }
        return null
    }

    /** “打开夏天模式”：允许识别结果里带空白，必须完整出现该短语 */
    private fun isSummerMode(text: String): Boolean {
        val compact = text.replace(Regex("\\s+"), "")
        return SUMMER_MODE_KEYS.any { compact.contains(it) }
    }

    /** “打开桌面设置 / NUI 设置”：专指 NUI 桌面设置弹窗，不抢系统“设置” */
    private fun isLauncherSettings(text: String): Boolean {
        val compact = text.replace(Regex("\\s+"), "").lowercase()
        if (compact.contains("关闭") || compact.contains("退出")) return false
        return compact.contains("桌面设置") || compact.contains("nui设置")
    }

    /** 命中演示地名：整条丢弃，不让提示文案变成一次真实导航 */
    private fun isBlacklisted(dest: String): Boolean =
        DEMO_PLACE_BLACKLIST.any { dest.contains(it, ignoreCase = true) }

    /**
     * 车身控制说法：整句里出现就交还给语音助手，NUI 不接管。
     * 数字、"度/档/级"也算（"打开空调到24度""打开风量三档"）。
     */
    private fun isCarControl(name: String): Boolean {
        if (CAR_CONTROL_WORDS.any { name.contains(it, ignoreCase = true) }) return true
        if (name.any { it.isDigit() }) return true
        return name.contains("度") || name.contains("档") || name.contains("级")
    }

    /**
     * 只有整句就是"回家/去公司"这类，才走家庭/公司地址；
     * "导航到公司附近的加油站"这种要当地名去搜，不能被"公司"两个字带偏。
     */
    private fun navCommand(dest: String): VoiceCommand {
        val d = dest.trim().removePrefix("去").removePrefix("到").removePrefix("回").trim()
        return when (d) {
            "家", "家里", "我的家" -> VoiceCommand.NaviHome
            "公司", "单位", "我的公司", "我的单位" -> VoiceCommand.NaviCompany
            else -> VoiceCommand.NaviSearch(dest)
        }
    }

    /** 找到最靠前的关键词（同一位置取更长的那个，避免"导航"抢在"导航到"前面） */
    private fun findKeyword(text: String, keys: List<String>): Pair<Int, String>? {
        var best: Pair<Int, String>? = null
        keys.forEach { key ->
            val i = text.indexOf(key)
            if (i < 0) return@forEach
            val cur = best
            if (cur == null || i < cur.first || (i == cur.first && key.length > cur.second.length)) {
                best = i to key
            }
        }
        return best
    }

    /** 按句去掉提示语，并把换行/空白压掉，方便做 indexOf */
    private fun stripHints(raw: String): String {
        val sb = StringBuilder()
        // 整屏里出现"您可以说/您可以这样问我"等提示标记时，同一屏里的帮助示例句也按提示处理；
        // 用户单独说"我要听歌"不会带这些标记，因此不会误拦截真实指令。
        val hintContext = HINT_MARKS.any { raw.contains(it) }
        raw.split('\n', '。', '！', '？', '；').forEach { seg ->
            val s = seg.trim()
            if (s.isEmpty()) return@forEach
            if (HINT_MARKS.any { s.contains(it) }) return@forEach
            if (hintContext && isMusicHintLine(s)) return@forEach
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(s)
        }
        // 保留换行给"导航到北京\n结果"这种情况做截断，去掉其余空白
        return sb.toString().replace(Regex("[ \\t\\u00A0\\u3000]+"), " ").trim()
    }

    /** 帮助提示里的听歌示例句（只在提示语上下文中调用） */
    private fun isMusicHintLine(line: String): Boolean {
        val s = line.trim { it in TAIL_PUNCT }
        return MUSIC_HINT_BLACKLIST.any { s.contains(it, ignoreCase = true) }
    }

    /** 去掉尾部的标点、语气词，以及换行之后的其它行（界面上常常还有别的文案） */
    private fun trimTail(s0: String): String {
        var s = s0
        val nl = s.indexOf('\n')
        if (nl >= 0) s = s.substring(0, nl)
        s = s.trim().trim { it in TAIL_PUNCT }
        // 反复去掉"吧/呢/啊"这类语气词（可能有多个）
        while (s.isNotEmpty() && s.last() in "吧呢啊呀哦嘛吗啦了") {
            s = s.dropLast(1).trim { it in TAIL_PUNCT }
        }
        return s
    }
}