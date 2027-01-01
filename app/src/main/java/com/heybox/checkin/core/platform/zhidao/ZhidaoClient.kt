package com.heybox.checkin.core.platform.zhidao

import com.heybox.checkin.core.HttpStatusException
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.TransportResponse
import com.heybox.checkin.core.platform.PlatformAuth
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.PlatformRunResult
import com.heybox.checkin.core.platform.SessionProbeResult
import com.heybox.checkin.core.platform.discuz.DiscuzPage
import com.heybox.checkin.core.platform.zhidao.ZhidaoPage.HistoryStatus
import com.heybox.checkin.data.FailureKind
import java.io.IOException
import java.nio.charset.Charset
import java.time.Instant
import java.time.ZoneId

/** 知道漫画：GET 打开表单，选择站点的开心心情和默认文字，再 POST 确定。 */
internal class ZhidaoClient(
    private val http: PlatformHttp,
    private val diagnostic: (String) -> Unit = {},
) {
    companion object {
        const val WEB = "https://www.1wwh.net/"
        const val LOGIN_URL = WEB + "member.php?mod=logging&action=login&mobile=no"
        const val SIGN_PAGE = WEB + "plugin.php?id=dc_signin"
        const val HISTORY = SIGN_PAGE + "&action=my"
        private val PAGE_CHARSET = Charset.forName("GBK")
    }

    class SignFailure(val kind: FailureKind, val hint: String) : Exception(hint)
    private data class Page(val body: String, val auth: PlatformAuth)

    /** 登录和自检均只读，不替用户签到。 */
    fun authenticate(cookies: Map<String, String>): PlatformAuth = read(SIGN_PAGE, cookies, null).auth

    fun probeSession(cookies: Map<String, String>): SessionProbeResult = try {
        val auth = authenticate(cookies)
        SessionProbeResult.Ok(auth.cookies.takeIf { it != cookies })
    } catch (error: SignFailure) {
        if (error.kind == FailureKind.SESSION) SessionProbeResult.Expired(error.hint)
        else SessionProbeResult.Unavailable(error.kind, error.hint)
    }

    fun runDaily(
        cookies: Map<String, String>,
        expectedUid: String?,
        runDay: Long,
        onStage: (String) -> Unit = {},
    ): PlatformRunResult {
        var current = cookies
        var attempted = false
        try {
            if (expectedUid.isNullOrBlank()) fail(FailureKind.VERIFY, "缺少知道漫画账号信息，请重新登录")
            val day = Instant.ofEpochMilli(runDay).atZone(ZoneId.systemDefault()).toLocalDate()
            onStage("正在核对知道漫画签到状态…")
            val before = read(SIGN_PAGE, current, expectedUid).also { current = it.auth.cookies }
            val overview = ZhidaoPage.overview(before.body)
            val historyPage = read(HISTORY, current, expectedUid).also { current = it.auth.cookies }
            val history = ZhidaoPage.history(historyPage.body, day)
            diagnostic("checkin_status=before unsigned=${overview.unsigned} personal_record=${history.status}")
            if (history.status == HistoryStatus.CONFIRMED) {
                if (overview.unsigned) fail(FailureKind.VERIFY, "知道漫画签到页与当日个人记录不一致")
                return success(history.reward!!, current, cookies, already = true)
            }
            if (history.status != HistoryStatus.MISSING) fail(FailureKind.VERIFY, "无法核对知道漫画当日个人签到记录")
            if (!overview.unsigned) fail(FailureKind.VERIFY, "无法识别知道漫画当前签到状态")
            val formUrl = overview.formUrl ?: fail(FailureKind.VERIFY, "无法读取知道漫画签到入口")
            val formPage = read(formUrl, current, expectedUid).also { current = it.auth.cookies }
            val form = ZhidaoPage.signForm(formPage.body) ?: fail(FailureKind.VERIFY, "无法读取知道漫画签到心情或确认参数")
            onStage("正在选择开心心情并确认签到…")
            attempted = true
            try {
                val response = request {
                    http.postFormWithHeaders(
                        form.url, form.fields, current, headers(formUrl), privateResponse = true, charset = "GBK",
                        responseCharset = PAGE_CHARSET,
                    )
                }
                current = DiscuzPage.mergeCookies(current, response.headers)
                pageFailure(response.body)
            } catch (error: SignFailure) {
                // 网络或服务器错误可能发生在请求送达后，只重读个人记录，绝不重发 POST。
                if (error.kind !in setOf(FailureKind.NETWORK, FailureKind.SERVER)) throw error
            }
            onStage("正在核对当天个人签到记录…")
            val after = read(SIGN_PAGE, current, expectedUid).also { current = it.auth.cookies }
            val personal = read(HISTORY, current, expectedUid).also { current = it.auth.cookies }
            val checked = ZhidaoPage.history(personal.body, day)
            val stillUnsigned = ZhidaoPage.overview(after.body).unsigned
            diagnostic("checkin_status=after unsigned=$stillUnsigned personal_record=${checked.status}")
            if (checked.status != HistoryStatus.CONFIRMED || stillUnsigned) {
                fail(FailureKind.VERIFY, "知道漫画尚未确认同一账号的当日签到记录")
            }
            return success(checked.reward!!, current, cookies, already = false)
        } catch (error: SignFailure) {
            val hint = if (attempted) "已尝试提交知道漫画签到，尚未确认结果；${error.hint}"
                else "${error.hint}，本次未提交签到"
            return PlatformRunResult.failure(hint, error.kind, sessionExpired = error.kind == FailureKind.SESSION)
                .copy(refreshedCookies = current.takeIf { it != cookies })
        }
    }

    private fun success(points: Long, current: Map<String, String>, original: Map<String, String>, already: Boolean) =
        PlatformRunResult(
            success = true,
            summary = "知道漫画 " + (if (already) "今日已签到" else "签到成功") + " · 积分 +$points",
            tasks = mapOf("checkin" to "finish"),
            rewards = mapOf("signed" to 1L, "points_add" to points),
            refreshedCookies = current.takeIf { it != original },
        )

    private fun read(url: String, cookies: Map<String, String>, expectedUid: String?): Page {
        if (!DiscuzPage.hasCredential(cookies)) expired()
        val response = request {
            http.getWithHeaders(url, cookies, headers(SIGN_PAGE), privateResponse = true, responseCharset = PAGE_CHARSET)
        }
        pageFailure(response.body)
        val uid = DiscuzPage.identity(response.body)?.uid
            ?: fail(FailureKind.VERIFY, "无法读取知道漫画账号，请在官方网页确认登录")
        if (uid.toLongOrNull()?.let { it > 0L } != true) expired()
        if (expectedUid != null && expectedUid != uid) fail(FailureKind.VERIFY, "知道漫画当前账号与已保存的账号不一致，请用原账号重新登录")
        val current = DiscuzPage.mergeCookies(cookies, response.headers)
        if (!DiscuzPage.hasCredential(current)) expired()
        return Page(response.body, PlatformAuth(current, uid, DiscuzPage.nickname(DiscuzPage.withoutScripts(response.body))))
    }

    private fun headers(referer: String): Map<String, String> = PlatformHttp.desktopHeaders(referer) + buildMap {
        http.defaultUserAgent?.let { put("User-Agent", it) }
        put("Accept", "text/html, application/xhtml+xml, */*")
        put("Cache-Control", "no-cache")
    }

    private inline fun request(block: () -> TransportResponse): TransportResponse = try { block() }
    catch (error: RunTimeoutException) { throw error }
    catch (error: Exception) {
        when (error) {
            is HttpStatusException -> when (error.status) {
                401 -> expired()
                403 -> fail(FailureKind.CAPTCHA, "知道漫画需要人工验证，请在官方网页完成后重试")
                429 -> fail(FailureKind.RATE_LIMIT, "知道漫画请求过于频繁，请稍后重试")
                567 -> blocked()
                in 300..399 -> fail(FailureKind.VERIFY, "知道漫画页面发生跳转，请在官方网页核对")
                in 500..599 -> fail(FailureKind.SERVER, "知道漫画服务暂时异常")
                else -> fail(FailureKind.OTHER, "知道漫画请求失败")
            }
            is IOException -> fail(FailureKind.NETWORK, "知道漫画网络请求失败，请稍后重试")
            else -> fail(FailureKind.OTHER, "未能读取知道漫画页面")
        }
    }

    private fun pageFailure(body: String) {
        val text = DiscuzPage.plainText(DiscuzPage.withoutScripts(body)).lowercase()
        val compact = text.filterNot { it.isWhitespace() }
        if (compact.contains("请求已被站点的安全策略拦截") ||
            (compact.contains("edgeone") && compact.contains("本次访问已被限制"))
        ) blocked()
        if (listOf("just a moment", "verify you are human", "checking your browser", "访问验证", "人机验证", "安全验证", "验证码错误", "验证码不正确").any(text::contains)) {
            fail(FailureKind.CAPTCHA, "知道漫画需要人工验证，请在官方网页完成后重试")
        }
        if (listOf("请求过于频繁", "访问过于频繁", "操作过于频繁").any(text::contains)) {
            fail(FailureKind.RATE_LIMIT, "知道漫画请求过于频繁，请稍后重试")
        }
        if (listOf("请先登录", "您需要先登录", "您还未登录", "您尚未登录", "登录状态已失效").any(text::contains)) expired()
        if (listOf("没有权限", "无权访问", "access denied", "访问请求当中含有非法字符").any(text::contains)) {
            fail(FailureKind.OTHER, "知道漫画拒绝访问，请在官方网页核对")
        }
    }

    private fun blocked(): Nothing = fail(
        FailureKind.VERIFY,
        "知道漫画被站点安全策略拦截，请用同一手机浏览器打开 www.1wwh.net 核对；若仍被拦截，请联系站点管理员",
    )

    private fun expired(): Nothing = fail(FailureKind.SESSION, "知道漫画登录已过期，请重新登录")
    private fun fail(kind: FailureKind, hint: String): Nothing {
        diagnostic("page=unconfirmed kind=${kind.name}")
        throw SignFailure(kind, hint)
    }
}
