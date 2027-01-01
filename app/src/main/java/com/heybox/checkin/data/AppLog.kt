package com.heybox.checkin.data

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App 内日志：用户遇到问题时抓一份发出来，比让他描述现象有用得多。
 *
 * 记什么：每个 HTTP 请求与响应（路径、状态、耗时、响应体摘要）、每个执行阶段、
 * 失败时的完整堆栈。只记 App 自己的事，不采集 logcat。
 *
 * 绝不记什么：账号凭据。手机号、pkey、token、heybox_id、签名参数一律脱敏——
 * 日志会通过微信发出去，等同于公开发布。
 *
 * 落在 filesDir（应用私有目录），不进备份、不进配置导出。保留 7 天、单个文件上限 256 KB。
 */
object AppLog {

    private const val DIR = "logs"
    private const val FILE = "heybox.log"
    private const val MAX_BYTES = 256L * 1024
    private const val KEEP_DAYS = 7

    /** 单条响应体最多留这么多字符：够看清结构，又不会把日志撑爆。 */
    private const val MAX_BODY_CHARS = 2_000

    /** 超过这个长度就折叠成摘要：一行看清状态，不占日志篇幅。 */
    private const val MAX_BRIEF_CHARS = 400

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA)
    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)

    /**
     * 写日志的专用线程。
     *
     * 写日志是文件 I/O + 一堆正则，调用方可能是主线程（闹钟重排、广播接收器）。
     * 挪到一条专用线程上，调用方只管排队。
     */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "heybox-log").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    /** 队列里还没写完的条数；[flush] 用它判断排空没有。 */
    private val pending = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var file: File? = null

    private fun file(context: Context): File =
        file ?: synchronized(this) {
            file ?: File(File(context.filesDir, DIR), FILE).also {
                it.parentFile?.mkdirs()
                file = it
            }
        }

    /** 所有写入都从这里过一道脱敏：调用方传什么进来都不会把凭据漏出去。 */
    fun write(context: Context, level: String, tag: String, message: String) {
        val app = context.applicationContext
        pending.incrementAndGet()
        runCatching {
            writer.execute {
                try {
                    val safe = redact(message)
                    val line = buildString {
                        append(timeFormat.format(Date()))
                        append(' ')
                        append(level)
                        append(' ')
                        append(tag)
                        append(": ")
                        append(safe.replace('\n', ' '))
                    }
                    runCatching {
                        synchronized(this) {
                            val target = file(app)
                            target.appendText(line + "\n")
                            trim(target)
                        }
                    }
                } finally {
                    pending.decrementAndGet()
                }
            }
        }.onFailure {
            // 队列拒绝（进程快退了）：退回到同步写，别把这条日志丢了
            pending.decrementAndGet()
            writeNow(app, level, tag, message)
        }
    }

    /** 同步写一条：队列不可用时的退路。 */
    private fun writeNow(context: Context, level: String, tag: String, message: String) {
        val safe = redact(message)
        val line = buildString {
            append(timeFormat.format(Date()))
            append(' ')
            append(level)
            append(' ')
            append(tag)
            append(": ")
            append(safe.replace('\n', ' '))
        }
        runCatching {
            synchronized(this) {
                val target = file(context)
                target.appendText(line + "\n")
                trim(target)
            }
        }
    }

    /**
     * 等队列排空。
     *
     * 崩溃前、给用户看日志前要用：不然最后那几条还没落盘。
     */
    fun flush(timeoutMs: Long = 2_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (pending.get() > 0 && System.currentTimeMillis() < deadline) {
            runCatching { Thread.sleep(10) }
        }
    }

    fun info(context: Context, tag: String, message: String) = write(context, "I", tag, message)

    fun warn(context: Context, tag: String, message: String) = write(context, "W", tag, message)

    fun error(context: Context, tag: String, message: String, throwable: Throwable? = null) {
        val detail = throwable?.let {
            // 堆栈里可能有请求 URL（带签名参数），统一脱敏后再写
            " | " + it.stackTraceToString().take(MAX_BODY_CHARS)
        }.orEmpty()
        write(context, "E", tag, message + detail)
    }

    /** 整个日志文件的内容；没有日志时返回空串。 */
    fun read(context: Context): String {
        // 先等队列排空：否则用户看到的日志会少最后那几条
        flush(1_000)
        return runCatching {
            val target = file(context)
            if (!target.exists()) "" else target.readText(Charsets.UTF_8)
        }.getOrDefault("")
    }

    /** 日志是否为空：界面据此决定要不要显示「暂无日志」。 */
    fun isEmpty(context: Context): Boolean = read(context).isBlank()

    fun sizeBytes(context: Context): Long = runCatching { file(context).length() }.getOrDefault(0L)

    fun clear(context: Context) {
        // 先等队列排空，不然还没写的几条会在删完之后又写回来
        flush(1_000)
        runCatching { file(context).delete() }
        file = null
    }

    /** 超过上限就砍掉前半段：保留最近的日志才是有用的。 */
    private fun trim(target: File) {
        if (target.length() <= MAX_BYTES) return
        val lines = target.readLines(Charsets.UTF_8)
        // 按 UTF-8 字节算，中文一个字三字节，不能按字符数估
        var bytes = 0L
        var keepFrom = lines.size
        while (keepFrom > 0) {
            val lineBytes = lines[keepFrom - 1].toByteArray(Charsets.UTF_8).size + 1L
            if (bytes + lineBytes > MAX_BYTES * 8 / 10) break
            bytes += lineBytes
            keepFrom--
        }
        target.writeText(
            lines.subList(keepFrom, lines.size).joinToString("\n", postfix = "\n"),
            Charsets.UTF_8,
        )
    }

    /** 清掉过期日志：只在进程起来时顺手做一次。 */
    fun purgeOld(context: Context) {
        runCatching {
            val target = file(context)
            if (!target.exists()) return
            val cutoff = dayFormat.format(Date(System.currentTimeMillis() - KEEP_DAYS * 24 * 3600_000L))
            val lines = target.readLines(Charsets.UTF_8)
            val kept = lines.filter { line -> line.length < 10 || line.take(10) >= cutoff }
            if (kept.size < lines.size) {
                target.writeText(kept.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
            }
        }
    }

    /**
     * 进程起来时清过期日志，但别占着主线程。
     *
     * 这个操作要读一遍最多 256 KB 的日志文件再重写，冷启动时卡在主线程上很明显。
     */
    fun purgeOldAsync(context: Context) {
        val app = context.applicationContext
        runCatching {
            writer.execute { purgeOld(app) }
        }.onFailure { purgeOld(app) }
    }

    /* ------------------------------------------------------------ 脱敏 */

    /**
     * 把凭据类字段换成占位符。
     *
     * 请求 URL 的 query 里带 hkey / nonce / _time 之类签名参数，响应体里可能带
     * pkey、token、heybox_id、手机号。这里按「键名」匹配，比按值匹配可靠：
     * 值可能变，键不会。
     */
    internal fun redact(text: String): String {
        var result = text
        // Discuz 签到页把 formhash 放在隐藏 input 中。按属性解析，保留 name 和其它结构，
        // 同时兼容 value 在 name 前面、换行、单双引号以及无引号属性。
        result = INPUT_TAG_PATTERN.replace(result) { input ->
            val tag = input.value
            val formhash = INPUT_ATTRIBUTE_PATTERN.findAll(tag).any { attribute ->
                attribute.groupValues[2].equals("name", ignoreCase = true) &&
                    attribute.groupValues[3].trim('"', '\'').equals("formhash", ignoreCase = true)
            }
            if (!formhash) {
                tag
            } else {
                INPUT_ATTRIBUTE_PATTERN.replace(tag) { attribute ->
                    if (attribute.groupValues[2].equals("value", ignoreCase = true)) {
                        attribute.groupValues[1] + maskedLogValue(attribute.groupValues[3])
                    } else {
                        attribute.value
                    }
                }
            }
        }
        // Cookie 前缀由 Discuz 站点配置决定，不能只列 MT 当前的固定前缀。
        result = DISCUZ_COOKIE_PATTERN.replace(result) {
            it.groupValues[1] + maskedLogValue(it.groupValues[2])
        }
        result = DISCUZ_JSON_PATTERN.replace(result) {
            it.groupValues[1] + maskedLogValue(it.groupValues[2])
        }
        result = DISCUZ_UID_PATTERN.replace(result) {
            it.groupValues[1] + maskedLogValue(it.groupValues[2])
        }
        // query 参数形式：pkey=xxx、heybox_id=xxx
        QUERY_PATTERNS.forEach { pattern ->
            result = pattern.replace(result) { "${it.groupValues[1]}<脱敏>" }
        }
        // JSON 字段形式："pkey":"xxx"
        JSON_PATTERNS.forEach { pattern ->
            result = pattern.replace(result) { "${it.groupValues[1]}\"<脱敏>\"" }
        }
        // 数字形态的 id（接口里的 userid 就是纯数字）
        NUMERIC_PATTERNS.forEach { pattern ->
            result = pattern.replace(result) { "${it.groupValues[1]}\"<脱敏>\"" }
        }
        // Cookie 头整体替换：pkey 与 token 都在里面
        result = COOKIE_PATTERN.replace(result) { "${it.groupValues[1]}<脱敏>" }
        // 裸的 11 位手机号
        result = PHONE_PATTERN.replace(result, "<脱敏>")
        return result
    }

    /** 保留被替换字段原有的引号，便于在日志里辨认 HTML / JS / Cookie 结构。 */
    private fun maskedLogValue(value: String): String = when (value.firstOrNull()) {
        '"' -> "\"<脱敏>\""
        '\'' -> "'<脱敏>'"
        else -> "<脱敏>"
    }

    private val SECRET_QUERY_KEYS = listOf(
        "pkey", "x_pkey", "heybox_id", "x_heybox_id", "x_xhh_tokenid",
        "hkey", "nonce", "_time", "_rnd", "imei", "device_id", "phone_num", "code",
        "login_ticket", "ticket", "stoken",
        // 什么值得买：sess 是网页登录凭据，smzdm_id 是账号标识
        "sess", "smzdm_id", "user_smzdm_id",
        // 天翼云盘：会话密钥、换会话的回调地址（里面是一次性票据）、扫码轮询的票据
        "sessionkey", "accesstoken", "refreshtoken", "redirecturl", "uuid", "encryuuid",
        "lt", "paramid", "reqid",
        // 夸克网盘：票据与现算出来的凭据
        "service_ticket", "kps", "sign", "vcode", "uid", "nickname",
        // vivo 社区：登录态 Cookie、设备 Cookie 与登录回跳带的 openid
        "refresh_token", "sessionid", "cookieid", "openid", "bbs-csrf-token",
        // 再漫画：网页登录 Cookie（内含 Bearer token）与账号密码
        "lginfo", "addinfo", "passwd", "username",
        // 起点读书：App 抓包得到的签名与登录 Cookie
        "qdinfo", "sdksign", "ywkey", "ywguid",
        // 百度网盘：BDUSS 是长期登录凭据（贴吧同源）
        "bduss",
        // WorkBuddy：OAuth/插件授权轮询带的令牌与 state
        "access_token", "refresh_token", "x-refresh-token", "state",
        // Discuz：签到表单的请求校验值。
        "formhash",
    )

    private val SECRET_JSON_KEYS = listOf(
        "pkey", "x_pkey", "heybox_id", "x_heybox_id", "x_xhh_tokenid",
        // userid 就是账号 id：小黑盒的 userid 与 heybox_id 相同
        "userid", "user_id", "uid",
        "token", "token_id", "tokenid", "hkey", "nonce", "imei", "device_id",
        "phone", "phone_num", "mobile", "code", "password",
        // 米游社的社区票据 / 扫码票据
        "stoken", "stoken_v2", "login_ticket", "ticket",
        // 其他平台的会话凭据：不少响应体里直接带这些键，按精确键名匹配会漏掉
        "access_token", "accessToken", "refresh_token", "refreshToken",
        "oauth_token", "cred", "cred_token", "cookie_token", "cookie_token_v2",
        "ltoken", "ltoken_v2", "sessdata", "bili_jct", "bduss",
        // B 站设备 ID：诊断包会发给开发者，buvid 也按敏感值处理
        "buvid3", "buvid4", "buvid_fp", "b_3", "b_4",
        "music_u", "musickey", "unikey", "device_token", "deviceToken",
        // 夸克网盘的登录票据
        "service_ticket",
        // 什么值得买：网页会话与账号 id
        "sess", "smzdm_id", "user_smzdm_id",
        // 天翼云盘：sessionKey 连同 sessionSecret / familySessionKey / familySessionSecret 一起下发；
        // 键名是精确匹配，四个都要单列。loginName 多半是手机号或邮箱
        "sessionkey", "sessionsecret", "familysessionkey", "familysessionsecret",
        "encryuuid", "uuid", "lt", "paramid", "reqid", "redirecturl", "loginname",
        // vivo 社区：会话 Cookie、CSRF 令牌与用户 openId
        "sessionid", "cookieid", "openid", "bbs-csrf-token",
        // 再漫画：网页登录 Cookie 与账号密码
        "lginfo", "addinfo", "passwd", "username",
        // 起点读书：QDInfo/SDKSign 与登录 Cookie
        "qdinfo", "sdksign", "ywkey", "ywguid",
        // WorkBuddy：插件授权下发的令牌、账号标识与企业租户
        "enterpriseId", "enterprise_id", "tenantId", "tenant_id", "state",
        "formhash", "discuz_uid",
    )

    /** 这些键在接口里可能是纯数字，字符串正则盖不住。 */
    private val SECRET_NUMERIC_KEYS = listOf(
        "userid", "user_id", "heybox_id", "x_heybox_id", "imei", "device_id",
        "phone", "phone_num", "mobile",
        // 其他平台的账号 id：日志会被用户发出来，别带真实 id
        "mid", "uid", "open_uid", "stuid", "ltuid", "account_id",
        "smzdm_id", "user_smzdm_id",
        "formhash", "discuz_uid",
    )

    /**
     * 脱敏用的正则：编译一次，全局复用。
     *
     * 以前是每写一行日志就现编 ~70 个正则——一次签到几十个请求、每个请求两行，
     * 就是几千次正则编译，全在写日志的线程上。
     */
    private val QUERY_PATTERNS = SECRET_QUERY_KEYS.map { Regex("(?i)(\\b$it=)[^&\\s\"']+") }
    private val JSON_PATTERNS = SECRET_JSON_KEYS.map { Regex("(?i)(\"\\s*$it\"\\s*:\\s*)\"[^\"]*\"") }
    private val NUMERIC_PATTERNS = SECRET_NUMERIC_KEYS.map { Regex("(?i)(\"\\s*$it\"\\s*:\\s*)\\d+") }
    private val COOKIE_PATTERN = Regex("(?i)(Cookie:\\s*)([^\\r\\n]*)")
    private val PHONE_PATTERN = Regex("(?<!\\d)(1[3-9]\\d{9})(?!\\d)")
    private val INPUT_TAG_PATTERN = Regex("""(?is)<input\b(?:[^>"']|"[^"]*"|'[^']*')*>""")
    private val INPUT_ATTRIBUTE_PATTERN =
        Regex("""(?is)(\s+([^\s"'<>/=]+)\s*=\s*)("[^"]*"|'[^']*'|[^\s"'=<>`]+?(?=\s|/?>))""")
    private val DISCUZ_COOKIE_PATTERN =
        Regex("""(?i)(\b[a-z0-9]+(?:_[a-z0-9]+)*_(?:auth|saltkey|creditnotice|creditbase|creditrule)\s*=\s*)("[^"]*"|'[^']*'|[^;&\s"'<>]+)""")
    private val DISCUZ_JSON_PATTERN =
        Regex("""(?i)("[a-z0-9]+(?:_[a-z0-9]+)*_(?:auth|saltkey|creditnotice|creditbase|creditrule)"\s*:\s*)("[^"]*")""")
    private val DISCUZ_UID_PATTERN =
        Regex("""(?i)(\bdiscuz_uid\s*=\s*)("[^"]*"|'[^']*'|\d+)""")

    /**
     * 响应体太长时截断，但保留头尾：JSON 的结构信息通常在两头。
     *
     * 先整体脱敏再截断：反过来的话截断点正好劈开某个凭据值，缺了收尾引号
     * 正则就匹配不上，密钥前缀会原样留在日志里。
     */
    internal fun summarizeBody(body: String): String {
        val safe = redact(body)
        if (safe.length <= MAX_BODY_CHARS) return safe
        val head = safe.take(MAX_BODY_CHARS * 2 / 3)
        val tail = safe.takeLast(MAX_BODY_CHARS / 3)
        return "$head\n…（已省略 ${safe.length - MAX_BODY_CHARS} 字）…\n$tail"
    }

    /**
     * 超大响应的短摘要。
     *
     * 有些接口回的东西特别大（B 站的推荐流一页几十个视频、经验流水几十条），
     * 整个塞进日志会把有用的行挤掉——用户要的是「哪个账号、哪一步、什么错」，
     * 不是把整个视频列表抄一遍。
     */
    internal fun briefBody(body: String): String {
        val safe = redact(body)
        if (safe.length <= MAX_BRIEF_CHARS) return safe
        // 结构性的几个字段留着，够看清「成功没成功、是什么状态」
        val code = Regex("\"code\"\\s*:\\s*(-?\\d+)").find(safe)?.groupValues?.get(1)
        val message = Regex("\"(?:message|msg)\"\\s*:\\s*\"([^\"]{0,60})").find(safe)?.groupValues?.get(1)
        val codeText = code?.let { "code=$it" } ?: "无 code"
        val msgText = message?.takeIf { it.isNotBlank() }?.let { " msg=$it" }.orEmpty()
        return "$codeText$msgText （响应 ${safe.length} 字，已折叠）"
    }
}
