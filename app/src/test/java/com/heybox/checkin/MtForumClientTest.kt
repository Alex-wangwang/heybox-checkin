package com.heybox.checkin

import com.heybox.checkin.core.PlatformHttpException
import com.heybox.checkin.core.RetryingTransport
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.TransportResponse
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.PlatformRunResult
import com.heybox.checkin.core.platform.SessionProbeResult
import com.heybox.checkin.core.platform.mt.MtForumClient
import com.heybox.checkin.data.AppLog
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.Platform
import com.heybox.checkin.data.failureGuidance
import com.heybox.checkin.testing.FakeTransport
import com.heybox.checkin.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URI
import java.net.URLDecoder

/**
 * MT 论坛的离线契约。所有 HTML/XML 均为新写的模拟输入，
 * 桌面已签和未签控件按登录后观察的结构重建，不能把模拟测试当作线上签到验收。
 */
class MtForumClientTest {
    private val fixtureUid = "424242"
    private val cookies = mapOf(
        "test_2132_auth" to "test-auth-do-not-display",
        "test_2132_saltkey" to "test-salt-do-not-display",
    )

    private fun client(fake: FakeTransport) = MtForumClient(PlatformHttp(fake))

    private fun page(fake: FakeTransport, fixture: String) {
        fake.on("plugin.php", Fixtures.load("mt/$fixture"))
    }

    private fun flow(
        after: String = "session_signed.html",
        ajax: String = "ajax_success.xml",
        before: String = Fixtures.load("mt/session_unsigned.html"),
    ): FakeTransport = FakeTransport().apply {
        var pageCalls = 0
        on("plugin.php") {
            TransportResponse(if (pageCalls++ == 0) before else Fixtures.load("mt/$after"))
        }
        on("k_misign-sign.html", Fixtures.load("mt/$ajax"))
    }

    private fun assertNoCompletedTask(result: PlatformRunResult) {
        assertFalse(result.success)
        assertFalse(result.tasks.values.any { it == "finish" })
        assertNull(result.rewards["signed"])
        assertNull(result.rewards["points"])
    }

    private fun comiisPage(): String = Fixtures.load("mt/session_unsigned.html").replace(
        "<script>var discuz_uid = '424242', cookiepre = 'test_2132_';</script>",
        "<script>var discuz_uid = '424242', cookiepre = 'test_2132_', " +
            "comiis = {'uid': '424242'}; " +
            "var hosts = new Array('bbs.binmt.cc', window.location.host);</script>",
    )

    private fun requestsDesktop(url: String): Boolean =
        URI(url).rawQuery.orEmpty().split('&').contains("mobile=no")

    private fun desktopDailyPage(controls: String, days: Long = 41L): String =
        Fixtures.load("mt/session_unsigned.html").replace(
            "<div id=\"midaben_sign\"><a href=\"javascript:;\">签到领奖</a></div>",
            "<div class='lineB extra'><div class='qdleft'>$controls</div>" +
                "<div class='qdright'><span>累计签到 $days 天</span><span>本月补签 3 次</span></div></div>",
        ).replace("id=\"lxtdays\" value=\"41\"", "id=\"lxtdays\" value=\"$days\"")

    @Test
    fun `凭据只要求非空 auth Cookie 不固定站点前缀`() {
        assertTrue(MtForumClient.hasCredential(cookies))
        assertTrue(MtForumClient.hasCredential(mapOf("another_prefix_auth" to "fake-auth")))
        assertFalse(MtForumClient.hasCredential(emptyMap()))
        assertFalse(MtForumClient.hasCredential(mapOf("test_2132_auth" to " ")))
        assertFalse(MtForumClient.hasCredential(mapOf("test_2132_saltkey" to "fake-salt")))
    }

    @Test
    fun `缺少凭据不请求网站也不报完成`() {
        val fake = FakeTransport()
        val result = client(fake).runDaily(emptyMap(), fixtureUid) {}
        assertNoCompletedTask(result)
        assertTrue(result.sessionExpired)
        assertTrue(fake.requests.isEmpty())
        assertNull(client(fake).profile(emptyMap()))
        assertTrue(client(fake).probeSession(emptyMap()) is SessionProbeResult.Expired)
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `未签到提交后必须重新读取已签状态才算完成`() {
        val fake = flow()
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertTrue(result.success)
        assertEquals("finish", result.tasks["checkin"])
        assertEquals(1L, result.rewards["signed"])
        assertEquals(42L, result.rewards["days"])
        assertNull(result.rewards["points"])
        assertFalse(result.signUnpaid)
        assertEquals(listOf("plugin.php", "k_misign-sign.html", "plugin.php"), fake.requests.map { URI(it.url).path.substringAfterLast('/') })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `桌面空签到链接与个人未签提示共同确认后只提交一次并回读已签`() {
        val fake = flow(before = Fixtures.load("mt/desktop_unsigned.html"), after = "desktop_signed.html")
        val diagnostics = mutableListOf<String>()
        val http = PlatformHttp(fake, userAgent = "Android Mobile")
        val result = MtForumClient(http) { diagnostics += AppLog.redact("MT $it") }
            .runDaily(cookies, fixtureUid) {}
        assertTrue(result.summary, result.success)
        assertEquals(42L, result.rewards["days"])
        assertEquals(listOf("UNSIGNED", "SIGNED"), diagnostics.map {
            it.substringAfter("checkin_status=").substringBefore(' ')
        })
        assertEquals(3, fake.requests.size)
        assertEquals(MtForumClient.SIGN_PAGE, fake.requests.first().url)
        assertEquals(MtForumClient.SIGN_PAGE, fake.requests.last().url)
        val action = fake.requests.single { it.url.contains("operation=qiandao") }
        assertEquals("bbs.binmt.cc", URI(action.url).host)
        assertTrue(action.url.contains("formhash=a1b2c3d4"))
        assertTrue(fake.requests.all { it.privateResponse })
        assertTrue(fake.requests.all { it.headers["User-Agent"] == "Android Mobile" })
        assertFalse(diagnostics.any { "a1b2c3d4" in it || "424242" in it })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `桌面图形未签在复查时仍未变化不得再发签到或报成功`() {
        val fake = flow(before = Fixtures.load("mt/desktop_unsigned.html"), after = "desktop_unsigned.html")
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertTrue(result.summary.contains("已尝试提交"))
        assertEquals(1, fake.requests.count { it.url.contains("operation=qiandao") })
        assertEquals(2, fake.requests.count { it.url == MtForumClient.SIGN_PAGE })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `桌面图形未签与已签证据冲突或页面与链接参数不一致时只读`() {
        val desktop = Fixtures.load("mt/desktop_unsigned.html")
        for (html in listOf(
            desktop.replace("</a>", "</a><span class='btn btnvisted'></span>"),
            desktop.replace("您今天还没有签到", "您今天还没有签到</div><div class='font'>您的签到排名：8"),
            desktop.replace("</body>", "<button id='midaben_sign'>今日已签</button></body>"),
            desktop + Fixtures.load("mt/desktop_signed.html"),
            desktop.replace("formhash=a1b2c3d4", "formhash=1234abcd"),
            desktop.replace("name=\"formhash\"", "name=\"unknown\""),
            desktop.replace("operation=qiandao", "operation=buqian"),
        )) {
            val fake = FakeTransport().apply { on("plugin.php", html) }
            val result = client(fake).runDaily(cookies, fixtureUid) {}
            assertNoCompletedTask(result)
            assertEquals(FailureKind.VERIFY, result.errorKind)
            assertEquals(listOf(MtForumClient.SIGN_PAGE), fake.requests.map { it.url })
        }
    }

    @Test
    fun `桌面签到账号与已保存账号不一致时不提交也不记已签`() {
        for (file in listOf("desktop_unsigned.html", "desktop_signed.html")) {
            val fake = FakeTransport().also { page(it, file) }
            val result = client(fake).runDaily(cookies, expectedUid = "515151") {}
            assertNoCompletedTask(result)
            assertTrue(result.summary.contains("重新登录"))
            assertEquals(listOf(MtForumClient.SIGN_PAGE), fake.requests.map { it.url })
        }
    }

    @Test
    fun `缺少保存的账号信息时不得按网页上的账号执行`() {
        for (uid in listOf(null, "", " ")) {
            val fake = FakeTransport()
            val result = client(fake).runDaily(cookies, uid) {}
            assertNoCompletedTask(result)
            assertTrue(result.summary.contains("重新登录"))
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun `桌面提交时断网只回读不重发并以同一账号的已签为准`() {
        var reads = 0
        val fake = FakeTransport().apply {
            fail("operation=qiandao", IOException("offline"))
            on(MtForumClient.SIGN_PAGE) {
                val fixture = if (reads++ == 0) "desktop_unsigned.html" else "desktop_signed.html"
                TransportResponse(Fixtures.load("mt/$fixture"))
            }
        }
        val transport = RetryingTransport(fake) { error("不得自动重发签到") }
        val result = MtForumClient(PlatformHttp(transport)).runDaily(cookies, fixtureUid) {}
        assertTrue(result.summary, result.success)
        assertEquals(2, reads)
        assertEquals(1, fake.requests.count { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `桌面图形已签和同区个人排名只读一次即确认`() {
        val fake = FakeTransport().also { page(it, "desktop_signed.html") }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertTrue(result.summary, result.success)
        assertTrue(result.summary.contains("今日已签到"))
        assertEquals(42L, result.rewards["days"])
        assertEquals(listOf(MtForumClient.SIGN_PAGE), fake.requests.map { it.url })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `提交仅一次后以同账号的图形已签状态确认结果`() {
        val fake = flow(after = "desktop_signed.html")
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertTrue(result.summary, result.success)
        assertEquals(42L, result.rewards["days"])
        assertEquals(2, fake.requests.count { it.url == MtForumClient.SIGN_PAGE })
        assertEquals(1, fake.requests.count { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `图形已签与明确未签冲突或证据不足时只读不报完成`() {
        val graphic = Fixtures.load("mt/desktop_signed.html")
        for (body in listOf(
            graphic.replace("</span>", "</span><a class='btn'>签到</a>"),
            graphic.replace("</body>", "<div id='JD_sign'>今日未签到</div></body>"),
            graphic.replace("qdleft", "qdright"),
            graphic.replace("<span", "<span hidden"),
            graphic.replace("您的签到排名：123", "您今天还没有签到"),
            graphic.replace("<body>", "<body><template><template></template>").replace("</body>", "</template></body>"),
        )) {
            val fake = FakeTransport().apply { on("plugin.php", body) }
            val result = client(fake).runDaily(cookies, fixtureUid) {}
            assertNoCompletedTask(result)
            assertEquals(FailureKind.VERIFY, result.errorKind)
            assertEquals(listOf(MtForumClient.SIGN_PAGE), fake.requests.map { it.url })
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `实际日志脱敏后保留签到分类并遮盖授权和表单参数`() {
        for ((file, status) in mapOf("session_signed.html" to "SIGNED", "session_unknown.html" to "UNKNOWN")) {
            val fake = FakeTransport().also { page(it, file) }
            val diagnostics = mutableListOf<String>()
            MtForumClient(PlatformHttp(fake)) { diagnostics += AppLog.redact("MT $it") }
                .runDaily(cookies, fixtureUid) {}
            assertEquals("MT checkin_status=$status formhash_present=true template=desktop", diagnostics.single())
            assertEquals("?state=<脱敏>&formhash=<脱敏>", AppLog.redact("?state=test-state&formhash=a1b2c3d4"))
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `今日已签只读一次不再提交也不把累计奖励算作当日积分`() {
        val fake = FakeTransport().also { page(it, "session_signed.html") }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertTrue(result.success)
        assertEquals(1L, result.rewards["signed"])
        assertEquals(42L, result.rewards["days"])
        assertNull(result.rewards["points"])
        assertEquals("finish", result.tasks["checkin"])
        assertEquals(1, fake.requests.size)
        assertTrue(result.summary.contains("已签"))
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `提交使用当前页面的 formhash 和原 Cookie 且不向别的主机请求`() {
        val fake = flow()
        client(fake).runDaily(cookies, fixtureUid) {}
        val sign = fake.requests.single { URI(it.url).path.endsWith("k_misign-sign.html") }
        val query = URI(sign.url).rawQuery.split('&').associate { item ->
            val parts = item.split('=', limit = 2)
            URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
        }
        assertEquals("qiandao", query["operation"])
        assertEquals("a1b2c3d4", query["formhash"])
        assertEquals("1", query["inajax"])
        assertNull(sign.body)
        assertEquals("XMLHttpRequest", sign.headers["X-Requested-With"])
        assertTrue(sign.headers["Referer"].orEmpty().startsWith(MtForumClient.WEB))
        for (request in fake.requests) {
            assertEquals("https", URI(request.url).scheme)
            assertEquals("bbs.binmt.cc", URI(request.url).host)
            assertTrue(request.headers["Cookie"].orEmpty().contains("test_2132_auth=${cookies.getValue("test_2132_auth")}"))
            assertFalse(request.url.contains(cookies.getValue("test_2132_auth")))
        }
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `formhash 属性乱序与单引号不影响提交`() {
        val before = Fixtures.load("mt/session_unsigned.html").replace(
            "<input type=\"hidden\" name=\"formhash\" value=\"a1b2c3d4\" />",
            "<input value='d4c3b2a1' type='hidden' name='formhash'>",
        )
        val fake = flow(before = before)
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertTrue(result.success)
        assertTrue(fake.requests.single { it.url.contains("operation=qiandao") }.url.contains("formhash=d4c3b2a1"))
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `未签但 formhash 缺失时不猜参数也不提交`() {
        val before = Fixtures.load("mt/session_unsigned.html").replace(Regex("<input[^>]+name=\"formhash\"[^>]*>"), "")
        val fake = FakeTransport().apply { on("plugin.php", before) }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertFalse(result.sessionExpired)
        assertEquals(1, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `访客页即使有 formhash 和 HTTP200 也不能签到`() {
        val fake = FakeTransport().also { page(it, "session_guest.html") }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertTrue(result.sessionExpired)
        assertEquals(FailureKind.SESSION, result.errorKind)
        assertEquals(1, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `有身份但签到状态未知不能仅因未出现未签文案而报成功`() {
        val fake = FakeTransport().also { page(it, "session_unknown.html") }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertTrue(result.summary.contains("未提交签到"))
        val hint = failureGuidance(requireNotNull(result.errorKind), Platform.MT)
        assertFalse(hint.contains("请求发出") || hint.contains("到账") || hint.contains("自动复查"))
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertFalse(result.sessionExpired)
        assertEquals(1, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `完全未知的 HTML 不确认登录或签到也不泄露原文`() {
        val fake = FakeTransport().apply { on("plugin.php", "<html>unexpected ${cookies.getValue("test_2132_auth")}</html>") }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertFalse(result.sessionExpired)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertFalse(result.summary.contains(cookies.getValue("test_2132_auth")))
        assertFalse(result.error.orEmpty().contains(cookies.getValue("test_2132_auth")))
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `AJAX 报成功而复核仍未签时不得报完成`() {
        val fake = flow(after = "session_unsigned.html")
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertTrue(result.summary.contains("已尝试提交"))
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertFalse(result.sessionExpired)
        assertEquals(3, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `AJAX 报已签但复核未知仍不算完成`() {
        val fake = flow(after = "session_unknown.html", ajax = "ajax_already.xml")
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertFalse(result.sessionExpired)
        assertEquals(3, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `AJAX 没有成功文案但复核明确已签仍可完成`() {
        var pageCalls = 0
        val transport = FakeTransport().apply {
            on("plugin.php") {
                TransportResponse(Fixtures.load(if (pageCalls++ == 0) "mt/session_unsigned.html" else "mt/session_signed.html"))
            }
            on("k_misign-sign.html", "<root><![CDATA[状态已更新]]></root>")
        }
        val result = client(transport).runDaily(cookies, fixtureUid) {}
        assertTrue(result.success)
        assertEquals(3, transport.requests.size)
        transport.assertAllRequestsMatched()
    }

    @Test
    fun `验证码先于访客标记处理且不做登录过期`() {
        val fake = FakeTransport().also { page(it, "challenge.html") }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.CAPTCHA, result.errorKind)
        assertFalse(result.sessionExpired)
        assertEquals(1, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `提交遇到验证码不标记已签或继续高频请求`() {
        val fake = flow(ajax = "challenge.html")
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.CAPTCHA, result.errorKind)
        assertFalse(result.sessionExpired)
        assertEquals(1, fake.requests.count { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `HTTP403 不据此认定 Cookie 过期`() {
        val fake = FakeTransport().apply { fail("plugin.php", PlatformHttpException(403, "Forbidden")) }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertFalse(result.sessionExpired)
        assertTrue(result.errorKind == FailureKind.CAPTCHA || result.errorKind == FailureKind.OTHER)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `HTTP 限流和服务错误与网络故障分类且不暴露响应内容`() {
        for ((error, expectedKind) in listOf(
            PlatformHttpException(429, cookies.getValue("test_2132_auth")) to FailureKind.RATE_LIMIT,
            PlatformHttpException(503, cookies.getValue("test_2132_auth")) to FailureKind.SERVER,
            IOException("offline") to FailureKind.NETWORK,
        )) {
            val fake = FakeTransport().apply { fail("plugin.php", error) }
            val result = client(fake).runDaily(cookies, fixtureUid) {}
            assertNoCompletedTask(result)
            assertFalse(result.sessionExpired)
            assertEquals(expectedKind, result.errorKind)
            assertFalse(result.summary.contains(cookies.getValue("test_2132_auth")))
            assertFalse(result.error.orEmpty().contains(cookies.getValue("test_2132_auth")))
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `执行预算超时保留给上层处理`() {
        val timeout = RunTimeoutException("MT论坛", 61_000, 60_000)
        val fake = FakeTransport().apply { fail("plugin.php", timeout) }
        val caught = assertThrows(RunTimeoutException::class.java) {
            client(fake).runDaily(cookies, fixtureUid) {}
        }
        assertSame(timeout, caught)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `profile 只读稳定 UID 和昵称并保留会话`() {
        val fake = FakeTransport().also { page(it, "session_unsigned.html") }
        val profile = client(fake).profile(cookies)
        assertNotNull(profile)
        assertEquals("424242", profile?.uid)
        assertEquals("测试用户", profile?.name)
        assertEquals(cookies, profile?.cookies)
        assertEquals(1, fake.requests.size)
        assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `移动 Comiis 混合脚本保持未确认但桌面模板可读取账号和只读探测`() {
        val mobile = comiisPage()
        val unsupported = FakeTransport().apply { on("plugin.php", mobile) }
        assertNull(client(unsupported).profile(cookies))
        val mobileProbe = client(unsupported).probeSession(cookies)
        assertTrue(mobileProbe is SessionProbeResult.Unavailable)
        assertEquals(FailureKind.VERIFY, (mobileProbe as SessionProbeResult.Unavailable).kind)
        assertFalse(unsupported.requests.any { it.url.contains("operation=qiandao") })
        unsupported.assertAllRequestsMatched()

        val desktop = Fixtures.load("mt/session_unsigned.html")
        val fake = FakeTransport().apply {
            on("plugin.php") { request ->
                TransportResponse(if (requestsDesktop(request.url)) desktop else mobile)
            }
        }
        val mt = client(fake)
        val profile = mt.profile(cookies)
        assertNotNull(profile)
        assertEquals("424242", profile?.uid)
        assertEquals("测试用户", profile?.name)
        assertEquals(cookies, profile?.cookies)
        assertTrue(mt.probeSession(cookies) is SessionProbeResult.Ok)
        assertEquals(2, fake.requests.size)
        assertTrue(fake.requests.all { requestsDesktop(it.url) })
        assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `签到前后和再次执行均读桌面模板且最多提交一次`() {
        var signed = false
        val mobile = comiisPage()
        val fake = FakeTransport().apply {
            on("plugin.php") { request ->
                val desktop = Fixtures.load(if (signed) "mt/session_signed.html" else "mt/session_unsigned.html")
                TransportResponse(if (requestsDesktop(request.url)) desktop else mobile)
            }
            on("k_misign-sign.html") {
                signed = true
                TransportResponse(Fixtures.load("mt/ajax_success.xml"))
            }
        }
        val mt = client(fake)
        val first = mt.runDaily(cookies, fixtureUid) {}
        assertTrue(first.success)
        assertEquals(42L, first.rewards["days"])
        val second = mt.runDaily(cookies, fixtureUid) {}
        assertTrue(second.success)
        assertTrue(second.summary.contains("已签"))
        val reads = fake.requests.filter { URI(it.url).path.endsWith("plugin.php") }
        assertEquals(3, reads.size)
        assertTrue(reads.all { requestsDesktop(it.url) })
        assertEquals(1, fake.requests.count { it.url.contains("operation=qiandao") })
        assertEquals(4, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `桌面 UID 为零时有效 Cookie 和签到控件也不能确认登录`() {
        val body = Fixtures.load("mt/session_unsigned.html").replace(
            "var discuz_uid = '424242'", "var discuz_uid = '0'",
        )
        val fake = FakeTransport().apply { on("plugin.php", body) }
        val mt = client(fake)
        assertNull(mt.profile(cookies))
        assertTrue(mt.probeSession(cookies) is SessionProbeResult.Expired)
        val result = mt.runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertTrue(result.sessionExpired)
        assertEquals(FailureKind.SESSION, result.errorKind)
        assertEquals(3, fake.requests.size)
        assertTrue(fake.requests.all { requestsDesktop(it.url) })
        assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `身份诊断只含确认分类和模板且不带身份或凭据`() {
        val desktop = Fixtures.load("mt/session_unsigned.html").replace(
            "</body>", "<p>${cookies.getValue("test_2132_auth")}</p></body>",
        )
        val sensitive = listOf("424242", "测试用户", "a1b2c3d4") + cookies.values
        val cases = listOf(
            desktop to "profile_confirmed template=desktop",
            comiisPage() to "profile_unconfirmed kind=VERIFY template=desktop",
            desktop.replace("var discuz_uid = '424242'", "var discuz_uid = '0'") to
                "profile_unconfirmed kind=SESSION template=desktop",
        )
        for ((body, expected) in cases) {
            val diagnostics = mutableListOf<String>()
            val fake = FakeTransport().apply { on("plugin.php", body) }
            MtForumClient(PlatformHttp(fake)) { diagnostics += it }.profile(cookies)
            assertEquals(listOf(expected), diagnostics)
            assertTrue(diagnostics.all { message -> sensitive.none { message.contains(it) } })
            fake.assertAllRequestsMatched()
        }
        val diagnostics = mutableListOf<String>()
        val fake = FakeTransport().apply {
            fail("plugin.php", IOException("failed ${cookies.getValue("test_2132_auth")}"))
        }
        assertNull(MtForumClient(PlatformHttp(fake)) { diagnostics += it }.profile(cookies))
        assertEquals(listOf("profile_unconfirmed kind=NETWORK template=desktop"), diagnostics)
        assertTrue(diagnostics.all { message -> sensitive.none { message.contains(it) } })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `桌面每日按钮无 ID 且内嵌文字和统计共存时可签到并重读确认`() {
        for (tag in listOf("a", "button")) {
            val before = desktopDailyPage("<$tag class='extra btn'><span>签</span><span>到</span></$tag>")
            val after = desktopDailyPage(
                "<$tag class='btnvisted extra'><span>已</span><span>签到</span></$tag>" +
                    "<a class='btn'>补签</a>",
                days = 42L,
            )
            var reads = 0
            val fake = FakeTransport().apply {
                on("plugin.php") { TransportResponse(if (reads++ == 0) before else after) }
                on("k_misign-sign.html", Fixtures.load("mt/ajax_success.xml"))
            }
            val diagnostics = mutableListOf<String>()
            val result = MtForumClient(PlatformHttp(fake)) { diagnostics += it }
                .runDaily(cookies, fixtureUid) {}
            assertTrue(tag, result.success)
            assertEquals(tag, "finish", result.tasks["checkin"])
            assertEquals(tag, 42L, result.rewards["days"])
            assertEquals(tag, 2, reads)
            assertEquals(tag, 1, fake.requests.count { it.url.contains("operation=qiandao") })
            assertEquals(tag, 3, fake.requests.size)
            assertTrue(tag, diagnostics.contains("checkin_status=UNSIGNED formhash_present=true template=desktop"))
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `桌面已签到按钮旁有补签按钮时保持已签且不重复提交`() {
        for (tag in listOf("a", "button")) {
            val body = desktopDailyPage(
                "<$tag class='btnvisted'><span>已签到</span></$tag>" +
                    "<a class='btn'><span>补签</span></a>" +
                    "<div hidden><a class='btn'>签到</a></div>",
                days = 42L,
            )
            val fake = FakeTransport().apply { on("plugin.php", body) }
            val diagnostics = mutableListOf<String>()
            val result = MtForumClient(PlatformHttp(fake)) { diagnostics += it }
                .runDaily(cookies, fixtureUid) {}
            assertTrue(tag, result.success)
            assertTrue(tag, result.summary.contains("已签"))
            assertEquals(tag, 42L, result.rewards["days"])
            assertEquals(tag, 1, fake.requests.size)
            assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
            assertTrue(tag, diagnostics.contains("checkin_status=SIGNED formhash_present=true template=desktop"))
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `每日按钮区域以外和近似 CSS 类不能提供签到状态`() {
        val candidates = listOf(
            "<a class='btn'>签到</a>",
            "<div class='qdleft'><button class='btn'>签到</button></div>",
            "<div class='lineB'><a class='btn'>签到</a></div>",
            "<div class='lineB'><div class='qdright'><a class='btnvisted'>已签到</a></div></div>",
            "<div class='lineBefore'><div class='qdleft'><a class='btn'>签到</a></div></div>",
            "<div class='lineB'><div class='qdleftover'><a class='btn'>签到</a></div></div>",
            "<div class='lineB'><div class='qdleft'><a class='btn-other'>签到</a></div></div>",
        )
        for (candidate in candidates) {
            val body = Fixtures.load("mt/session_unknown.html").replace("</body>", "$candidate</body>")
            val fake = FakeTransport().apply { on("plugin.php", body) }
            val diagnostics = mutableListOf<String>()
            val result = MtForumClient(PlatformHttp(fake)) { diagnostics += it }
                .runDaily(cookies, fixtureUid) {}
            assertNoCompletedTask(result)
            assertEquals(candidate, FailureKind.VERIFY, result.errorKind)
            assertEquals(candidate, 1, fake.requests.size)
            assertTrue(candidate, diagnostics.contains("checkin_status=UNKNOWN formhash_present=true template=desktop"))
            assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `补签和统计文字不能冒充每日签到按钮`() {
        for (candidate in listOf(
            "<a class='btn'>补签</a>",
            "<button class='btnvisted'>已补签</button>",
            "<a class='btn'><span>补</span><span>签</span></a>",
            "<span>今日已签到</span><a class='btn'>补签</a>",
            "<a class='btn'>累计签到 42 天</a>",
        )) {
            val fake = FakeTransport().apply { on("plugin.php", desktopDailyPage(candidate)) }
            val result = client(fake).runDaily(cookies, fixtureUid) {}
            assertNoCompletedTask(result)
            assertEquals(candidate, FailureKind.VERIFY, result.errorKind)
            assertEquals(candidate, 1, fake.requests.size)
            assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `隐藏和帮助示例内的桌面每日按钮不能触发签到`() {
        val button = "<div class='lineB'><div class='qdleft'><a class='btn'>签到</a></div></div>"
        val candidates = listOf(
            "<div hidden>$button</div>",
            "<div style='display: none'>$button</div>",
            "<div style='visibility: hidden'>$button</div>",
            "<div aria-hidden='true'>$button</div>",
            "<div class='help'>$button</div>",
            "<template>$button</template>",
            "<pre>$button</pre>",
            "<aside>$button</aside>",
            "<!-- $button -->",
            "<div class='lineB'><div class='qdleft'><a class='btn' hidden>签到</a></div></div>",
        )
        for (candidate in candidates) {
            val body = Fixtures.load("mt/session_unknown.html").replace("</body>", "$candidate</body>")
            val fake = FakeTransport().apply { on("plugin.php", body) }
            val result = client(fake).runDaily(cookies, fixtureUid) {}
            assertNoCompletedTask(result)
            assertEquals(candidate, FailureKind.VERIFY, result.errorKind)
            assertEquals(candidate, 1, fake.requests.size)
            assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `嵌套示例区域不能经预处理暴露按钮或拼出签到标签`() {
        val candidates = listOf(
            "<template><template></template><a class='btn'>签到</a></template>",
            "<template><template></template><a class='btnvisted'>已签到</a></template>",
            "<a class='btn'>签<code><code>x</code>到</code></a>",
        )
        for (candidate in candidates) {
            val fake = FakeTransport().apply { on("plugin.php", desktopDailyPage(candidate)) }
            val diagnostics = mutableListOf<String>()
            val result = MtForumClient(PlatformHttp(fake)) { diagnostics += it }
                .runDaily(cookies, fixtureUid) {}
            assertNoCompletedTask(result)
            assertEquals(candidate, FailureKind.VERIFY, result.errorKind)
            assertEquals(candidate, 1, fake.requests.size)
            assertEquals(listOf("checkin_status=UNKNOWN formhash_present=true template=desktop"), diagnostics)
            assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `每日已签与未签按钮相互冲突时不猜状态也不提交`() {
        val body = desktopDailyPage(
            "<a class='btn'>签到</a><button class='btnvisted'>已签到</button><a class='btn'>补签</a>",
        )
        val fake = FakeTransport().apply { on("plugin.php", body) }
        val diagnostics = mutableListOf<String>()
        val result = MtForumClient(PlatformHttp(fake)) { diagnostics += it }
            .runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertEquals(1, fake.requests.size)
        assertTrue(diagnostics.contains("checkin_status=UNKNOWN formhash_present=true template=desktop"))
        assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `桌面未签按钮明确但 formhash 缺失时诊断区分并且不提交`() {
        val body = desktopDailyPage("<a class='btn'>签到</a>").replace(
            Regex("<input[^>]+name=\"formhash\"[^>]*>"), "",
        )
        val fake = FakeTransport().apply { on("plugin.php", body) }
        val diagnostics = mutableListOf<String>()
        val result = MtForumClient(PlatformHttp(fake)) { diagnostics += it }
            .runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertTrue(result.summary.contains("签到参数") && result.summary.contains("未提交签到"))
        assertEquals(listOf("checkin_status=UNSIGNED formhash_present=false template=desktop"), diagnostics)
        assertEquals(1, fake.requests.size)
        assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `UID 读取忽略 HTML 帮助示例及脚本注释和展示字符串`() {
        val examples = "<!-- <script>var discuz_uid = '111111';</script> -->" +
            "<div class='help'><p>discuz_uid = '222222';</p></div>" +
            "<code><script>var discuz_uid = '333333';</script></code>" +
            "<script>/* discuz_uid = '444444'; */\n// discuz_uid = '555555';\n" +
            "const example = \"discuz_uid = '666666';\";</script>"
        val body = Fixtures.load("mt/session_unsigned.html")
            .replace("<body>", "<body>$examples")
            .replace("var discuz_uid = '424242'", "var STYLEID = '1', discuz_uid = '424242'")
        val fake = FakeTransport().apply { on("plugin.php", body) }
        assertEquals("424242", client(fake).profile(cookies)?.uid)
        assertEquals(1, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `只有 UID 帮助示例而没有真实脚本赋值时不确认身份`() {
        val body = Fixtures.load("mt/session_unsigned.html").replace(
            "<script>var discuz_uid = '424242', cookiepre = 'test_2132_';</script>",
            "<!-- discuz_uid = '424242'; -->" +
                "<p>discuz_uid = '424242';</p>" +
                "<script>const example = \"discuz_uid = '424242';\";</script>",
        )
        val fake = FakeTransport().apply { on("plugin.php", body) }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertNull(client(fake).profile(cookies))
        assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `脚本中的 UID 赋值相互冲突时不猜当前账号也不提交`() {
        val body = Fixtures.load("mt/session_unsigned.html").replace(
            "</body>", "<script>discuz_uid = '515151';</script></body>",
        )
        val fake = FakeTransport().apply { on("plugin.php", body) }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertFalse(result.sessionExpired)
        assertEquals(1, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `非执行脚本和局部代码中的 UID 不能确认身份或触发签到`() {
        val scriptOnly = "<script>var discuz_uid = '424242', cookiepre = 'test_2132_';</script>"
        val examples = listOf(
            "<script>const check = /discuz_uid = 424242;/;</script>",
            "<script>function help() { var discuz_uid = '424242'; }</script>",
            "<script>if (false) { var discuz_uid = '424242'; }</script>",
            "<script type='module'>var discuz_uid = '424242';</script>",
            "<script type='text/plain'>var discuz_uid = '424242';</script>",
            "<script type='application/json'>var discuz_uid = '424242';</script>",
            "<script src='help.js'>var discuz_uid = '424242';</script>",
            "<script src>var discuz_uid = '424242';</script>",
            "<script language='vbscript'>var discuz_uid = '424242';</script>",
            "<script>var discuz_uid = '424242' + '1';</script>",
        )
        for (example in examples) {
            val body = Fixtures.load("mt/session_unsigned.html").replace(scriptOnly, example)
            val fake = FakeTransport().apply { on("plugin.php", body) }
            val mt = client(fake)
            assertNull(example, mt.profile(cookies))
            val probe = mt.probeSession(cookies)
            assertTrue(example, probe is SessionProbeResult.Unavailable)
            assertEquals(example, FailureKind.VERIFY, (probe as SessionProbeResult.Unavailable).kind)
            val result = mt.runDaily(cookies, fixtureUid) {}
            assertNoCompletedTask(result)
            assertEquals(example, FailureKind.VERIFY, result.errorKind)
            assertEquals(example, 3, fake.requests.size)
            assertFalse(example, fake.requests.any { it.url.contains("operation=qiandao") })
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `顶层 UID 初始化兼容逗号声明注释和独立赋值`() {
        val scriptOnly = "<script>var discuz_uid = '424242', cookiepre = 'test_2132_';</script>"
        val scripts = listOf(
            "<script>var STYLEID = '1', /* current user */ discuz_uid = '424242', cookiepre = 'test_2132_';</script>",
            "<script>// current user\n discuz_uid = 424242;</script>",
            "<script type='text/javascript'>const example = \"discuz_uid = '515151';\"; var discuz_uid = '424242';</script>",
            "<script type='application/javascript'>var discuz_uid = \"424242\"</script>",
            "<script data-note=' src '>var discuz_uid = '424242';</script>",
        )
        for (script in scripts) {
            val before = Fixtures.load("mt/session_unsigned.html").replace(scriptOnly, script)
            val readOnly = FakeTransport().apply { on("plugin.php", before) }
            assertEquals(script, "424242", client(readOnly).profile(cookies)?.uid)
            assertTrue(script, client(readOnly).probeSession(cookies) is SessionProbeResult.Ok)
            assertEquals(script, 2, readOnly.requests.size)
            assertFalse(readOnly.requests.any { it.url.contains("operation=qiandao") })
            readOnly.assertAllRequestsMatched()

            val fake = flow(before = before)
            assertTrue(script, client(fake).runDaily(cookies, fixtureUid) {}.success)
            assertEquals(script, 1, fake.requests.count { it.url.contains("operation=qiandao") })
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `真实 UID 与无关帮助脚本共存时仍识别当前账号`() {
        val help = "<script>const check = /discuz_uid = 515151;/;</script>" +
            "<script>function help() { var discuz_uid = '515151'; }</script>" +
            "<script>if (false) { var discuz_uid = '515151'; }</script>" +
            "<script type='module'>var discuz_uid = '515151';</script>" +
            "<script type='text/plain'>var discuz_uid = '515151';</script>" +
            "<script src='help.js'>var discuz_uid = '515151';</script>"
        val before = Fixtures.load("mt/session_unsigned.html").replace("</body>", "$help</body>")
        val readOnly = FakeTransport().apply { on("plugin.php", before) }
        assertEquals("424242", client(readOnly).profile(cookies)?.uid)
        assertTrue(client(readOnly).probeSession(cookies) is SessionProbeResult.Ok)
        assertEquals(2, readOnly.requests.size)
        assertFalse(readOnly.requests.any { it.url.contains("operation=qiandao") })
        readOnly.assertAllRequestsMatched()

        val fake = flow(before = before)
        assertTrue(client(fake).runDaily(cookies, fixtureUid) {}.success)
        assertEquals(1, fake.requests.count { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `profile 不用 Cookie 自报身份代替服务器身份`() {
        val fake = FakeTransport().also { page(it, "session_guest.html") }
        val profile = client(fake).profile(cookies + ("uid" to "424242"))
        assertNull(profile)
        assertEquals(1, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `探测只看登录身份不会因未签到而写入`() {
        for (fixture in listOf(
            "session_unsigned.html", "session_signed.html", "session_unknown.html",
            "desktop_unsigned.html", "desktop_signed.html",
        )) {
            val fake = FakeTransport().also { page(it, fixture) }
            assertTrue(client(fake).probeSession(cookies) is SessionProbeResult.Ok)
            assertEquals(1, fake.requests.size)
            assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `探测访客明确过期而验证码不能当过期`() {
        val guest = FakeTransport().also { page(it, "session_guest.html") }
        assertTrue(client(guest).probeSession(cookies) is SessionProbeResult.Expired)
        guest.assertAllRequestsMatched()
        val challenge = FakeTransport().also { page(it, "challenge.html") }
        val probe = client(challenge).probeSession(cookies)
        assertTrue(probe is SessionProbeResult.Unavailable)
        assertEquals(FailureKind.CAPTCHA, (probe as SessionProbeResult.Unavailable).kind)
        challenge.assertAllRequestsMatched()
    }

    @Test
    fun `探测网络限流与拒绝都不据此认定凭据过期`() {
        for (failure in listOf(
            IOException("offline"),
            PlatformHttpException(403, "Forbidden"),
            PlatformHttpException(429, "Too many requests"),
            PlatformHttpException(503, "Service unavailable"),
        )) {
            val fake = FakeTransport().apply { fail("plugin.php", failure) }
            val probe = client(fake).probeSession(cookies)
            assertTrue(probe is SessionProbeResult.Unavailable)
            assertEquals(1, fake.requests.size)
            fake.assertAllRequestsMatched()
        }
    }

    @Test
    fun `探测未知页面不能算有效身份`() {
        val fake = FakeTransport().apply { on("plugin.php", "<html>maintenance</html>") }
        assertTrue(client(fake).probeSession(cookies) is SessionProbeResult.Unavailable)
        assertNull(client(fake).profile(cookies))
        assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `探测超时同样保留给上层`() {
        val timeout = RunTimeoutException("MT论坛探测", 61_000, 60_000)
        val fake = FakeTransport().apply { fail("plugin.php", timeout) }
        val caught = assertThrows(RunTimeoutException::class.java) { client(fake).probeSession(cookies) }
        assertSame(timeout, caught)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `帮助说明中的已签词句不能冒充当前账号状态`() {
        val helpOnly = Fixtures.load("mt/session_unknown.html").replace(
            "</body>",
            "<aside>如果页面显示“您今天已签到”，表示签到完成。</aside></body>",
        )
        val fake = FakeTransport().apply { on("plugin.php", helpOnly) }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertEquals(1, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `帮助说明中的未签词句不能触发签到提交`() {
        val helpOnly = Fixtures.load("mt/session_unknown.html").replace(
            "</body>",
            "<aside>当看到“您今天还没有签到”时请点击签到按钮。</aside></body>",
        )
        val fake = FakeTransport().apply { on("plugin.php", helpOnly) }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertEquals(1, fake.requests.size)
        assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `普通帮助段落中的独立已签或未签句子不能作为当前状态`() {
        val messages = listOf("您今天已签到", "您今天还没有签到")
        for (message in messages) {
            for (help in listOf(
                "<div class='help'><p>$message</p></div>",
                "<p>$message</p>",
                "<div data-id='midaben_sign'>$message</div>",
                "<div title=\" id='midaben_sign'\">$message</div>",
            )) {
                val body = Fixtures.load("mt/session_unknown.html").replace("</body>", "$help</body>")
                val fake = FakeTransport().apply { on("plugin.php", body) }
                val result = client(fake).runDaily(cookies, fixtureUid) {}
                assertNoCompletedTask(result)
                assertEquals(FailureKind.VERIFY, result.errorKind)
                assertEquals(1, fake.requests.size)
                assertFalse(fake.requests.any { it.url.contains("operation=qiandao") })
                fake.assertAllRequestsMatched()
            }
        }
    }

    @Test
    fun `完整状态句只有在已知签到控件内才被采用`() {
        val unsigned = Fixtures.load("mt/session_unsigned.html").replace(
            "<div id=\"midaben_sign\"><a href=\"javascript:;\">签到领奖</a></div>",
            "<div id='JD_sign'><span>您今天还没有签到</span></div>",
        )
        val toSign = flow(before = unsigned)
        assertTrue(client(toSign).runDaily(cookies, fixtureUid) {}.success)
        assertEquals(1, toSign.requests.count { it.url.contains("operation=qiandao") })
        toSign.assertAllRequestsMatched()

        val signed = Fixtures.load("mt/session_signed.html").replace(
            "<div id=\"midaben_sign\"><span>今日已签到</span></div>",
            "<div id='midaben_sign'><span>您今天已签到，谢谢您的参与！</span></div>",
        )
        val alreadySigned = FakeTransport().apply { on("plugin.php", signed) }
        assertTrue(client(alreadySigned).runDaily(cookies, fixtureUid) {}.success)
        assertEquals(1, alreadySigned.requests.size)
        alreadySigned.assertAllRequestsMatched()
    }

    @Test
    fun `脚本和注释中的已签状态不作为可见证据`() {
        val templatesOnly = Fixtures.load("mt/session_unknown.html").replace(
            "</body>",
            "<script>var example = '您今天已签到';</script>" +
                "<!-- <div id='midaben_sign'>今日已签到</div> -->" +
                "</body>",
        )
        val fake = FakeTransport().apply { on("plugin.php", templatesOnly) }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `复核时换了账号不能把另一个账号的已签算给原账号`() {
        var pageCalls = 0
        val fake = FakeTransport().apply {
            on("plugin.php") {
                val response = if (pageCalls++ == 0) {
                    Fixtures.load("mt/session_unsigned.html")
                } else {
                    Fixtures.load("mt/session_signed.html").replace("424242", "515151")
                }
                TransportResponse(response)
            }
            on("k_misign-sign.html", Fixtures.load("mt/ajax_success.xml"))
        }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertNoCompletedTask(result)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertFalse(result.sessionExpired)
        assertEquals(3, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `Cookie 在读页提交复核间轮换时使用新值且成功回传`() {
        var pageCalls = 0
        val afterRead = "rotated-after-read"
        val afterSubmit = "rotated-after-submit"
        val fake = FakeTransport().apply {
            on("plugin.php") { request ->
                if (pageCalls++ == 0) {
                    TransportResponse(
                        Fixtures.load("mt/session_unsigned.html"),
                        mapOf("Set-Cookie" to listOf("test_2132_auth=$afterRead; Path=/; HttpOnly")),
                    )
                } else {
                    assertTrue(request.headers["Cookie"].orEmpty().contains("test_2132_auth=$afterSubmit"))
                    TransportResponse(Fixtures.load("mt/session_signed.html"))
                }
            }
            on("k_misign-sign.html") { request ->
                assertTrue(request.headers["Cookie"].orEmpty().contains("test_2132_auth=$afterRead"))
                assertFalse(request.headers["Cookie"].orEmpty().contains(cookies.getValue("test_2132_auth")))
                TransportResponse(
                    Fixtures.load("mt/ajax_success.xml"),
                    mapOf("set-cookie" to listOf("test_2132_auth=$afterSubmit; Path=/; HttpOnly")),
                )
            }
        }
        val result = client(fake).runDaily(cookies, fixtureUid) {}
        assertTrue(result.success)
        assertEquals(afterSubmit, result.refreshedCookies?.get("test_2132_auth"))
        assertEquals(cookies["test_2132_saltkey"], result.refreshedCookies?.get("test_2132_saltkey"))
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `只读探测回传轮换并删除已失效的普通 Cookie`() {
        val fake = FakeTransport().apply {
            on("plugin.php", Fixtures.load("mt/session_unsigned.html"),
                mapOf("SET-COOKIE" to listOf(
                    "test_2132_auth=rotated-auth; Path=/; HttpOnly",
                    "test_2132_notice=; Max-Age=0; Path=/",
                    "test_2132_saltkey=fresh-salt; Expires=Wed, 01 Jan 2031 00:00:00 GMT; Path=/",
                )),
            )
        }
        val result = client(fake).probeSession(cookies + ("test_2132_notice" to "outdated"))
        assertTrue(result is SessionProbeResult.Ok)
        val refreshed = (result as SessionProbeResult.Ok).refreshedCookies
        assertEquals("rotated-auth", refreshed?.get("test_2132_auth"))
        assertEquals("fresh-salt", refreshed?.get("test_2132_saltkey"))
        assertFalse(refreshed.orEmpty().containsKey("test_2132_notice"))
        assertEquals(1, fake.requests.size)
        fake.assertAllRequestsMatched()
    }
}
