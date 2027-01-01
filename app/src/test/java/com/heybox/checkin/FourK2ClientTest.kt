package com.heybox.checkin

import com.heybox.checkin.core.HeyboxHttpException
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.TransportResponse
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.fourk2.FourK2Client
import com.heybox.checkin.core.platform.fourk2.FourK2Credits
import com.heybox.checkin.core.platform.fourk2.FourK2Credits.Status
import com.heybox.checkin.core.platform.fourk2.confirmedFourK2Login
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.Platform
import com.heybox.checkin.testing.FakeTransport
import com.heybox.checkin.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

/** 由可见积分页重建的合成记录；日期随测试固定，金额和账号均为示例。 */
class FourK2ClientTest {
    private val day = LocalDate.of(2026, 12, 31)
    private val now = day.atTime(11, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val cookies = mapOf("demo_auth" to "test-only")
    private val overview = Fixtures.load("fourk2/credits.html")
    private val system = Fixtures.load("fourk2/system.html")
    private val earlier = overview.replace("2026-12-31 08:01", "2026-12-29 08:01")
    private val login = overview.lineSequence().single { it.contains("08:01") }
    private val fake = FakeTransport()
    private val messages = mutableListOf<String>()
    private val client = FourK2Client(PlatformHttp(fake)) { messages += it }
    private fun run(uid: String? = "42") = client.runDaily(cookies, uid, now)

    @Test
    fun 登录当日已有奖励只读一次并保存同日记录() {
        fake.on(FourK2Client.OVERVIEW, overview)
        val auth = client.authenticate(cookies, now)
        assertEquals("42", auth.accountId)
        val record = requireNotNull(auth.loginVisit)
        assertTrue(record.confirmedFourK2Login)
        assertEquals(Platform.FOURK2.id, record.platform)
        assertEquals(now, record.at)
        assertEquals(65L, record.balance)
        assertEquals(mapOf("money_add" to 1L, "money_balance" to 65L), record.rewards)
        assertEquals(1L, record.withAnotherRun(record).rewards["money_add"])
        assertFalse(record.copy(rewards = emptyMap()).confirmedFourK2Login)
        assertFalse(record.copy(platform = "mt").confirmedFourK2Login)
        val request = fake.requests.single()
        assertEquals("https://4k2.me/home.php?mod=spacecp&ac=credit&op=base&mobile=no", request.url)
        assertNull(request.body)
        assertTrue(request.privateResponse)
        assertFalse(request.headers.containsKey("X-Requested-With"))
        assertTrue(messages.none { "test-only" in it || "42" in it || "65" in it || "每天登录" in it })
    }

    @Test
    fun 近期积分记录被挤出且补查无余额时沿用本轮概况余额() {
        fake.on(FourK2Client.OVERVIEW, earlier, mapOf("Set-Cookie" to listOf("demo_auth=fresh; Path=/")))
        fake.on(FourK2Client.SYSTEM_LOG, system, mapOf("Set-Cookie" to listOf("demo_visit=1")))
        val result = run()
        assertTrue(result.success)
        assertEquals(65L, result.balance)
        assertEquals(1L, result.rewards["money_add"])
        assertEquals("finish", result.tasks["daylogin"])
        assertEquals("fresh", result.refreshedCookies?.get("demo_auth"))
        assertEquals("1", result.refreshedCookies?.get("demo_visit"))
        assertEquals(2, fake.requests.size)
        assertTrue(fake.requests.all { it.body == null && it.privateResponse })
        assertEquals("demo_auth=fresh", fake.requests.last().headers["Cookie"])
        assertEquals("https://4k2.me/home.php?mod=spacecp&ac=credit&op=log&suboperation=creditrulelog&mobile=no", fake.requests.last().url)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun 同日再次执行重新读取余额包括下降和归零() {
        val amounts = listOf(65L, 66L, 64L, 0L)
        val pages = amounts.map { overview.replace(">65 ", ">$it ") }.iterator()
        fake.on(FourK2Client.OVERVIEW) { TransportResponse(pages.next()) }
        for (amount in amounts) {
            val result = run()
            assertTrue(result.success)
            assertEquals(amount, result.balance)
            assertEquals(mapOf("money_add" to 1L, "money_balance" to amount), result.rewards)
        }
        assertEquals(amounts.size, fake.requests.size)
        assertTrue(fake.requests.all { it.body == null && it.headers["Cache-Control"] == "no-cache" })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun 补查有更新余额时采用后读数值包括下降和归零() {
        fake.on(FourK2Client.OVERVIEW, earlier)
        val amounts = listOf(66L, 64L, 0L)
        val pages = amounts.map { amount ->
            system.replace("<div class=\"mn\">", "<div class=\"mn\"><ul class='creditl'><li><em>金钱:</em>$amount</li></ul>")
        }.iterator()
        fake.on(FourK2Client.SYSTEM_LOG) { TransportResponse(pages.next()) }
        for (amount in amounts) {
            val result = run()
            assertTrue(result.success)
            assertEquals(amount, result.balance)
            assertEquals(amount, result.rewards["money_balance"])
            assertEquals(1L, result.rewards["money_add"])
        }
        assertEquals(amounts.size * 2, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun 跨日读取新记录即使余额未变也独立确认每天登录奖励() {
        val pages = listOf(overview, overview.replace("2026-12-31", "2027-01-01")).iterator()
        fake.on(FourK2Client.OVERVIEW) { TransportResponse(pages.next()) }
        val first = run()
        val next = day.plusDays(1).atTime(11, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val second = client.runDaily(cookies, "42", next)
        assertTrue(first.success)
        assertTrue(second.success)
        assertEquals(65L, second.balance)
        assertEquals(1L, second.rewards["money_add"])
        assertEquals(2, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun 跨日余额增加但没有当天登录记录仍不确认奖励() {
        val pages = listOf(overview, overview.replace(">65 ", ">66 ")).iterator()
        fake.on(FourK2Client.OVERVIEW) { TransportResponse(pages.next()) }
        fake.on(FourK2Client.SYSTEM_LOG, system)
        assertTrue(run().success)
        val next = day.plusDays(1).atTime(11, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val result = client.runDaily(cookies, "42", next)
        assertFalse(result.success)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertTrue(result.rewards.isEmpty())
        assertNull(result.balance)
        assertEquals(3, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun 新页面缺失余额时不复用客户端上次读到的值() {
        val missing = overview.replace("<li class=\"xi1 cl\"><em>金钱: </em>65 &nbsp;</li>", "")
        val pages = listOf(overview, missing).iterator()
        fake.on(FourK2Client.OVERVIEW) { TransportResponse(pages.next()) }
        assertEquals(65L, run().balance)
        val result = run()
        assertTrue(result.success)
        assertNull(result.balance)
        assertEquals(mapOf("money_add" to 1L), result.rewards)
        assertEquals(2, fake.requests.size)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun 昨天已签仍可登录但今天不能记成功() {
        fake.on(FourK2Client.OVERVIEW, earlier)
        fake.on(FourK2Client.SYSTEM_LOG, system.replace("2026-12-31 08:01", "2026-12-30 08:01"))
        assertNull(client.authenticate(cookies, now).loginVisit)
        val result = run()
        assertFalse(result.success)
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertTrue(result.rewards.isEmpty())
        assertFalse(result.sessionExpired)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun 新年零点后不能重复用上年的记录() {
        fake.on(FourK2Client.OVERVIEW, overview)
        fake.on(FourK2Client.SYSTEM_LOG, system)
        val next = day.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertFalse(client.runDaily(cookies, "42", next).success)
        assertTrue(client.runDaily(cookies, "42", next - 1L).success)
    }

    @Test
    fun 隐藏行示例脚本和菜单不是个人奖励() {
        for (wrap in listOf(
            "<div hidden>" to "</div>", "<template>" to "</template>", "<script>" to "</script>",
            "<blockquote>" to "</blockquote>", "<div class='example'>" to "</div>",
            "<div style='display: none !important'>" to "</div>", "<!--" to "-->",
        )) {
            val page = overview.replace(login, wrap.first + login + wrap.second)
            assertEquals(wrap.first, Status.MISSING, FourK2Credits.read(page, day).status)
        }
        assertEquals(Status.MISSING, FourK2Credits.read(overview.replace("class=\"mn\"", "class='menu'"), day).status)
    }

    @Test
    fun 回复奖励金钱不等于登录而规则说明和错位列不算记录() {
        for (page in listOf(
            overview.replace("每天登录", "发表回复"),
            overview.replace("变更时间", "生效时间"),
            overview.replace("2026-12-31 08:01", "2026-12-31 28:01"),
            overview.replace("2026-12-31 08:01", "2026-12-31 08:01补签"),
            overview.replace("每天登录", "示例：每天登录"),
            overview.replace("</table>", ""),
            overview.replace("class=\"dt mtm\"", "class='help'"),
        )) assertEquals(Status.MISSING, FourK2Credits.read(page, day).status)
    }

    @Test
    fun 重复交易或金额冲突不以备用页面覆盖() {
        for (page in listOf(
            overview.replace(login, login + login), overview.replace("+1</span>", "+2</span>"),
            overview.replace("金钱 <span", "贡献 <span"), overview.replace(">积分规则</a>", ">积分转账</a>"),
        )) assertEquals(Status.CONFLICT, FourK2Credits.read(page, day).status)
        fake.on(FourK2Client.OVERVIEW, overview.replace(login, login + login))
        assertEquals(FailureKind.VERIFY, run().errorKind)
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun 系统奖励必须是同一行且当日仅一次金钱一() {
        for (page in listOf(
            system.replace("周期次数", "奖励次数"), system.replace("每天登录", "设置头像"),
            system.replace("63</td><td>1", "63</td><td>2"),
            system.replace("1</td><td>0</td><td>2026-12-31 08:01", "0</td><td>1</td><td>2026-12-31 08:01"),
            system.replace("2026-12-31 08:01", "2026-12-30 08:01"),
        )) assertFalse(FourK2Credits.read(page, day, systemLog = true).status == Status.CONFIRMED)
    }

    @Test
    fun 余额冲突不猜数且不影响明确的当日奖励() {
        fake.on(FourK2Client.OVERVIEW, overview.replace("</ul>", "<li><em>金钱:</em>50</li></ul>"))
        val result = run()
        assertTrue(result.success)
        assertNull(result.balance)
        assertEquals(mapOf("money_add" to 1L), result.rewards)
    }

    @Test
    fun 全角冒号实体零余额和千位分隔() {
        val body = overview.replace("金钱: </em>65", "金钱：</em>0&#160;").replace("金钱 <span", "金钱&nbsp;<span")
        assertEquals(FourK2Credits.Overview(Status.CONFIRMED, 0L), FourK2Credits.read(body, day))
        assertEquals(1200L, FourK2Credits.read(overview.replace(">65 ", ">1,200 "), day).money)
    }

    @Test
    fun 没有原账号或凭据不发请求() {
        assertEquals(FailureKind.VERIFY, run(null).errorKind)
        assertTrue(client.runDaily(emptyMap(), "42", now).sessionExpired)
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun 首次页面账号不一致不写入刷新或奖励() {
        fake.on(FourK2Client.OVERVIEW, overview, mapOf("Set-Cookie" to listOf("demo_auth=other")))
        val result = run("100")
        assertEquals(FailureKind.VERIFY, result.errorKind)
        assertNull(result.refreshedCookies)
        assertTrue(result.rewards.isEmpty())
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun 补查换号时登录和定时执行都拒绝() {
        fake.on(FourK2Client.OVERVIEW, earlier)
        fake.on(FourK2Client.SYSTEM_LOG, system.replace("'42'", "'99'"))
        assertEquals(FailureKind.VERIFY, run().errorKind)
        assertThrows(FourK2Client.VisitFailure::class.java) { client.authenticate(cookies, now) }
    }

    @Test
    fun 仅有认证标记没有可确认的账号不能登录() {
        fake.on(FourK2Client.OVERVIEW, overview.replace("discuz_uid", "other_uid"))
        assertEquals(FailureKind.VERIFY, run().errorKind)
        assertThrows(FourK2Client.VisitFailure::class.java) { client.authenticate(cookies, now) }
        fake.assertAllRequestsMatched()
    }

    @Test
    fun 游客和会话被撤销正确标过期() {
        fake.on(FourK2Client.OVERVIEW, overview.replace("'42'", "'0'"))
        assertTrue(run().sessionExpired)
        val revoked = FakeTransport().apply {
            on(FourK2Client.OVERVIEW, overview, mapOf("Set-Cookie" to listOf("demo_auth=deleted; Max-Age=0")))
        }
        assertTrue(FourK2Client(PlatformHttp(revoked)).runDaily(cookies, "42", now).sessionExpired)
    }

    @Test
    fun 人机验证页不能记为登录成功() {
        fake.on(FourK2Client.OVERVIEW, "<title>Just a moment...</title>" + overview)
        assertEquals(FailureKind.CAPTCHA, run().errorKind)
        assertFalse(run().sessionExpired)
    }

    @Test
    fun 补查断网仍允许保存已核对账号但不生成当日记录() {
        fake.on(FourK2Client.OVERVIEW, earlier)
        fake.fail(FourK2Client.SYSTEM_LOG, IOException("offline"))
        val auth = client.authenticate(cookies, now)
        assertEquals("42", auth.accountId)
        assertNull(auth.loginVisit)
        assertEquals(FailureKind.NETWORK, run().errorKind)
    }

    @Test
    fun 状态码区分失效和验证且错误不含原文() {
        for ((code, kind) in mapOf(302 to FailureKind.VERIFY, 401 to FailureKind.SESSION, 403 to FailureKind.CAPTCHA,
            429 to FailureKind.RATE_LIMIT, 503 to FailureKind.SERVER, 404 to FailureKind.OTHER)) {
            val http = FakeTransport().apply { fail(FourK2Client.OVERVIEW, HeyboxHttpException(code, "demo-private")) }
            val result = FourK2Client(PlatformHttp(http)).runDaily(cookies, "42", now)
            assertEquals(kind, result.errorKind)
            assertEquals(code == 401, result.sessionExpired)
            assertFalse(result.summary.contains("demo-private"))
            assertEquals(1, http.requests.size)
        }
    }

    @Test
    fun 保留调度器的超时信号() {
        fake.fail(FourK2Client.OVERVIEW, RunTimeoutException("4k2", 61L, 60L))
        assertThrows(RunTimeoutException::class.java) { run() }
    }
}
