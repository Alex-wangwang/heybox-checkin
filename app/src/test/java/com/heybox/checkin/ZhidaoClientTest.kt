package com.heybox.checkin

import com.heybox.checkin.core.HeyboxHttpException
import com.heybox.checkin.core.PreparedRequest
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.TransportResponse
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.SessionProbeResult
import com.heybox.checkin.core.platform.zhidao.ZhidaoClient
import com.heybox.checkin.core.platform.zhidao.ZhidaoPage
import com.heybox.checkin.core.platform.zhidao.ZhidaoPage.HistoryStatus
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.testing.FakeTransport
import com.heybox.checkin.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URLDecoder
import java.time.LocalDate
import java.time.ZoneId

/** 离线重建真实控件契约，不保存真实网页、账号或表单参数。 */
class ZhidaoClientTest {
    private val day = LocalDate.of(2026, 12, 31)
    private val now = day.atTime(11, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val cookies = mapOf("demo_auth" to "test-only")
    private val index = Fixtures.load("zhidao/index.html")
    private val form = Fixtures.load("zhidao/signform.html")
    private val oldHistory = Fixtures.load("zhidao/history.html")
    private val todayHistory = oldHistory.replace("2026-12-30 08:01", "2026-12-31 08:01")
    private val neutralIndex = index.replace("您今天还未签到~~", "个人签到信息")
    private val fake = FakeTransport()
    private val messages = mutableListOf<String>()
    private val client = ZhidaoClient(PlatformHttp(fake, "fixture-webview")) { messages += it }
    private var submitted = false

    private fun route(
        beforeHistory: String = oldHistory, afterHistory: String = todayHistory,
        beforeIndex: String = index, afterIndex: String = neutralIndex, signForm: String = form,
        submit: (PreparedRequest) -> TransportResponse = { TransportResponse("已处理") },
    ) {
        fake.on("plugin.php") { request ->
            when {
                request.body != null -> { submitted = true; submit(request) }
                request.url == ZhidaoClient.HISTORY -> TransportResponse(if (submitted) afterHistory else beforeHistory)
                request.url.contains("dc_signin:sign") -> TransportResponse(signForm)
                else -> TransportResponse(if (submitted) afterIndex else beforeIndex)
            }
        }
    }

    private fun run(uid: String? = "42") = client.runDaily(cookies, uid, now)
    private fun noPost() = assertTrue(fake.requests.none { it.body != null })
    private fun decode(body: String) = body.split('&').associate { part ->
        URLDecoder.decode(part.substringBefore('='), "GBK") to URLDecoder.decode(part.substringAfter('='), "GBK")
    }

    @Test fun 明确未签后读取心情和确定按钮只提交一次再核对个人当日记录() {
        route(submit = { TransportResponse("声称成功不作为凭据", mapOf("Set-Cookie" to listOf("demo_auth=fresh; Path=/"))) })
        val result = run()
        assertTrue(result.success)
        assertEquals(mapOf("checkin" to "finish"), result.tasks)
        assertEquals(mapOf("signed" to 1L, "points_add" to 7L), result.rewards)
        assertNull(result.balance)
        assertEquals("fresh", result.refreshedCookies?.get("demo_auth"))
        assertEquals(6, fake.requests.size)
        val post = fake.requests.single { it.body != null }
        assertEquals("https://www.1wwh.net/plugin.php?id=dc_signin:sign", post.url)
        val values = decode(requireNotNull(post.body))
        assertEquals("1", values["emotid"])
        assertEquals("来自站点的开心默认文字", values["content"])
        assertEquals("site-submit", values["signsubmit"])
        assertEquals("site-handle", values["handlekey"])
        assertEquals("true", values["signpn"])
        assertTrue(post.headers.getValue("Content-Type").contains("GBK", ignoreCase = true))
        assertTrue(fake.requests.all { it.privateResponse && it.headers["User-Agent"] == "fixture-webview" })
        assertTrue(fake.requests.all { it.responseCharset.name() == "GBK" })
        assertTrue(fake.requests.last().headers.getValue("Cookie").contains("demo_auth=fresh"))
        assertTrue(messages.none { listOf("test-only", "demo1234", "site-submit", "42", "示例账号").any(it::contains) })
        fake.assertAllRequestsMatched()
    }

    @Test fun 已有当天个人记录时仅只读确认不重复提交() {
        route(beforeHistory = todayHistory, beforeIndex = neutralIndex)
        val first = run()
        val second = run()
        assertTrue(first.success && second.success)
        assertEquals(7L, second.rewards["points_add"])
        assertEquals(4, fake.requests.size)
        noPost()
    }

    @Test fun 心情隐藏字段无初值或已有初值都由已核实的开心选项赋值() {
        for (initial in listOf("", " value=\"\"", " value=\"2\"")) {
            val parsed = requireNotNull(ZhidaoPage.signForm(form.replace("id=\"emotid\"", "id=\"emotid\"$initial")))
            assertEquals("1", parsed.fields["emotid"])
            assertEquals("来自站点的开心默认文字", parsed.fields["content"])
        }
    }

    @Test fun 心情允许无初值但控件本身与其他实时参数仍须完整() {
        val emotid = "<input type=\"hidden\" name=\"emotid\" id=\"emotid\">"
        val invalid = listOf(
            form.replace(emotid, ""),
            form.replace(emotid, emotid + emotid),
            form.replace(emotid, emotid.replace("hidden", "text")),
            form.replace(emotid, emotid.replace("<input", "<input disabled")),
            form.replace(emotid, emotid.replace("<input", "<input hidden")),
            form.replace(emotid, emotid.replace("<input", "<input form=\"other-form\"")),
        ) + listOf(
            "demo1234", "site-submit", "site-handle", "plugin.php?id=dc_signin",
        ).map { value -> form.replace(" value=\"$value\"", "") }
        for (body in invalid) assertNull(ZhidaoPage.signForm(body))
        route(signForm = invalid.first())
        val result = run()
        assertFalse(result.success)
        assertTrue(result.summary.contains("本次未提交签到"))
        noPost()
    }

    @Test fun 登录和自检不打开表单不提交也不冒充当日已签() {
        route()
        val auth = client.authenticate(cookies)
        assertEquals("42", auth.accountId)
        assertEquals("示例账号", auth.displayName)
        assertNull(auth.loginVisit)
        assertTrue(client.probeSession(cookies) is SessionProbeResult.Ok)
        assertEquals(listOf(ZhidaoClient.SIGN_PAGE, ZhidaoClient.SIGN_PAGE), fake.requests.map { it.url })
        noPost()
    }

    @Test fun 未签提示与当天个人记录冲突时不提交也不成功() {
        route(beforeHistory = todayHistory)
        val result = run()
        assertFalse(result.success)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertTrue(result.summary.contains("未提交"))
        noPost()
    }

    @Test fun 未知状态往日记录和累计奖励都不能授权提交() {
        route(beforeIndex = neutralIndex + "<div>上次奖励10积分 累计签到999次</div>")
        val result = run()
        assertFalse(result.success)
        assertTrue(result.rewards.isEmpty())
        noPost()
    }

    @Test fun 缺少账号信息时不发请求() {
        assertFalse(run(null).success)
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun 主页历史和表单任一身份变化均拒绝提交() {
        for (which in 0..2) {
            val transport = FakeTransport()
            transport.on("plugin.php") { request ->
                val body = when {
                    request.url == ZhidaoClient.HISTORY -> oldHistory.let { if (which == 1) it.replace("'42'", "'43'") else it }
                    request.url.contains("dc_signin:sign") -> form.let { if (which == 2) it.replace("'42'", "'43'") else it }
                    else -> index.let { if (which == 0) it.replace("'42'", "'43'") else it }
                }
                TransportResponse(body)
            }
            assertFalse(ZhidaoClient(PlatformHttp(transport)).runDaily(cookies, "42", now).success)
            assertTrue(transport.requests.none { it.body != null })
        }
    }

    @Test fun 缺失冲突隐藏禁用和跨域表单参数不允许提交() {
        val invalid = listOf(
            form.replace("name=\"formhash\"", "name=\"unknown\""),
            form.replace("value=\"demo1234\"", "value=\"\""),
            form.replace("method=\"post\"", "method=\"get\""),
            form.replace("action=\"plugin.php?id=dc_signin:sign\"", "action=\"https://kindle.smgzd.com/plugin.php?id=dc_signin:sign\""),
            form.replace("<form id=\"signform\"", "<form hidden id=\"signform\""),
            form.replace("<button type=\"submit\"", "<button disabled type=\"submit\""),
            form.replace("alt=\"开心\"", "alt=\"未知心情\""),
            form.replace("check(this, 1)", "check(this, 2)"),
            form.replace("title=\"来自站点的开心默认文字\"", "title=\"\""),
            form.replace("name=\"referer\"", "name=\"formhash\""),
        )
        for (body in invalid) assertNull(ZhidaoPage.signForm(body))
        route(signForm = invalid.first())
        assertFalse(run().success)
        noPost()
    }

    @Test fun 提交响应声称成功但当日个人记录缺失时不能成功或重发() {
        route(afterHistory = oldHistory)
        val result = run()
        assertFalse(result.success)
        assertTrue(result.summary.contains("已尝试提交"))
        assertTrue(result.rewards.isEmpty())
        assertEquals(1, fake.requests.count { it.body != null })
    }

    @Test fun 控件实际归属或提交方式不明确时拒绝采用表单() {
        val invalid = listOf(
            form.replace("name=\"content\"", "name=\"content\" form=\"other-form\""),
            form.replace("<button type=\"submit\"", "<button formaction=\"https://example.invalid/submit\" type=\"submit\""),
            form.replace("<button type=\"submit\"", "<button formmethod=\"get\" type=\"submit\""),
            form.replace("<button type=\"submit\"", "<button formenctype=\"text/plain\" type=\"submit\""),
            form.replace("<ul class=\"dcsignin_list\">", "<form id=\"nested\"><ul class=\"dcsignin_list\">")
                .replace("</ul>", "</ul></form>"),
            form.replace("id=\"emot_1\"", "id=\"emot_1\" aria-disabled=\" TRUE \""),
            form.replace("<button type=\"submit\"", "<button aria-disabled=\"TRUE\" type=\"submit\""),
            form.replace("id=dc_signin:sign\"", "id=dc_signin:sign&amp;inajax=0&amp;inajax=1\""),
        )
        for (body in invalid) assertNull(ZhidaoPage.signForm(body))
        assertTrue(ZhidaoPage.signForm(form.replace("name=\"content\"", "name=\"content\" form=\"signform\"")) != null)
        route(signForm = invalid.first())
        assertFalse(run().success)
        noPost()
    }

    @Test fun 请求送达后断网仍只重读一次并能由个人记录确认() {
        route(submit = { throw IOException("offline") })
        assertTrue(run().success)
        assertEquals(1, fake.requests.count { it.body != null })
    }

    @Test fun 请求断网且未找到当日记录时说明已尝试未确认() {
        route(afterHistory = oldHistory, submit = { throw IOException("offline") })
        val result = run()
        assertFalse(result.success)
        assertTrue(result.summary.contains("已尝试提交"))
        assertEquals(1, fake.requests.count { it.body != null })
    }

    @Test fun 提交后账号变化或首页仍明确未签时拒绝成功() {
        for (personal in listOf(todayHistory, todayHistory.replace("'42'", "'43'"))) {
            val transport = FakeTransport()
            var posted = false
            transport.on("plugin.php") { request ->
                TransportResponse(when {
                    request.body != null -> { posted = true; "done" }
                    request.url == ZhidaoClient.HISTORY -> if (posted) personal else oldHistory
                    request.url.contains("dc_signin:sign") -> form
                    else -> index
                })
            }
            assertFalse(ZhidaoClient(PlatformHttp(transport)).runDaily(cookies, "42", now).success)
            assertEquals(1, transport.requests.count { it.body != null })
        }
    }

    @Test fun 日期按执行归属日核对跨年不复用前一天奖励() {
        route(beforeHistory = todayHistory, beforeIndex = neutralIndex)
        val tomorrow = day.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertFalse(client.runDaily(cookies, "42", tomorrow).success)
        noPost()
    }

    @Test fun 只认个人区域独立表格当日唯一奖励行() {
        assertEquals(HistoryStatus.CONFIRMED, ZhidaoPage.history(todayHistory, day).status)
        assertEquals(HistoryStatus.MISSING, ZhidaoPage.history(oldHistory, day).status)
        val row = todayHistory.lineSequence().single { it.contains("08:01") }
        for ((start, end) in listOf(
            "<div hidden>" to "</div>", "<template>" to "</template>", "<script>" to "</script>",
            "<!--" to "-->", "<div class='example'>" to "</div>", "<div style='display:none'>" to "</div>",
        )) assertEquals(start, HistoryStatus.MISSING, ZhidaoPage.history(todayHistory.replace(row, start + row + end), day).status)
        assertEquals(HistoryStatus.UNKNOWN, ZhidaoPage.history(todayHistory.replace("class=\"mn\"", "class=\"menu\""), day).status)
        assertEquals(HistoryStatus.CONFLICT, ZhidaoPage.history(todayHistory.replace(row, row + row), day).status)
        assertEquals(HistoryStatus.CONFLICT, ZhidaoPage.history(todayHistory.replace("<td>7</td>", "<td>错误</td>"), day).status)
        assertEquals(HistoryStatus.UNKNOWN, ZhidaoPage.history(todayHistory.replace("2026-12-31 08:01", "2026-12-31 25:01"), day).status)
    }

    @Test fun 访客验证与限流分类且不提交() {
        for ((status, kind) in listOf(401 to FailureKind.SESSION, 403 to FailureKind.CAPTCHA, 429 to FailureKind.RATE_LIMIT, 503 to FailureKind.SERVER)) {
            val transport = FakeTransport()
            transport.fail("plugin.php", HeyboxHttpException(status, "private"))
            val result = ZhidaoClient(PlatformHttp(transport)).runDaily(cookies, "42", now)
            assertEquals(kind, result.errorKind)
            assertEquals(status == 401, result.sessionExpired)
            assertTrue(transport.requests.none { it.body != null })
        }
        route(beforeIndex = index.replace("'42'", "'0'"))
        assertTrue(run().sessionExpired)
    }

    @Test fun HTTP567拦截使认证探测和任务保持未确认且不提交() {
        val transport = FakeTransport()
        transport.fail("plugin.php", HeyboxHttpException(567, "private"))
        assertBlockedRead(transport)
    }

    @Test fun 成功状态中的明确拦截正文同样不能作为账号或签到证据() {
        for (body in listOf(
            "<h1>请求已被站点的安全策略拦<span>截。</span></h1>",
            "<p>本次访问已被限制。</p><footer>Tencent Cloud EdgeOne</footer>",
        )) {
            val transport = FakeTransport()
            transport.on("plugin.php", body + index)
            assertBlockedRead(transport)
        }
    }

    @Test fun 普通页面仅提及EdgeOne防护服务不等于被拦截() {
        route(beforeIndex = index + "<footer>由 EdgeOne 提供防护</footer>")
        assertEquals("42", client.authenticate(cookies).accountId)
        assertTrue(client.probeSession(cookies) is SessionProbeResult.Ok)
        noPost()
    }

    @Test fun 提交收到HTTP567时只尝试一次并提示结果尚未确认() {
        route(submit = { throw HeyboxHttpException(567, "private") })
        assertBlockedAfterPost()
    }

    @Test fun 提交返回成功状态的拦截页时只尝试一次并提示结果尚未确认() {
        route(submit = { TransportResponse("<h1>请求已被站点的安全策略拦截。</h1>") })
        assertBlockedAfterPost()
    }

    private fun assertBlockedRead(transport: FakeTransport) {
        val blockedClient = ZhidaoClient(PlatformHttp(transport))
        val failure = assertThrows(ZhidaoClient.SignFailure::class.java) { blockedClient.authenticate(cookies) }
        assertEquals(FailureKind.VERIFY, failure.kind)
        assertTrue(failure.hint.contains("安全策略拦截"))
        assertTrue(failure.hint.contains("同一手机浏览器"))
        assertTrue(failure.hint.contains("站点管理员"))
        assertFalse(failure.hint.contains("完成验证"))
        val probe = blockedClient.probeSession(cookies) as SessionProbeResult.Unavailable
        assertEquals(FailureKind.VERIFY, probe.kind)
        val result = blockedClient.runDaily(cookies, "42", now)
        assertFalse(result.success)
        assertFalse(result.sessionExpired)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertTrue(result.summary.contains("本次未提交签到"))
        assertTrue(result.rewards.isEmpty())
        assertEquals(3, transport.requests.size)
        assertTrue(transport.requests.none { it.body != null })
        transport.assertAllRequestsMatched()
    }

    private fun assertBlockedAfterPost() {
        val result = run()
        assertFalse(result.success)
        assertFalse(result.sessionExpired)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertTrue(result.summary.contains("已尝试提交知道漫画签到，尚未确认结果"))
        assertTrue(result.summary.contains("安全策略拦截"))
        assertFalse(result.summary.contains("本次未提交签到"))
        assertTrue(result.rewards.isEmpty())
        assertEquals(1, fake.requests.count { it.body != null })
        assertEquals(4, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test fun 预算超时向上层传播() {
        fake.fail("plugin.php", RunTimeoutException("fixture", 2_000L, 1_000L))
        assertThrows(RunTimeoutException::class.java) { run() }
    }
}
