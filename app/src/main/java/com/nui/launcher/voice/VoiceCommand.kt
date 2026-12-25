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
    private val SUMMER_MODE_KEYS = listOf("打开夏天模式", "开启夏天模式", "启动夏天模式")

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

    /** 语音界面的提示语标记：含这些词的整句丢弃 */
    private val HINT_MARKS = listOf("你可以说", "您可以说", "你可以试试", "您可以说", "例如", "比如说", "试试说")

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
        raw.split('\n', '。', '！', '？', '；').forEach { seg ->
            val s = seg.trim()
            if (s.isEmpty()) return@forEach
            if (HINT_MARKS.any { s.contains(it) }) return@forEach
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(s)
        }
        // 保留换行给"导航到北京\n结果"这种情况做截断，去掉其余空白
        return sb.toString().replace(Regex("[ \\t\\u00A0\\u3000]+"), " ").trim()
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