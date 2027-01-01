package com.heybox.checkin.core.platform.fourk2

import com.heybox.checkin.core.HttpStatusException
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.platform.PlatformAuth
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.PlatformRunResult
import com.heybox.checkin.core.platform.discuz.DiscuzPage
import com.heybox.checkin.core.platform.fourk2.FourK2Credits.Status
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.Platform
import com.heybox.checkin.data.RunRecord
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal val RunRecord.confirmedFourK2Login: Boolean
    get() = platform == Platform.FOURK2.id && signed && error == null &&
        taskStates["daylogin"] == "finish" && rewards["money_add"] == 1L

/** 4k2 由论坛在每天登录时发放金钱，不提交独立签到表单。 */
internal class FourK2Client(
    private val http: PlatformHttp,
    private val diagnostic: (String) -> Unit = {},
) {
    companion object {
        const val WEB = "https://4k2.me/"
        const val LOGIN_URL = WEB + "member.php?mod=logging&action=login&mobile=no"
        private const val CREDIT = WEB + "home.php?mod=spacecp&ac=credit"
        const val OVERVIEW = CREDIT + "&op=base&mobile=no"
        const val SYSTEM_LOG = CREDIT + "&op=log&suboperation=creditrulelog&mobile=no"
    }

    class VisitFailure(val kind: FailureKind, val hint: String) : Exception(hint)

    private data class Page(val auth: PlatformAuth, val credits: FourK2Credits.Overview) {
        fun result(original: Map<String, String>): PlatformRunResult {
            val updated = auth.cookies.takeIf { it != original }
            if (credits.status != Status.CONFIRMED) {
                val reason = if (credits.status == Status.CONFLICT) "今日登录奖励记录不一致" else "暂未查到今天的「每天登录」奖励"
                return PlatformRunResult.failure("4k2社区 $reason", FailureKind.VERIFY).copy(refreshedCookies = updated)
            }
            return PlatformRunResult(
                success = true,
                summary = "4k2社区 今日已签到 · 金钱 +1" + credits.money?.let { " · 金钱余额 $it" }.orEmpty(),
                tasks = mapOf("daylogin" to "finish"),
                rewards = buildMap {
                    put("money_add", 1L)
                    credits.money?.let { put("money_balance", it) }
                },
                balance = credits.money,
                refreshedCookies = updated,
            )
        }
    }

    fun authenticate(cookies: Map<String, String>, at: Long = System.currentTimeMillis()): PlatformAuth {
        val page = visit(cookies, null, at)
        // 账号和到账分开核实。奖励还未出现时允许正常保存账号，交给日常执行再查。
        val result = page.result(cookies)
        if (!result.success) return page.auth
        val record = RunRecord.fromPlatform(
            at = at, platform = Platform.FOURK2, success = true, summary = result.summary,
            tasks = result.tasks, rewards = result.rewards, balance = result.balance,
        )
        return page.auth.copy(loginVisit = record)
    }

    fun runDaily(
        cookies: Map<String, String>,
        expectedUid: String?,
        runDay: Long,
        onStage: (String) -> Unit = {},
    ): PlatformRunResult = try {
        if (expectedUid.isNullOrBlank()) fail(FailureKind.VERIFY, "缺少 4k2社区 账号信息，请重新登录")
        onStage("正在核对 4k2社区 每日登录奖励…")
        visit(cookies, expectedUid, runDay).result(cookies)
    } catch (e: VisitFailure) {
        PlatformRunResult.failure(e.hint, e.kind, sessionExpired = e.kind == FailureKind.SESSION)
    }

    private fun visit(cookies: Map<String, String>, expectedUid: String?, at: Long): Page {
        // 与调度和历史使用同一归属日，跨零点时不能把次日的奖励记在前一天。
        val day = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate()
        val first = read(cookies, expectedUid, day, systemLog = false)
        if (first.credits.status != Status.MISSING) return first
        val log = try {
            read(first.auth.cookies, first.auth.accountId, day, systemLog = true)
        } catch (e: VisitFailure) {
            // 补查临时不可用不妨碍登录；失效、验证或账号变化仍须用户处理。
            if (expectedUid == null && e.kind in setOf(FailureKind.NETWORK, FailureKind.SERVER, FailureKind.RATE_LIMIT)) {
                return first
            }
            throw e
        }
        // 补查可能晚于本次登录奖励到账；有可靠余额时采用后读的快照，包含下降和零。
        return Page(first.auth.copy(cookies = log.auth.cookies), log.credits.copy(money = log.credits.money ?: first.credits.money))
    }

    private fun read(
        cookies: Map<String, String>, expectedUid: String?, day: LocalDate, systemLog: Boolean,
    ): Page {
        if (!DiscuzPage.hasCredential(cookies)) expired()
        val url = if (systemLog) SYSTEM_LOG else OVERVIEW
        val headers = PlatformHttp.desktopHeaders(WEB) + mapOf(
            "Accept" to "text/html, application/xhtml+xml, */*",
            "Cache-Control" to "no-cache",
        )
        val response = try {
            http.getWithHeaders(url, cookies, headers, privateResponse = true)
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Exception) {
            when (e) {
                is HttpStatusException -> when (e.status) {
                    401 -> expired()
                    403 -> challenge()
                    429 -> limited()
                    in 300..399 -> fail(FailureKind.VERIFY, "4k2社区 积分页发生跳转，请在网页核对登录状态")
                    in 500..599 -> fail(FailureKind.SERVER, "4k2社区 服务暂时异常")
                    else -> fail(FailureKind.OTHER, "4k2社区 积分页暂时无法访问")
                }
                is IOException -> fail(FailureKind.NETWORK, "4k2社区 网络请求失败，请稍后重试")
                else -> fail(FailureKind.OTHER, "未能读取 4k2社区 积分页")
            }
        }
        val clean = DiscuzPage.withoutScripts(response.body)
        val text = DiscuzPage.plainText(clean).lowercase()
        if (listOf("just a moment", "verify you are human", "checking your browser", "访问验证", "人机验证", "安全验证").any(text::contains)) {
            challenge()
        }
        if (text.contains("过于频繁") || text.contains("请求太频繁")) limited()
        if (listOf("请先登录", "您需要先登录", "登录 - 4k2社区").any(text::contains)) expired()
        val uid = DiscuzPage.identity(response.body)?.uid
        if (uid?.toLongOrNull() == 0L) expired()
        if (uid?.toLongOrNull() == null) fail(FailureKind.VERIFY, "还没读到 4k2社区 账号，请在网页确认登录")
        if (expectedUid != null && expectedUid != uid) {
            fail(FailureKind.VERIFY, "4k2社区 返回的账号不一致，请用原账号重新登录")
        }
        val updated = DiscuzPage.mergeCookies(cookies, response.headers)
        if (!DiscuzPage.hasCredential(updated)) expired()
        val credits = FourK2Credits.read(response.body, day, systemLog)
        diagnostic("system_log=$systemLog reward=${credits.status} balance=${credits.money != null}")
        return Page(PlatformAuth(updated, uid, DiscuzPage.nickname(clean)), credits)
    }

    private fun fail(kind: FailureKind, hint: String): Nothing {
        diagnostic("credit_page=unconfirmed kind=${kind.name}")
        throw VisitFailure(kind, hint)
    }

    private fun expired(): Nothing = fail(FailureKind.SESSION, "4k2社区 登录已过期，请重新登录")
    private fun challenge(): Nothing = fail(FailureKind.CAPTCHA, "请在 4k2社区 登录页完成验证后重试")
    private fun limited(): Nothing = fail(FailureKind.RATE_LIMIT, "4k2社区 请求过于频繁，请稍后重试")
}
