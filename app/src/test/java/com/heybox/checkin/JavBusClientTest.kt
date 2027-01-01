package com.heybox.checkin

import com.heybox.checkin.core.HeyboxHttpException
import com.heybox.checkin.core.RetryingTransport
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.TransportResponse
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.PlatformRunResult
import com.heybox.checkin.core.platform.Platforms
import com.heybox.checkin.core.platform.SessionProbeResult
import com.heybox.checkin.core.platform.javbus.JavBusClient
import com.heybox.checkin.core.platform.javbus.JavBusWebProfile
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.Platform
import com.heybox.checkin.testing.FakeTransport
import com.heybox.checkin.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URLEncoder

/** 脱敏模拟页。字段来自模板和 Discuz 积分提示协议，不代表线上已经发放奖励。 */
class JavBusClientTest {
    private val cookies = mapOf("demo_auth" to "fake-session", "demo_saltkey" to "fake-salt")
    private val body = Fixtures.load("javbus/credits.html")
    private val creditUrl = "https://www.javbus.com/forum/home.php?mod=spacecp&ac=credit&op=base&mobile=no"
    private val row = "<li><em>里程: </em>21 </li>"
    private val fake = FakeTransport()
    private val diagnostics = mutableListOf<String>()
    private val client = JavBusClient(PlatformHttp(RetryingTransport(fake) { error("不应重发") }, "App WebView")) {
        diagnostics += it
    }

    private fun page(html: String = body, vararg setCookies: String) {
        fake.on(creditUrl, html, mapOf("Set-Cookie" to setCookies.toList()))
    }

    private fun run(uid: String? = "42") = client.runDaily(cookies, uid) {}

    private fun assertFailure(kind: FailureKind, result: PlatformRunResult) {
        assertFalse(result.success)
        assertEquals(kind, result.errorKind)
        assertEquals(kind == FailureKind.SESSION, result.sessionExpired)
        assertTrue(result.tasks.isEmpty() && result.rewards.isEmpty())
        assertNull(result.balance)
        assertNull(result.refreshedCookies)
        fake.assertAllRequestsMatched()
    }

    private val webProfile = """{"status":"profile","uid":"42","profileUid":"42","name":"论坛访客","rows":[["里程: ","21"],["金錢：","7"]]}"""

    @Test
    fun `已登录网页读取本人积分无需再发遭到403的独立请求`() {
        fake.on(creditUrl) { throw HeyboxHttpException(403, "private-test-body") }
        val page = JavBusWebProfile.read(creditUrl, webProfile, cookies + ("demo_creditnotice" to "old"))
        val account = page.login(1_000L)
        assertEquals("42", account.accountId)
        assertEquals("论坛访客", account.displayName)
        assertEquals(cookies, account.cookies)
        val record = requireNotNull(account.loginVisit)
        assertTrue(record.signed)
        assertEquals(1_000L, record.at)
        assertEquals(21L, record.balance)
        assertEquals(mapOf("mileage_balance" to 21L, "money_balance" to 7L), record.rewards)
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `网页已确认身份但余额缺失或冲突不妨碍添加账号也不记已访问`() {
        for (rows in listOf("[]", "[[\"里程\",\"+1\"]]", "[[\"里程\",\"21\"],[\"里程\",\"20\"]]")) {
            val json = """{"status":"profile","uid":"42","rows":$rows}"""
            val account = JavBusWebProfile.read(creditUrl, json, cookies).login(1L)
            assertEquals("42", account.accountId)
            assertNull(account.loginVisit)
        }
    }

    @Test
    fun `网页区分里程冲突与无此行并兼容浏览器解码后的空格`() {
        val issues = mutableListOf<JavBusWebProfile.BalanceIssue>()
        val conflict = """{"status":"profile","uid":"42","rows":[["里程","21"],["里程","22"]]}"""
        assertNull(JavBusWebProfile.read(creditUrl, conflict, cookies) { issues += it }.balance)
        val valid = webProfile.replace("21", "21\u00a0公里")
        assertEquals(21L, JavBusWebProfile.read(creditUrl, valid, cookies) { issues += it }.balance?.mileage)
        assertEquals(listOf(JavBusWebProfile.BalanceIssue.INVALID_OR_CONFLICTING), issues)
    }

    @Test
    fun `粘贴导入已确认身份时积分缺失只允许登录不视为当日成功`() {
        page(body.replace(row, ""))
        val account = client.authenticate(cookies)
        assertEquals("42", account.accountId)
        assertNull(account.loginVisit)
        assertFailure(FailureKind.VERIFY, run())
    }

    @Test
    fun `只接受同源个人积分页而非其他页面或相似地址`() {
        assertTrue(JavBusWebProfile.isCreditPage(creditUrl))
        assertTrue(JavBusWebProfile.isCreditPage(creditUrl.substringBefore("&mobile=")))
        for (url in listOf(
            null, "about:blank", JavBusClient.LOGIN_URL, JavBusClient.WEB,
            creditUrl.replace("www.javbus.com", "www.busdmm.bond"),
            creditUrl.replace("https:", "http:"), creditUrl.replace(".com/", ".com.test/"),
            creditUrl.replace(".com/", ".com@other.example/"), creditUrl.replace("www.", "other."),
            creditUrl.replace(".com/", ".com:8443/"), creditUrl.replace("mod=spacecp", "mod=space"),
            creditUrl.replace("/forum/", "/"), creditUrl + "&op=other", creditUrl + "&ac=credit",
        )) {
            assertThrows(JavBusClient.VisitFailure::class.java) { JavBusWebProfile.read(url, webProfile, cookies) }
        }
    }

    @Test
    fun `缺少当前变量时仅用户菜单同站资料加退出入口可确认身份`() {
        val json = """{"status":"profile","profileUid":"42","logout":true}"""
        assertEquals("42", JavBusWebProfile.read(creditUrl, json, cookies).auth.accountId)
        assertThrows(JavBusClient.VisitFailure::class.java) {
            JavBusWebProfile.read(creditUrl, json.replace("true", "false"), cookies)
        }
    }

    @Test
    fun `网页游客冲突验证页及损坏数据不能保存账号`() {
        for (json in listOf(
            null, "null", "{}", "garbage", webProfile.replace("profile\"", "verification\""),
            webProfile.replace("profile\"", "guest\""), webProfile.replaceFirst("42", "0"),
            webProfile.replaceFirst("42", "43"), webProfile.replace("42", "001"),
            webProfile.replace("42", "fake-session"), webProfile.replace("42", "9223372036854775808"),
        )) {
            assertThrows(JavBusClient.VisitFailure::class.java) { JavBusWebProfile.read(creditUrl, json, cookies) }
        }
        assertThrows(JavBusClient.VisitFailure::class.java) { JavBusWebProfile.read(creditUrl, webProfile, emptyMap()) }
    }

    @Test
    fun `登录只访问指定站点的个人积分页并返回服务端账号`() {
        page(body, "demo_auth=rotated; Path=/forum/; HttpOnly", "demo_saltkey=; Max-Age=0")
        val auth = client.authenticate(cookies)
        assertEquals("42", auth.accountId)
        assertEquals("測試 & 用戶", auth.displayName)
        assertEquals(mapOf("demo_auth" to "rotated"), auth.cookies)
        val request = fake.requests.single()
        assertEquals(creditUrl, request.url)
        assertNull(request.body)
        assertTrue(request.privateResponse)
        assertEquals("App WebView", request.headers["User-Agent"])
        assertEquals("https://www.javbus.com/forum/", request.headers["Referer"])
        assertFalse(request.headers.containsKey("X-Requested-With"))
        assertEquals("demo_auth=fake-session; demo_saltkey=fake-salt", request.headers["Cookie"])
        assertEquals("https://www.javbus.com/forum/", JavBusClient.LOGIN_URL)
    }

    @Test
    fun `登录时访问也能留下当天记录且凭据不进入历史`() {
        page(body, "demo_creditnotice=0D0D0D1D0D0D0D0D0D42", "demo_creditrule=每日登录")
        val auth = client.authenticate(cookies)
        val record = requireNotNull(auth.loginVisit)
        assertTrue(record.signed && record.executed)
        assertEquals(Platform.JAVBUS.id, record.platform)
        assertEquals("finish", record.taskStates["visit"])
        assertEquals(1L, record.rewards["mileage_add"])
        assertEquals(21L, record.balance)
        assertFalse(record.toString().contains("fake-session"))
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun `仅有金钱及里程余额不虚构当天奖励`() {
        page()
        val result = run()
        assertTrue(result.success)
        assertEquals(mapOf("visit" to "finish"), result.tasks)
        assertEquals(mapOf("mileage_balance" to 21L, "money_balance" to 7L), result.rewards)
        assertEquals(21L, result.balance)
        assertEquals("老司机论坛 今日已访问 · 里程余额 21 · 金钱余额 7", result.summary)
        assertFalse(result.signUnpaid)
        assertNull(result.refreshedCookies)
        assertEquals(1, fake.requests.size)
        assertEquals(listOf("credit_page=confirmed login_reward=false"), diagnostics)
    }

    @Test
    fun `同日两次执行重新读取本人里程和金钱不使用首次余额`() {
        val pages = listOf(
            body,
            body.replace(row, row.replace("21", "23")).replace("金錢: </em>7", "金錢: </em>11"),
        ).iterator()
        fake.on(creditUrl) { TransportResponse(pages.next()) }

        val first = run()
        val refreshed = run()

        assertEquals(21L, first.balance)
        assertEquals(7L, first.rewards["money_balance"])
        assertTrue(refreshed.success)
        assertEquals(23L, refreshed.balance)
        assertEquals(mapOf("mileage_balance" to 23L, "money_balance" to 11L), refreshed.rewards)
        assertEquals("老司机论坛 今日已访问 · 里程余额 23 · 金钱余额 11", refreshed.summary)
        assertNull(first.rewards["mileage_add"])
        assertNull(refreshed.rewards["mileage_add"])
        assertEquals(2, fake.requests.size)
        for (request in fake.requests) {
            assertEquals(creditUrl, request.url)
            assertNull(request.body)
            assertEquals("no-cache", request.headers["Cache-Control"])
        }
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `再次核对接受里程金钱减少及归零且不把余额变化当收益`() {
        val balances = listOf(21L to 7L, 4L to 2L, 0L to 0L)
        val pages = balances.map { (mileage, money) ->
            body.replace(row, row.replace("21", mileage.toString()))
                .replace("金錢: </em>7", "金錢: </em>$money")
        }.iterator()
        fake.on(creditUrl) { TransportResponse(pages.next()) }

        for ((mileage, money) in balances) {
            val result = run()
            assertTrue(result.success)
            assertEquals(mileage, result.balance)
            assertEquals(mapOf("mileage_balance" to mileage, "money_balance" to money), result.rewards)
            assertNull(result.rewards["mileage_add"])
        }
        assertEquals(balances.size, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `前次有金钱余额本次缺失或冲突时不返回旧金钱`() {
        val updated = body.replace(row, row.replace("21", "22"))
        val pages = listOf(
            body,
            updated.replace("<li><em>金錢: </em>7 </li>", ""),
            updated.replace("</ul>", "<li><em>金钱:</em>17</li></ul>"),
        ).iterator()
        fake.on(creditUrl) { TransportResponse(pages.next()) }
        assertEquals(7L, run().rewards["money_balance"])

        repeat(2) {
            val result = run()
            assertTrue(result.success)
            assertEquals(22L, result.balance)
            assertEquals(mapOf("mileage_balance" to 22L), result.rewards)
            assertFalse(result.summary.contains("金钱"))
            assertNull(result.rewards["mileage_add"])
        }
        assertEquals(3, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `首次核对成功后再次返回其他UID仍拒绝其余额与凭据`() {
        val pages = listOf(
            TransportResponse(body),
            TransportResponse(
                body.replace("discuz_uid = '42'", "discuz_uid = '98'")
                    .replace(row, row.replace("21", "999")),
                mapOf("Set-Cookie" to listOf("demo_auth=other-account; Path=/forum/")),
            ),
        ).iterator()
        fake.on(creditUrl) { pages.next() }
        assertTrue(run().success)

        assertFailure(FailureKind.VERIFY, run())
        assertEquals(2, fake.requests.size)
    }

    @Test
    fun `主站我的里程同时列出余额和同值总里程只确认一次访问`() {
        page(Fixtures.load("javbus/mileage.html"))
        val result = run()
        assertTrue(result.success)
        assertEquals(21L, result.balance)
        assertEquals(mapOf("mileage_balance" to 21L, "money_balance" to 7L), result.rewards)
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun `说明行不能单独代替余额或覆盖冲突和异常说明`() {
        val overview = Fixtures.load("javbus/mileage.html")
        val candidates = listOf(
            overview.replace(row, ""),
            overview.replace(row, "<li hidden><em>里程: </em>21 </li>"),
            overview.replace(row, row.replace("21", "23")),
            overview.replace("總里程=里程", "總里程=里程+金錢"),
            overview.replace("總里程=里程", "每日登入 +1"),
            overview.replace("21 <span", "+21 <span"),
        ).iterator()
        fake.on(creditUrl) { TransportResponse(candidates.next()) }
        while (candidates.hasNext()) assertFailure(FailureKind.VERIFY, run())
    }

    @Test
    fun `简体余额支持零值千位分隔和单位`() {
        page(body.replace("金錢: </em>7", "金钱：</em><b>1,200</b>元").replace("21 </li>", "0&nbsp;點</li>"))
        val result = run()
        assertTrue(result.success)
        assertEquals(0L, result.balance)
        assertEquals(1_200L, result.rewards["money_balance"])
    }

    @Test
    fun `账户积分行允许图标和兑换链接但忽略菜单数字`() {
        val accountRow = """<li class="xi1 cl"><em><img src="icon.png"><b>里程</b>: </em>21 公里 &nbsp; <a class="xi2">兌換&raquo;</a></li>"""
        val menu = "<ul><li><em>里程:</em>999</li></ul>"
        page(menu + body.replace(row, accountRow))
        assertEquals(21L, run().balance)
    }

    @Test
    fun `自定义积分模板只接受个人主栏同一列表里的余额`() {
        val list = "<ul class='mtm cl'><li><em>金錢：</em>7</li><li><span><em>里程:</em>21</span></li></ul>"
        val own = "<div id='ct'><div class='mn'>$list</div></div>"
        val page = body.substringBefore("<ul") + own + "</body></html>"
        val candidates = listOf(
            page,
            page.replace(own, list),
            page.replace("class='mn'", "class='aside'"),
            page.replace("mtm cl", "menu"),
            page.replace("</li><li>", "</li></ul><ul><li>"),
            page.replace("<li><em>金錢", "<li hidden><em>金錢"),
            page.replace(list, "<div class='help'>$list</div>"),
            page.replace(list, "<nav>$list</nav>"),
            page.replace(list, list + list.replace("21", "22")),
        ).iterator()
        fake.on(creditUrl) { TransportResponse(candidates.next()) }
        assertEquals(mapOf("mileage_balance" to 21L, "money_balance" to 7L), run().rewards)
        while (candidates.hasNext()) assertFailure(FailureKind.VERIFY, run())
    }

    @Test
    fun `只有菜单没有个人积分概况不能确认访问`() {
        page(body.replace("creditl mtm bbda cl", "menu"))
        assertFailure(FailureKind.VERIFY, run())
    }

    @Test
    fun `仅里程是必需项金钱冲突则不展示`() {
        page(body.replace(row, "$row<li><em>金钱：</em>17</li>"))
        val result = run()
        assertTrue(result.success)
        assertNull(result.rewards["money_balance"])
        assertFalse(result.summary.contains("金钱"))
    }

    @Test
    fun `本次明确的每日登录变动按当前账号的里程槽位读取并保留新会话`() {
        val rule = URLEncoder.encode("每天登錄", "UTF-8")
        page(body, "demo_creditnotice=0D50D0D1D0D0D0D0D0D42; Path=/forum/", "demo_creditrule=$rule",
            "demo_creditbase=0D7D0D20D0D0D0D0D0", "demo_auth=new-login; Path=/forum/")
        val result = run()
        assertTrue(result.success)
        assertEquals(1L, result.rewards["mileage_add"])
        assertEquals(21L, result.balance)
        assertTrue(result.summary.contains("里程 +1 · 里程余额 21"))
        assertEquals(cookies + ("demo_auth" to "new-login"), result.refreshedCookies)
        assertEquals(listOf("credit_page=confirmed login_reward=true"), diagnostics)
    }

    @Test
    fun `上次登录留下的变动不再发送也不计入今日`() {
        page()
        val old = mapOf("demo_creditnotice" to "0D0D0D1D0D0D0D0D0D42", "demo_creditrule" to "每日登录",
            "demo_creditbase" to "0D7D0D20D0D0D0D0D0")
        val result = client.runDaily(cookies + old, "42") {}
        assertFalse(fake.requests.single().headers.getValue("Cookie").contains("credit"))
        assertEquals(cookies, result.refreshedCookies)
        assertNull(result.rewards["mileage_add"])
    }

    @Test
    fun `非登录奖励其他账号多规则及损坏提示不得作为每日收益`() {
        val notice = "demo_creditnotice=0D0D0D1D0D0D0D0D0D42"
        val rule = "demo_creditrule=每天登录"
        val variants = listOf(
            listOf(notice), listOf(rule), listOf(notice, "demo_creditrule=发帖"),
            listOf(notice, "demo_creditrule=每天登录%09回帖"), listOf(notice, "demo_creditrule=%xx"),
            listOf(notice, "other_creditrule=每天登录"), listOf(notice.dropLast(2) + "43", rule),
            listOf(notice.replace("D1D", "D-1D"), rule), listOf(notice.replace("D1D", "D0D"), rule),
            listOf(notice, notice.replace("demo_", "other_"), rule),
        ).iterator()
        fake.on(creditUrl) {
            TransportResponse(body, mapOf("set-cookie" to variants.next()))
        }
        while (variants.hasNext()) {
            val result = run()
            assertTrue(result.success)
            assertFalse(result.summary.contains("+"))
            assertNull(result.rewards["mileage_add"])
        }
    }

    @Test
    fun `积分项目映射冲突不猜测里程位置`() {
        page(body.replace("1|金錢|", "1|里程|"), "demo_creditnotice=0D0D0D1D0D0D0D0D0D42", "demo_creditrule=每日登录")
        assertNull(run().rewards["mileage_add"])
    }

    @Test
    fun `账号缺失或凭据不足禁止访问`() {
        assertFailure(FailureKind.VERIFY, run(null))
        assertFailure(FailureKind.SESSION, client.runDaily(mapOf("demo_saltkey" to "x"), "42") {})
        assertFailure(FailureKind.SESSION, client.runDaily(mapOf("demo_auth" to " "), "42") {})
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `错误账号的积分和更新凭据不写入`() {
        page(body, "demo_auth=rotated")
        assertFailure(FailureKind.VERIFY, run("98"))
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun `游客页标记过期且不能作为登录身份`() {
        page(body.replace("'42'", "'0'"))
        assertFailure(FailureKind.SESSION, run())
        assertEquals(FailureKind.SESSION, assertThrows(JavBusClient.VisitFailure::class.java) {
            client.authenticate(cookies)
        }.kind)
    }

    @Test
    fun `服务端明确清除了登录会话`() {
        page(body, "demo_auth=deleted; Max-Age=0")
        assertFailure(FailureKind.SESSION, run())
    }

    @Test
    fun `登录表单不能被当作已完成`() {
        page("<title>登錄 - 老司機論壇</title><form>用戶名</form>")
        assertFailure(FailureKind.SESSION, run())
    }

    @Test
    fun `缺失冲突或无法执行的身份脚本不能通过`() {
        val candidates = listOf(
            body.replace("discuz_uid", "other"), body + "<script>discuz_uid=44;</script>",
            body.replace("text/javascript", "text/plain"), body.replace("<script ", "<script src='other.js' "),
            body.replace("var STYLEID", "if(false) var STYLEID"),
        ).iterator()
        fake.on(creditUrl) { TransportResponse(candidates.next()) }
        while (candidates.hasNext()) assertFailure(FailureKind.VERIFY, run())
    }

    @Test
    fun `未知和冲突余额不能当作签到成功`() {
        val candidates = listOf("", "$row<li><em>里程:</em>22</li>", "里程 +1", "<li>里程: 44</li>",
            "<li><em>里程:</em>22", "<li><em>里程:</em>12,34</li>", "<li><em>里程:</em>+1</li>",
            "<li><em>里程:</em>99999999999999999999</li>", "<li><em>里程:</em>20.2</li>").iterator()
        fake.on(creditUrl) { TransportResponse(body.replace(row, candidates.next())) }
        while (candidates.hasNext()) assertFailure(FailureKind.VERIFY, run())
    }

    @Test
    fun `隐藏帮助和模板的余额不会作为个人里程`() {
        val candidates = listOf(row.replace("<li>", "<li hidden>"), row.replace("<li>", "<li style='display: none'>"),
            "<div aria-hidden=true>$row</div>", "<aside>$row</aside>", "<pre>$row</pre>",
            "<template>$row</template>", "<script>$row</script>", "<!--$row-->",
            "<div class='help'><div>$row</div></div>").iterator()
        fake.on(creditUrl) { TransportResponse(body.replace(row, candidates.next())) }
        while (candidates.hasNext()) assertFailure(FailureKind.VERIFY, run())
    }

    @Test
    fun `主站年龄确认页不标记为掉线或访问成功`() {
        page("<title>Age Verification JavBus</title><script>discuz_uid=0;</script>")
        assertFailure(FailureKind.CAPTCHA, run())
    }

    @Test
    fun `验证页优先于访客状态且明确提示用户`() {
        page("<title>Just a moment...</title><script>discuz_uid=0;</script>")
        assertFailure(FailureKind.CAPTCHA, run())
        val failure = assertThrows(JavBusClient.VisitFailure::class.java) { client.authenticate(cookies) }
        assertTrue(failure.hint.contains("访问验证"))
    }

    @Test
    fun `HTTP错误不透出正文且避免把验证或跳转当成过期`() {
        val statuses = mapOf(302 to FailureKind.VERIFY, 401 to FailureKind.SESSION, 403 to FailureKind.CAPTCHA,
            404 to FailureKind.OTHER, 429 to FailureKind.RATE_LIMIT, 503 to FailureKind.SERVER)
        val queue = statuses.keys.iterator()
        fake.on(creditUrl) { throw HeyboxHttpException(queue.next(), "private-test-body") }
        for (kind in statuses.values) {
            val result = run()
            assertFailure(kind, result)
            assertFalse(result.summary.contains("private-test-body"))
        }
        assertEquals(statuses.size, fake.requests.size)
        assertFalse(diagnostics.any { it.contains("private-test-body") })
    }

    @Test
    fun `网络中断不快速重发积分访问`() {
        fake.fail(creditUrl, IOException("private-test-body"))
        val result = run()
        assertFailure(FailureKind.NETWORK, result)
        assertFalse(result.summary.contains("private-test-body"))
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun `超时由执行预算统一处理`() {
        val timeout = RunTimeoutException("visit", 1_100, 1_000)
        fake.fail(creditUrl, timeout)
        assertSame(timeout, assertThrows(RunTimeoutException::class.java) { run() })
    }

    @Test
    fun `已登录账号自检不访问论坛`() {
        val probe = Platforms.probeSessionWith(PlatformHttp(fake), Platform.JAVBUS, cookies)
        assertSame(SessionProbeResult.Unsupported, probe)
        assertTrue(fake.requests.isEmpty())
    }
}
