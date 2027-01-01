package com.heybox.checkin.data

/** 每个平台最多两个账号，槽位 0 / 1。 */
internal const val MAX_ACCOUNTS_PER_PLATFORM = 2

internal const val JAVBUS_HOST = "www.javbus.com"
internal const val ZHIDAO_HOST = "www.1wwh.net"

/** 论坛凭据按已确认主站隔离，本地和迁移包均不能跨站复用。 */
internal fun Platform.credentialKey(base: String): String = when (this) {
    Platform.JAVBUS -> "$base:$JAVBUS_HOST"
    Platform.ZHIDAO -> "$base:$ZHIDAO_HOST"
    else -> base
}

/** 总上限跟着平台数走：每平台满槽时也不能被总上限挡在门外。 */
internal val MAX_ACCOUNTS_TOTAL = MAX_ACCOUNTS_PER_PLATFORM * Platform.entries.size

/**
 * 支持的平台。`id` 会写进 JSON / 备份，不要随意改；新平台只往后加，
 * 槽位编码用的是 ordinal，插在中间会让已存的账号串位。
 */
enum class Platform(val id: String, val label: String) {
    HEYBOX("heybox", "小黑盒"),
    BILIBILI("bilibili", "B站"),
    TIEBA("tieba", "贴吧"),
    NETEASE("netease", "网易云音乐"),
    MIHOYO("mihoyo", "米游社"),
    SKLAND("skland", "森空岛"),
    KURO("kuro", "库街区"),
    SONKWO("sonkwo", "杉果"),
    WEIBO("weibo", "微博"),
    CLOUD189("cloud189", "天翼云盘"),
    SMZDM("smzdm", "什么值得买"),
    QUARK("quark", "夸克网盘"),
    VIVO("vivo", "vivo社区"),
    ZAIMANHUA("zaimanhua", "再漫画"),
    QIDIAN("qidian", "起点读书"),
    BAIDUPAN("baidupan", "百度网盘"),
    WORKBUDDY("workbuddy", "WorkBuddy"),
    OPPO("oppo", "OPPO商城"),
    MT("mt", "MT论坛"),
    JAVBUS("javbus", "老司机论坛"),
    FOURK2("4k2", "4k2社区"),
    ZHIDAO("zhidao", "知道漫画"),
    ;

    /** 有登录奖励的站点：自检不主动访问，登录和日常执行共用当天的记录。 */
    val rewardsLogin: Boolean get() = this == JAVBUS || this == FOURK2

    companion object {
        fun fromId(id: String?): Platform =
            entries.firstOrNull { it.id == id } ?: HEYBOX
    }
}
