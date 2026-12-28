package com.heybox.checkin.core.platform.baidupan

import com.heybox.checkin.core.HeyboxHttpException
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.PlatformRunResult
import com.heybox.checkin.core.platform.SessionProbeResult
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.PlatformOptions
import org.json.JSONObject
import java.io.IOException

/**
 * 百度网盘（baidupan）协议层。
 *
 * 登录走百度账号网页登录（和贴吧同一套 `wappass`），凭据是 `BDUSS`。
 * 签到没有签名、没有设备指纹，三个通道都是普通 GET：
 *
 * - 会员成长值：`/rest/2.0/membership/level?method=signinlist|signin`（超级会员每天 14 点）；
 * - 每日答题：`/act/v2/membergrowv2/getdailyquestion|answerquestion`（答案直接在题目里，3 点）；
 * - PC 积分签到：`/coins/pc/signinlist|signin`（普通账号也能用，积分换下载券/空间）。
 *
 * 任务中心的「签到日历 / 补签」需要百度 sofire 设备指纹（native 现算），盒签不做。
 * 协议参考 Sitoi/dailycheckin 的 baiduwp（MIT）与 xvkong233/qlscript（2026-10 真机抓包整理）；
 * 2026-12-28 实现时**尚未用真实账号验证**，首次执行以日志里的 `error_code` / `errno` 为准。
 */
internal class BaiduPanClient(private val http: PlatformHttp) {

    companion object {
        private const val API = "https://pan.baidu.com"

        /** 成长值 / 答题 / 会员信息共用的查询串（xvkong233 2026-10 抓包版本）。 */
        private const val WEB_QUERY = "app_id=250528&web=1&clienttype=5&clientinfo=wap"

        private const val UA_MOBILE =
            "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/90.0.4430.91 Mobile Safari/537.36"

        /** PC 客户端 8.8.8 的 UA：积分签到通道认这个身份。 */
        private const val UA_PC =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) baidunetdisk/8.8.8 Chrome/108.0.5359.215 " +
                "Electron/22.3.27 Safari/537.36;netdisk;8.8.8.101;PC;PC-Windows;" +
                "10.0.26200;WindowsBaiduYunGuanJia"

        private const val GROWTH_REFERER = "https://pan.baidu.com/wap/svip/growth/task"
        private const val PC_REFERER = "https://pan.baidu.com/operation/activitys/goldcoin"

        /** 已签到的业务码 / 文案。 */
        private const val GROWTH_REPEAT_CODE = 421001
        private const val GROWTH_NOT_ALLOWED_CODE = 421003
        private const val ANSWER_REPEAT_CODE = 9502

        private val SESSION_WORDS = listOf(
            "账户已过期", "重新登陆", "请先登录", "未登录", "登录已失效", "登录失效",
            "invalid bduss", "not login", "login expired",
        )
        private val ALREADY_WORDS = listOf("已签到", "重复签到", "已经签到", "repeat")
        private val ANSWERED_WORDS = listOf("已答题", "已回答", "重复答题", "exceeded", "超限")
    }

    /** 账号资料。uid 取不到也不影响登录：账号标识统一用 BDUSS 哈希。 */
    data class Profile(val uid: String?, val name: String?)

    /** 一个接口的通用信封：百度同一套系统里 `error_code` / `errno` 混着用。 */
    private data class Envelope(
        val code: Int?,
        val message: String,
        val data: JSONObject?,
    ) {
        val ok: Boolean get() = code == 0
        val loginExpired: Boolean get() = code == -6 || SESSION_WORDS.any {
            message.contains(it, ignoreCase = true)
        }
        val already: Boolean get() = code == GROWTH_REPEAT_CODE ||
            ALREADY_WORDS.any { message.contains(it, ignoreCase = true) }
    }

    private class ApiFailure(
        message: String,
        val kind: FailureKind = FailureKind.OTHER,
    ) : Exception(message)

    /* ------------------------------------------------------------------ 登录 */

    /**
     * 读昵称。
     *
     * `/api/user/getinfo` 返回 `records[0].nick_name`；接口挂了或没登录就返回 null，
     * 登录本身仍由 [probeSession] 的签到状态接口判定。
     */
    fun profile(cookies: Map<String, String>): Profile? {
        if (cookies["BDUSS"].isNullOrBlank()) return null
        val json = runCatching {
            fetch(
                "$API/api/user/getinfo?need_selfinfo=1",
                cookies,
                mobileHeaders(API + "/"),
            )
        }.getOrNull() ?: return null
        if (json.optInt("errno", -1) != 0) return null
        val record = json.optJSONArray("records")?.optJSONObject(0)
            ?: json.optJSONObject("data")?.optJSONArray("records")?.optJSONObject(0)
            ?: return null
        val name = sequenceOf("nick_name", "display_name", "priority_name")
            .map { record.optString(it).trim() }
            .firstOrNull { it.isNotEmpty() }
        val uid = sequenceOf("uk", "user_id", "uid")
            .map { record.optLong(it, 0L) }
            .firstOrNull { it > 0L }
            ?.toString()
        return Profile(uid, name)
    }

    /**
     * 登录态探测：读成长值签到状态。
     *
     * `error_code = -6` 或「账户已过期」才是掉登录；普通账号没有成长值任务时
     * 返回的业务错误按「暂时问不到」处理，不逼用户重登。
     */
    fun probeSession(cookies: Map<String, String>): SessionProbeResult {
        if (cookies["BDUSS"].isNullOrBlank()) {
            return SessionProbeResult.Expired("百度网盘登录已过期")
        }
        return try {
            val status = growthStatus(cookies)
            when {
                status.loginExpired -> SessionProbeResult.Expired("百度网盘登录已过期")
                status.ok -> SessionProbeResult.Ok()
                else -> probeByPoints(cookies, status.message)
            }
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Exception) {
            when (e) {
                is HeyboxHttpException -> when {
                    e.status == 401 -> SessionProbeResult.Expired("百度网盘登录已过期")
                    // 成长值接口对普通账号不开放（403/参数错误）时，用所有人都有权限的积分通道再探一次
                    e.status == 403 -> probeByPoints(cookies, "HTTP 403")
                    e.status == 429 -> SessionProbeResult.Unavailable(FailureKind.RATE_LIMIT, "请求太频繁")
                    e.status >= 500 -> SessionProbeResult.Unavailable(FailureKind.SERVER, "服务异常")
                    else -> SessionProbeResult.Unavailable(FailureKind.OTHER, "HTTP ${e.status}")
                }
                is IOException -> SessionProbeResult.Unavailable(
                    FailureKind.NETWORK,
                    e.message ?: "网络不通",
                )
                else -> SessionProbeResult.Unavailable(
                    FailureKind.OTHER,
                    e.message?.takeIf(String::isNotBlank) ?: "探测失败",
                )
            }
        }
    }

    /**
     * 成长值接口不给普通账号看时，用 PC 积分签到状态兜底探测。
     *
     * 积分通道只认 BDUSS，对所有账号开放；它也回 `invalid bduss` 才算真正掉登录。
     */
    private fun probeByPoints(cookies: Map<String, String>, growthMessage: String): SessionProbeResult =
        try {
            val status = pcStatus(cookies)
            when {
                status.loginExpired -> SessionProbeResult.Expired("百度网盘登录已过期")
                status.ok -> SessionProbeResult.Ok()
                else -> SessionProbeResult.Unavailable(
                    FailureKind.OTHER,
                    status.message.ifBlank { growthMessage.ifBlank { "读取签到状态失败" } },
                )
            }
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Exception) {
            when (e) {
                is HeyboxHttpException -> when {
                    e.status == 401 -> SessionProbeResult.Expired("百度网盘登录已过期")
                    e.status == 429 -> SessionProbeResult.Unavailable(FailureKind.RATE_LIMIT, "请求太频繁")
                    e.status >= 500 -> SessionProbeResult.Unavailable(FailureKind.SERVER, "服务异常")
                    else -> SessionProbeResult.Unavailable(FailureKind.OTHER, "HTTP ${e.status}")
                }
                is IOException -> SessionProbeResult.Unavailable(
                    FailureKind.NETWORK,
                    e.message ?: "网络不通",
                )
                else -> SessionProbeResult.Unavailable(
                    FailureKind.OTHER,
                    e.message?.takeIf(String::isNotBlank) ?: "探测失败",
                )
            }
        }

    /* ------------------------------------------------------------------ 日常 */

    fun runDaily(
        cookies: Map<String, String>,
        options: PlatformOptions,
        onStage: (String) -> Unit,
    ): PlatformRunResult {
        if (cookies["BDUSS"].isNullOrBlank()) return sessionExpired()

        val tasks = linkedMapOf<String, String>()
        val rewards = linkedMapOf<String, Long>()
        var networkIncomplete = false
        var lastError = ""
        var lastKind: FailureKind = FailureKind.OTHER
        var didSign = false
        var growthDone = false
        var answerDone = false
        var pointsDone = false
        var growthPoints: Long? = null
        var answerPoints: Long? = null
        var days: Long? = null
        var pointsBalance: Long? = null

        /* 1. 会员成长值签到 */
        onStage("正在签到…")
        try {
            val status = growthStatus(cookies)
            when {
                status.loginExpired -> return sessionExpired()
                status.ok -> {
                    days = status.data?.optLong("signed_cnt")?.takeIf { it > 0L }
                    val signed = flag(status.data?.opt("today_signed"))
                    if (signed) {
                        growthDone = true
                        tasks["growth"] = "finish"
                    } else {
                        val sign = growthSign(cookies)
                        when {
                            sign.loginExpired -> return sessionExpired()
                            sign.ok -> {
                                growthPoints = sign.points
                                days = days?.plus(1) ?: 1L
                                growthDone = true
                                didSign = true
                                tasks["growth"] = "finish"
                            }
                            sign.already -> {
                                growthDone = true
                                tasks["growth"] = "finish"
                            }
                            sign.notAllowed -> {
                                // 普通账号没有超级会员成长值任务：不是失败，也不是待重试
                                tasks["growth"] = "skipped"
                                days = null
                            }
                            else -> {
                                tasks["growth"] = "failed"
                                days = null
                                lastError = sign.message.ifBlank { "成长值签到失败" }
                            }
                        }
                    }
                }
                else -> {
                    // 非超级会员：没有成长值任务，跳过。不是失败。
                    tasks["growth"] = "skipped"
                }
            }
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Exception) {
            val failure = classify(e)
            if (failure.sessionExpired) return failure
            if (failure.errorKind == FailureKind.NETWORK) networkIncomplete = true
            tasks["growth"] = "failed"
            lastError = failure.summary
            lastKind = failure.errorKind ?: FailureKind.OTHER
        }

        /* 2. 每日答题 */
        onStage("正在答题…")
        try {
            val question = dailyQuestion(cookies)
            when {
                question.loginExpired -> return sessionExpired()
                question.ok -> {
                    val data = question.data
                    val answered = data?.optInt("answer_status", 0) == 1
                    val askId = data?.optLong("ask_id", 0L) ?: 0L
                    val answer = data?.opt("answer")
                        ?.takeIf { it != JSONObject.NULL }
                        ?.toString()
                        ?.takeIf { it.isNotBlank() }
                    when {
                        answered -> {
                            answerDone = true
                            tasks["answer"] = "finish"
                        }
                        askId > 0L && answer != null -> {
                            val result = answerQuestion(cookies, askId, answer)
                            when {
                                result.loginExpired -> return sessionExpired()
                                result.ok -> {
                                    answerPoints = result.score
                                    answerDone = true
                                    tasks["answer"] = "finish"
                                }
                                result.code == ANSWER_REPEAT_CODE ||
                                    ANSWERED_WORDS.any { result.message.contains(it, true) } -> {
                                    answerDone = true
                                    tasks["answer"] = "finish"
                                }
                                else -> {
                                    tasks["answer"] = "failed"
                                    lastError = result.message.ifBlank { "每日答题失败" }
                                }
                            }
                        }
                        else -> tasks["answer"] = "skipped"
                    }
                }
                else -> tasks["answer"] = "skipped"
            }
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Exception) {
            val failure = classify(e)
            if (failure.sessionExpired) return failure
            if (failure.errorKind == FailureKind.NETWORK) networkIncomplete = true
            tasks["answer"] = "failed"
            lastError = failure.summary
            lastKind = failure.errorKind ?: FailureKind.OTHER
        }

        /* 3. PC 积分签到 */
        onStage("正在积分签到…")
        try {
            val status = pcStatus(cookies)
            when {
                status.loginExpired -> return sessionExpired()
                status.ok -> {
                    pointsBalance = status.data?.optLong("points_balance")
                        ?.takeIf { it > 0L }
                    if (flag(status.data?.opt("signed_today"))) {
                        pointsDone = true
                        tasks["points"] = "finish"
                    } else {
                        val sign = pcSign(cookies)
                        when {
                            sign.loginExpired -> return sessionExpired()
                            sign.ok -> {
                                pointsDone = true
                                didSign = true
                                tasks["points"] = "finish"
                                // 签到前读到的余额是旧值，回读一次才反映本次奖励
                                runCatching { pcStatus(cookies).data?.optLong("points_balance") }
                                    .getOrNull()
                                    ?.takeIf { it > 0L }
                                    ?.let { pointsBalance = it }
                            }
                            sign.already -> {
                                pointsDone = true
                                tasks["points"] = "finish"
                            }
                            else -> {
                                tasks["points"] = "failed"
                                lastError = sign.message.ifBlank { "积分签到失败" }
                            }
                        }
                    }
                }
                else -> {
                    tasks["points"] = "failed"
                    lastError = status.message.ifBlank { "积分签到状态读取失败" }
                }
            }
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Exception) {
            val failure = classify(e)
            if (failure.sessionExpired) return failure
            if (failure.errorKind == FailureKind.NETWORK) networkIncomplete = true
            tasks["points"] = "failed"
            lastError = failure.summary
            lastKind = failure.errorKind ?: FailureKind.OTHER
        }

        /* 4. 会员信息：只用于展示，失败不影响签到 */
        val member = runCatching { memberInfo(cookies) }.getOrNull()

        val anyDone = growthDone || answerDone || pointsDone
        if (!anyDone) {
            return PlatformRunResult.failure(
                lastError.ifBlank { "百度网盘签到失败" },
                lastKind,
            )
        }

        val gained = listOfNotNull(growthPoints, answerPoints).sum()
        if (gained > 0L) rewards["growth"] = gained
        days?.let { rewards["days"] = it }
        pointsBalance?.let { rewards["points"] = it }
        member?.level?.let { rewards["level"] = it }
        member?.value?.let { rewards["growth_value"] = it }
        rewards["signed"] = 1L

        val summary = buildString {
            append("百度网盘 ")
            append(if (didSign) "签到成功" else "今日已签到")
            if (gained > 0L) append(" · 成长值 +").append(gained)
            days?.let { append(" · 连签 ").append(it).append(" 天") }
            pointsBalance?.let { append(" · 积分 ").append(it) }
            if (pointsDone && pointsBalance == null) append(" · 积分已签")
            if (tasks["points"] == "failed") append("（积分签到待重试）")
            else if (tasks["growth"] == "failed") append("（成长值签到待重试）")
        }
        return PlatformRunResult(
            success = true,
            summary = summary,
            tasks = tasks,
            rewards = rewards,
            networkIncomplete = networkIncomplete,
            balance = pointsBalance,
        )
    }

    /* ------------------------------------------------------------------ 接口 */

    private fun growthStatus(cookies: Map<String, String>): Envelope = envelope(
        fetch(
            "$API/rest/2.0/membership/level?$WEB_QUERY&method=signinlist",
            cookies,
            mobileHeaders(GROWTH_REFERER),
        ),
    )

    private data class GrowthSign(
        val code: Int?,
        val message: String,
        val points: Long?,
        val loginExpired: Boolean,
        val already: Boolean,
        val notAllowed: Boolean,
    ) {
        val ok: Boolean get() = code == 0
    }

    private fun growthSign(cookies: Map<String, String>): GrowthSign {
        val json = fetch(
            "$API/rest/2.0/membership/level?$WEB_QUERY&method=signin",
            cookies,
            mobileHeaders(GROWTH_REFERER),
        )
        val envelope = envelope(json)
        val points = json.optJSONObject("result")?.optLong("points")
            ?: json.optJSONObject("data")?.optLong("points")
        return GrowthSign(
            code = envelope.code,
            message = envelope.message,
            points = points?.takeIf { it > 0L },
            loginExpired = envelope.loginExpired,
            already = envelope.already,
            notAllowed = envelope.code == GROWTH_NOT_ALLOWED_CODE ||
                envelope.message.contains("signin not allow", ignoreCase = true),
        )
    }

    private data class Question(
        val code: Int?,
        val message: String,
        val data: JSONObject?,
        val loginExpired: Boolean,
    ) {
        val ok: Boolean get() = code == 0
    }

    private fun dailyQuestion(cookies: Map<String, String>): Question {
        val json = fetch(
            "$API/act/v2/membergrowv2/getdailyquestion?$WEB_QUERY",
            cookies,
            mobileHeaders(GROWTH_REFERER),
        )
        val envelope = envelope(json)
        return Question(
            code = envelope.code,
            message = envelope.message,
            data = envelope.data ?: json,
            loginExpired = envelope.loginExpired,
        )
    }

    private data class Answer(
        val code: Int?,
        val message: String,
        val score: Long?,
        val loginExpired: Boolean,
    ) {
        val ok: Boolean get() = code == 0
    }

    private fun answerQuestion(
        cookies: Map<String, String>,
        askId: Long,
        answer: String,
    ): Answer {
        val json = fetch(
            "$API/act/v2/membergrowv2/answerquestion?$WEB_QUERY" +
                "&ask_id=$askId&answer=${encode(answer)}",
            cookies,
            mobileHeaders(GROWTH_REFERER),
        )
        val envelope = envelope(json)
        val data = envelope.data ?: json
        return Answer(
            code = envelope.code,
            message = listOf(envelope.message, data.optString("show_msg"))
                .firstOrNull { it.isNotBlank() }.orEmpty(),
            score = data.optLong("score").takeIf { it > 0L },
            loginExpired = envelope.loginExpired,
        )
    }

    private fun pcStatus(cookies: Map<String, String>): Envelope = envelope(
        fetch(
            "$API/coins/pc/signinlist?clienttype=8&win64=1&vip=2",
            cookies,
            pcHeaders(),
        ),
    )

    private data class PcSign(
        val code: Int?,
        val message: String,
        val loginExpired: Boolean,
        val already: Boolean,
    ) {
        val ok: Boolean get() = code == 0
    }

    private fun pcSign(cookies: Map<String, String>): PcSign {
        val envelope = envelope(
            fetch("$API/coins/pc/signin", cookies, pcHeaders()),
        )
        return PcSign(
            code = envelope.code,
            message = envelope.message,
            loginExpired = envelope.loginExpired,
            already = envelope.already || ALREADY_WORDS.any {
                envelope.message.contains(it, ignoreCase = true)
            },
        )
    }

    private data class Member(
        val level: Long?,
        val value: Long?,
    )

    private fun memberInfo(cookies: Map<String, String>): Member? {
        val json = fetch(
            "$API/rest/2.0/membership/user?$WEB_QUERY&method=query",
            cookies,
            mobileHeaders(GROWTH_REFERER),
        )
        val envelope = envelope(json)
        if (!envelope.ok) return null
        val data = envelope.data ?: json
        // `level_info` 可能在顶层，也可能在 data 里；两种都认
        val levelInfo = json.optJSONObject("level_info")
            ?: data.optJSONObject("level_info")
            ?: data
        return Member(
            level = levelInfo.optLong("current_level").takeIf { it > 0L },
            value = levelInfo.optLong("current_value").takeIf { it > 0L },
        )
    }

    private fun fetch(
        url: String,
        cookies: Map<String, String>,
        headers: Map<String, String>,
    ): JSONObject {
        val text = http.get(url, cookies, headers)
        return runCatching { JSONObject(text) }.getOrElse {
            throw ApiFailure("百度网盘返回的不是 JSON")
        }
    }

    private fun envelope(json: JSONObject): Envelope {
        val code = when {
            json.has("error_code") -> json.optInt("error_code")
            json.has("errno") -> json.optInt("errno")
            else -> 0
        }
        val message = sequenceOf("error_msg", "show_msg", "error", "errmsg")
            .map { json.optString(it).trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        return Envelope(
            code = code,
            message = message,
            data = json.optJSONObject("data") ?: json.optJSONObject("result"),
        )
    }

    private fun mobileHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to UA_MOBILE,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "zh-CN,zh;q=0.9",
        "X-Requested-With" to "XMLHttpRequest",
        "Referer" to referer,
    )

    private fun pcHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA_PC,
        "Accept" to "application/json, text/plain, */*",
        "X-Requested-With" to "XMLHttpRequest",
        "Referer" to PC_REFERER,
    )

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")

    /** 百度的布尔值有时是 0/1 或 "true"/"false"，只认 Boolean 会把「已签」读成「没签」。 */
    private fun flag(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> when (value.trim().lowercase()) {
            "true", "1" -> true
            else -> false
        }
        else -> false
    }

    private fun sessionExpired(): PlatformRunResult =
        PlatformRunResult.failure(
            "百度网盘登录已过期，请重新登录",
            FailureKind.SESSION,
            sessionExpired = true,
        )

    private fun classify(e: Exception): PlatformRunResult = when (e) {
        is ApiFailure -> PlatformRunResult.failure(e.message ?: "百度网盘请求失败", e.kind)
        is HeyboxHttpException -> when {
            e.status == 401 -> sessionExpired()
            e.status == 403 -> PlatformRunResult.failure("百度网盘拒绝了请求（HTTP 403）", FailureKind.OTHER)
            e.status == 429 -> PlatformRunResult.failure("请求太频繁，稍后再试", FailureKind.RATE_LIMIT)
            e.status >= 500 -> PlatformRunResult.failure("百度网盘服务异常（HTTP ${e.status}）", FailureKind.SERVER)
            else -> PlatformRunResult.failure("HTTP ${e.status}", FailureKind.OTHER)
        }
        is IOException -> PlatformRunResult.failure(
            "网络不通：${e.message?.take(40) ?: "连接失败"}",
            FailureKind.NETWORK,
        )
        else -> PlatformRunResult.failure(
            e.message?.takeIf(String::isNotBlank) ?: "百度网盘请求失败",
            FailureKind.OTHER,
        )
    }
}
