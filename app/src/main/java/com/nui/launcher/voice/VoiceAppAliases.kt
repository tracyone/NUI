package com.nui.launcher.voice

/**
 * 语音里说的应用名 → 包名。
 *
 * 车机应用的显示名常常是中英混排、带"车机版/车载版"后缀，或者干脆是英文
 * （如酷我音乐叫 "Kuwo Music"、高德叫 "Amap Auto"），语音里说的却是中文常用名。
 * 所以这里维护一张常用别名表；表里没命中的再按显示名做归一化后的精确/包含匹配。
 *
 * 口语里没人会说"哔哩哔哩车机版"，所以匹配前统一把"车机版/车载版/车机/车载/HD"
 * 这类后缀去掉（见 [normalize]），别名表里也只写不带后缀的名字。
 */
object VoiceAppAliases {

    /** 归一化时要剥掉的后缀/修饰词 */
    private val SUFFIX_NOISE = listOf(
        "车机版", "车载版", "车机端", "汽车版", "车机", "车载", "车版", "hd版", "hd", "app", "应用", "客户端"
    )

    /**
     * 语音名称 → 包名候选（按优先级排列，取第一个已安装的）。
     *
     * 同一个应用可能装的是手机版或车机版，包名不同，所以一律给多个候选。
     */
    private val ALIASES: Map<String, List<String>> = mapOf(
        // ---- 音乐 ----
        "酷我" to listOf("cn.kuwo.kwmusiccar", "cn.kuwo.player"),
        "酷我音乐" to listOf("cn.kuwo.kwmusiccar", "cn.kuwo.player"),
        "酷狗" to listOf("com.kugou.android.auto", "com.kugou.android"),
        "酷狗音乐" to listOf("com.kugou.android.auto", "com.kugou.android"),
        "qq音乐" to listOf("com.tencent.qqmusiccar", "com.tencent.qqmusic"),
        "qq" to listOf("com.tencent.qqmusiccar", "com.tencent.qqmusic"),
        "网易云" to listOf("com.netease.cloudmusic"),
        "网易云音乐" to listOf("com.netease.cloudmusic"),
        "汽水" to listOf("com.luna.music.car", "com.luna.music"),
        "汽水音乐" to listOf("com.luna.music.car", "com.luna.music"),
        "咪咕音乐" to listOf("cmcc.wicomjcenter", "cn.emagsoftware.migu"),
        // ---- 音视频 ----
        "哔哩哔哩" to listOf("com.bilibili.bilithings", "tv.danmaku.bili", "tv.danmaku.bilibilihd"),
        "哔哩" to listOf("com.bilibili.bilithings", "tv.danmaku.bili", "tv.danmaku.bilibilihd"),
        "b站" to listOf("com.bilibili.bilithings", "tv.danmaku.bili", "tv.danmaku.bilibilihd"),
        "bilibili" to listOf("com.bilibili.bilithings", "tv.danmaku.bili", "tv.danmaku.bilibilihd"),
        "小破站" to listOf("com.bilibili.bilithings", "tv.danmaku.bili", "tv.danmaku.bilibilihd"),
        "喜马拉雅" to listOf("com.ximalaya.ting.android.car", "com.ximalaya.ting.android"),
        "喜马" to listOf("com.ximalaya.ting.android.car", "com.ximalaya.ting.android"),
        "抖音" to listOf("com.ss.android.ugc.aweme"),
        "快手" to listOf("com.smile.gifmaker"),
        "爱奇艺" to listOf("com.qiyi.video", "com.qiyi.video.pad"),
        "腾讯视频" to listOf("com.tencent.qqlive"),
        "优酷" to listOf("com.youku.phone"),
        "芒果tv" to listOf("com.hunantv.imgo.activity"),
        // ---- 地图 / 出行 ----
        "高德地图" to listOf("com.autonavi.amapauto", "com.autonavi.minimap"),
        "高德" to listOf("com.autonavi.amapauto", "com.autonavi.minimap"),
        "百度地图" to listOf("com.baidu.BaiduMap", "com.baidu.naviauto"),
        // ---- 系统 ----
        "设置" to listOf("com.android.settings"),
        "系统设置" to listOf("com.android.settings"),
        "安卓设置" to listOf("com.android.settings"),
        "安卓系统设置" to listOf("com.android.settings"),
        "车机设置" to listOf("com.android.settings"),
        "设置中心" to listOf("com.android.settings"),
        "setting" to listOf("com.android.settings"),
        "settings" to listOf("com.android.settings"),
        "相机" to listOf("com.android.camera2", "com.android.camera"),
        "拍照" to listOf("com.android.camera2", "com.android.camera"),
        "相册" to listOf("com.android.gallery3d", "com.android.documentsui"),
        "日历" to listOf("com.android.calendar"),
        "时钟" to listOf("com.android.deskclock"),
        "文件" to listOf("com.android.documentsui"),
        "文件管理" to listOf("com.android.documentsui"),
        "应用商店" to listOf("com.android.vending", "com.xiaomi.market", "com.huawei.appmarket"),
        "浏览器" to listOf("com.android.browser", "com.android.chrome"),
        // NUI 自己
        "nui" to listOf("com.nui.launcher"),
        "桌面" to listOf("com.nui.launcher"),
    )

    /**
     * 归一化：小写、去空格、去标点、剥掉"车机版/车载版/车机/车载/HD/APP"这类后缀。
     * "哔哩哔哩车机版" 和 "哔哩哔哩" 归一化后都是 "哔哩哔哩"。
     */
    fun normalize(raw: String): String {
        var s = raw.trim().lowercase()
            .replace(" ", "").replace("\u3000", "")
            .replace(Regex("[，。！？、,.!?;；:：\"'“”‘’]"), "")
        var changed = true
        while (changed) {
            changed = false
            for (n in SUFFIX_NOISE) {
                if (s.length > n.length && s.endsWith(n)) {
                    s = s.removeSuffix(n)
                    changed = true
                }
            }
        }
        return s
    }

    /** 返回该语音名称对应的包名候选（可能为空，也可能多个：按顺序取第一个已安装的） */
    fun candidatesFor(name: String): List<String> {
        val q = normalize(name)
        if (q.isEmpty()) return emptyList()
        ALIASES[q]?.let { return it }
        // "打开酷我音乐播放器" 这类多说几个字的：query 里包含某个 key（取最长的 key，避免"qq"抢跑）
        ALIASES.entries.filter { q.contains(it.key) }
            .maxByOrNull { it.key.length }?.let { return it.value }
        // 只说了 key 的一部分（"喜马"这类已在表内，这里兜住更短的）
        ALIASES.entries.filter { it.key.contains(q) && q.length >= 2 }
            .minByOrNull { it.key.length }?.let { return it.value }
        return emptyList()
    }

    /** 兼容旧调用 */
    fun packagesFor(name: String): List<String> = candidatesFor(name)

    /** 归一化后的候选名（含去掉"音乐/地图"等尾巴的简写），用于显示名模糊匹配 */
    fun matchKeys(name: String): List<String> {
        val q = normalize(name)
        if (q.isEmpty()) return emptyList()
        val list = mutableListOf(q)
        for (tail in listOf("音乐", "地图", "视频", "播放器", "电视")) {
            if (q.length > tail.length && q.endsWith(tail)) list.add(q.removeSuffix(tail))
        }
        return list.distinct()
    }
}