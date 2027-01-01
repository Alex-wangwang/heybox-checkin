package com.heybox.checkin.core.platform.javbus

import com.heybox.checkin.core.HttpStatusException
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.platform.PlatformAuth
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.PlatformRunResult
import com.heybox.checkin.core.platform.discuz.DiscuzPage
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.JAVBUS_HOST
import com.heybox.checkin.data.Platform
import com.heybox.checkin.data.RunRecord
import java.io.IOException

/** 仅用于当前账号当天的记录：有明确的访问任务和余额才可跳过重复请求。 */
internal val RunRecord.confirmedJavBusVisit: Boolean
    get() = platform == Platform.JAVBUS.id && signed && error == null &&
        taskStates["visit"] == "finish" && balance != null

internal val RunRecord.needsJavBusVerification: Boolean
    get() = platform == Platform.JAVBUS.id && error != null &&
        (errorKind == FailureKind.CAPTCHA.key || errorKind == FailureKind.VERIFY.key)

/** 老司机论坛：按 qd-today/templates 的 javbus.har 访问个人积分页，不提交签到表单。 */
internal class JavBusClient(
    private val http: PlatformHttp,
    private val onDiagnostic: (String) -> Unit = {},
) {
    companion object {
        const val WEB = "https://$JAVBUS_HOST/forum/"
        const val LOGIN_URL = WEB
        // 指定桌面模板以获得 Discuz 账号和积分概况；始终只请求用户选定的站点。
        const val CREDIT_URL = WEB + "home.php?mod=spacecp&ac=credit&op=base&mobile=no"
    }

    /** 只向登录页交付固定的提示语，异常中不放原始响应。 */
    class VisitFailure(val kind: FailureKind, val hint: String, val step: String = "page") : Exception(hint)

    /** 已核实账号。余额只用于确认访问，不作为登录条件。 */
    internal data class Page(
        val auth: PlatformAuth,
        val balance: JavBusCredits.Balance?,
        val loginMileage: Long? = null,
    ) {
        fun login(started: Long): PlatformAuth {
            if (balance == null) return auth
            val result = result(auth.cookies)
            return auth.copy(
                loginVisit = RunRecord.fromPlatform(
                    at = started, platform = Platform.JAVBUS, success = result.success,
                    summary = result.summary, tasks = result.tasks, rewards = result.rewards, balance = result.balance,
                ),
            )
        }

        fun result(original: Map<String, String>): PlatformRunResult {
            val balance = requireNotNull(balance)
            return PlatformRunResult(
                success = true,
                summary = buildString {
                    append("老司机论坛 今日已访问")
                    loginMileage?.let { append(" · 里程 +$it") }
                    append(" · 里程余额 ${balance.mileage}")
                    balance.money?.let { append(" · 金钱余额 $it") }
                },
                tasks = mapOf("visit" to "finish"),
                rewards = buildMap {
                    put("mileage_balance", balance.mileage)
                    balance.money?.let { put("money_balance", it) }
                    loginMileage?.let { put("mileage_add", it) }
                },
                balance = balance.mileage,
                refreshedCookies = auth.cookies.takeIf { it != original },
            )
        }
    }

    fun authenticate(cookies: Map<String, String>): PlatformAuth {
        val started = System.currentTimeMillis()
        return visit(cookies).login(started)
    }

    fun runDaily(
        cookies: Map<String, String>,
        expectedUid: String?,
        onStage: (String) -> Unit,
    ): PlatformRunResult {
        onStage("正在访问老司机论坛积分页…")
        return try {
            if (expectedUid.isNullOrBlank()) fail(FailureKind.VERIFY, "缺少论坛账号信息，请重新登录")
            visit(cookies, expectedUid).result(cookies)
        } catch (e: VisitFailure) {
            PlatformRunResult.failure(e.hint, e.kind, sessionExpired = e.kind == FailureKind.SESSION)
        }
    }

    private fun visit(cookies: Map<String, String>, expectedUid: String? = null): Page {
        if (!DiscuzPage.hasCredential(cookies)) expired()
        val current = JavBusCredits.withoutNotices(cookies)
        val headers = (http.mobileHeaders(WEB) - "X-Requested-With") + mapOf(
            "Accept" to "text/html, application/xhtml+xml, */*",
            "Cache-Control" to "no-cache",
        )
        val response = try {
            http.getWithHeaders(CREDIT_URL, current, headers, privateResponse = true)
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Exception) {
            when {
                e is HttpStatusException -> when (e.status) {
                    401 -> expired()
                    403 -> challenge()
                    429 -> limited()
                    in 300..399 -> fail(FailureKind.VERIFY, "论坛积分页发生跳转，请在网页登录后重试")
                    in 500..599 -> fail(FailureKind.SERVER, "老司机论坛服务暂时异常")
                    else -> fail(FailureKind.OTHER, "论坛访问失败（HTTP ${e.status}）")
                }
                e is IOException -> fail(FailureKind.NETWORK, "老司机论坛网络请求失败，请稍后重试")
                else -> fail(FailureKind.OTHER, "无法访问老司机论坛，请稍后重试")
            }
        }
        val clean = DiscuzPage.withoutScripts(response.body)
        val text = DiscuzPage.plainText(clean).lowercase()
        if (listOf("just a moment", "verify you are human", "checking your browser", "attention required",
                "age verification javbus", "安全验证", "安全驗證", "访问验证", "訪問驗證", "人机验证", "人機驗證").any(text::contains)
        ) challenge()
        if (listOf("过于频繁", "過於頻繁", "請稍後再試", "请稍后再试").any(text::contains)) limited()
        if (listOf("请先登录", "請先登錄", "請先登入", "您需要先登录", "您需要先登錄",
                "登錄 - 老司機論壇", "登录 - 老司机论坛").any(text::contains)
        ) expired()
        if (listOf("没有权限", "沒有權限", "access denied").any(text::contains)) {
            fail(FailureKind.OTHER, "论坛拒绝访问积分页，请在网页核对")
        }
        val identity = DiscuzPage.identity(response.body)
            ?: fail(FailureKind.VERIFY, "未能确认老司机论坛账号，请在网页完成登录或验证后重试", "identity")
        if (identity.uid.toLongOrNull() == 0L) expired()
        if (identity.uid.toLongOrNull() == null) fail(FailureKind.VERIFY, "论坛账号信息异常，请在网页核对")
        if (expectedUid != null && expectedUid != identity.uid) {
            fail(FailureKind.VERIFY, "论坛返回的账号与当前账号不一致，请重新登录核对", "account")
        }
        val updated = JavBusCredits.withoutNotices(DiscuzPage.mergeCookies(current, response.headers))
        if (!DiscuzPage.hasCredential(updated)) expired()
        val account = PlatformAuth(updated, identity.uid, DiscuzPage.nickname(clean))
        val balance = JavBusCredits.read(response.body)
        if (balance == null) {
            if (expectedUid != null) fail(FailureKind.VERIFY, "未能确认个人里程，请在老司机论坛的积分页核对", "balance")
            onDiagnostic("profile=confirmed balance=false")
            return Page(account, null)
        }
        val loginMileage = JavBusCredits.loginMileage(identity, response.headers)
        onDiagnostic("credit_page=confirmed login_reward=${loginMileage != null}")
        return Page(account, balance, loginMileage)
    }

    private fun expired(): Nothing = fail(FailureKind.SESSION, "老司机论坛未登录或登录已过期，请重新登录")
    private fun limited(): Nothing = fail(FailureKind.RATE_LIMIT, "老司机论坛请求太频繁，请稍后再试")
    private fun challenge(): Nothing = fail(FailureKind.CAPTCHA, "论坛要求访问验证，请在盒签中用网页登录核对今日积分")

    private fun fail(kind: FailureKind, hint: String, step: String = "visit"): Nothing {
        onDiagnostic("credit_page=unconfirmed kind=${kind.name} step=$step")
        throw VisitFailure(kind, hint, step)
    }
}
