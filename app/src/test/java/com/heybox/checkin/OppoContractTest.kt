package com.heybox.checkin

import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.SessionProbeResult
import com.heybox.checkin.core.platform.oppo.OppoClient
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.PlatformOptions
import com.heybox.checkin.testing.FakeTransport
import com.heybox.checkin.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * OPPO 商城契约：登录态三态、活动发现、DSL 解析与签到/累计奖的分界。
 *
 * 响应形状按 2026-12-28 公开实现（AutoOPPO / QL_TimingScript / rh-docs）整理，
 * 全部是测试假值，**尚未用真实账号复核**；平台改版时先改夹具再改客户端。
 */
class OppoContractTest {

    private val cookies = mapOf("sessionid" to "S-1", "oppo_user" to "U-1")

    private fun client(fake: FakeTransport) = OppoClient(PlatformHttp(fake))

    /** 走完「登录校验 → 活动发现 → 活动页」的前三段，之后各自接签到分支。 */
    private fun happyTransport(): FakeTransport = FakeTransport().apply {
        on("marketing/task/isLogin", Fixtures.load("oppo/is_login_ok.json"))
        on("configs/web/advert/300003", Fixtures.load("oppo/advert.json"))
        on("bp/b371ce270f7509f0", Fixtures.load("oppo/activity_page.html"))
        on("cumulativeSignIn/signIn", Fixtures.load("oppo/sign_in_ok.json"))
        on("cumulativeSignIn/getSignInDetail", Fixtures.load("oppo/sign_detail_miss.json"))
        on("users/web/member/infoDetail", Fixtures.load("oppo/member_info_ok.json"))
    }

    @Test
    fun `签到成功带回积分与累计天数`() {
        val fake = happyTransport()

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals("OPPO商城 签到成功 · +5 积分 · 累计 12 天 · 积分余额 268", result.summary)
        assertEquals(1L, result.rewards["signed"])
        assertEquals(5L, result.rewards["points"])
        assertEquals(12L, result.rewards["days"])
        assertEquals(268L, result.balance)
        assertEquals("finish", result.tasks["checkin"])
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `签到请求带渠道 Cookie 与活动 id`() {
        val fake = happyTransport()

        client(fake).runDaily(cookies, PlatformOptions()) {}

        val sign = fake.requests.first { it.url.contains("cumulativeSignIn/signIn") }
        assertTrue(sign.url.contains("hd.opposhop.cn"))
        assertEquals("application/json", sign.headers["Content-Type"])
        assertTrue(sign.body!!.contains("\"activityId\":\"ACT-PUTONG\""))
        assertTrue(sign.headers["Cookie"].orEmpty().contains("source_type=504"))
        assertTrue(sign.headers["Cookie"].orEmpty().contains("s_channel=h5_m"))
        assertEquals("https://hd.opposhop.cn", sign.headers["Origin"])
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `已签到文案不算失败`() {
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_ok.json"))
            on("configs/web/advert/300003", Fixtures.load("oppo/advert.json"))
            on("bp/b371ce270f7509f0", Fixtures.load("oppo/activity_page.html"))
            on("cumulativeSignIn/signIn", Fixtures.load("oppo/sign_in_already.json"))
            on("cumulativeSignIn/getSignInDetail", Fixtures.load("oppo/sign_detail_miss.json"))
            on("users/web/member/infoDetail", Fixtures.load("oppo/member_info_ok.json"))
        }

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertTrue(result.success)
        assertTrue(result.summary.startsWith("OPPO商城 今日已签到"))
        assertEquals(null, result.rewards["points"])
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `三个签到候选依次尝试 取第一个成功的`() {
        var signCalls = 0
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_ok.json"))
            on("configs/web/advert/300003", Fixtures.load("oppo/advert.json"))
            on("bp/b371ce270f7509f0", Fixtures.load("oppo/activity_page.html"))
            on("cumulativeSignIn/signIn") {
                signCalls++
                if (signCalls == 1) {
                    // 普卡活动 id 对这个账号不成立：业务错误，继续试下一个
                    com.heybox.checkin.core.TransportResponse("""{"code":400,"message":"活动不存在"}""")
                } else {
                    com.heybox.checkin.core.TransportResponse(Fixtures.load("oppo/sign_in_ok.json"))
                }
            }
            on("cumulativeSignIn/getSignInDetail", Fixtures.load("oppo/sign_detail_miss.json"))
            on("users/web/member/infoDetail", Fixtures.load("oppo/member_info_ok.json"))
        }

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals(2, signCalls)
        val bodies = fake.requests.filter { it.url.contains("cumulativeSignIn/signIn") }.map { it.body }
        assertTrue(bodies[0]!!.contains("ACT-PUTONG"))
        assertTrue(bodies[1]!!.contains("ACT-YINKA"))
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `累计签到到档位时领取奖励`() {
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_ok.json"))
            on("configs/web/advert/300003", Fixtures.load("oppo/advert.json"))
            on("bp/b371ce270f7509f0", Fixtures.load("oppo/activity_page.html"))
            on("cumulativeSignIn/signIn", Fixtures.load("oppo/sign_in_ok.json"))
            on("cumulativeSignIn/getSignInDetail", Fixtures.load("oppo/sign_detail_hit.json"))
            on("cumulativeSignIn/drawCumulativeAward", Fixtures.load("oppo/draw_award_ok.json"))
            on("users/web/member/infoDetail", Fixtures.load("oppo/member_info_ok.json"))
        }

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertTrue(result.success)
        assertTrue(result.summary.contains("领取 包邮券"))
        val draw = fake.requests.first { it.url.contains("drawCumulativeAward") }
        assertTrue(draw.body!!.contains("\"awardId\":\"AWARD-7\""))
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `活动发现失败时回退固定活动页`() {
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_ok.json"))
            fail("configs/web/advert/300003", IOException("blocked"))
            on("bp/b371ce270f7509f0", Fixtures.load("oppo/activity_page.html"))
            on("cumulativeSignIn/signIn", Fixtures.load("oppo/sign_in_ok.json"))
            on("cumulativeSignIn/getSignInDetail", Fixtures.load("oppo/sign_detail_miss.json"))
            on("users/web/member/infoDetail", Fixtures.load("oppo/member_info_ok.json"))
        }

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertTrue(result.success)
        val page = fake.requests.first { it.url.contains("bp/b371ce270f7509f0") }
        assertEquals(OppoClient.ACTIVITY_FALLBACK, page.url)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `没有 DSL 判为活动已结束`() {
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_ok.json"))
            on("configs/web/advert/300003", Fixtures.load("oppo/advert.json"))
            on("bp/b371ce270f7509f0", Fixtures.load("oppo/activity_page_no_dsl.html"))
        }

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertFalse(result.success)
        assertFalse(result.sessionExpired)
        assertTrue(result.error!!.contains("活动"))
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `未登录判为掉登录`() {
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_unauth.json"))
        }

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertFalse(result.success)
        assertTrue(result.sessionExpired)
        assertEquals(FailureKind.SESSION, result.errorKind)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `断网不算掉登录`() {
        val fake = FakeTransport().apply {
            fail("marketing/task/isLogin", IOException("timeout"))
        }

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertFalse(result.success)
        assertFalse(result.sessionExpired)
        assertEquals(FailureKind.NETWORK, result.errorKind)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `没有凭据直接判过期不发请求`() {
        val fake = FakeTransport()

        val result = client(fake).runDaily(emptyMap(), PlatformOptions()) {}

        assertFalse(result.success)
        assertTrue(result.sessionExpired)
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `余额读不到不影响签到成功`() {
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_ok.json"))
            on("configs/web/advert/300003", Fixtures.load("oppo/advert.json"))
            on("bp/b371ce270f7509f0", Fixtures.load("oppo/activity_page.html"))
            on("cumulativeSignIn/signIn", Fixtures.load("oppo/sign_in_ok.json"))
            on("cumulativeSignIn/getSignInDetail", Fixtures.load("oppo/sign_detail_miss.json"))
            fail("users/web/member/infoDetail", IOException("blocked"))
        }

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertTrue(result.success)
        assertNull(result.balance)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `profile 解析会员名与账号 id`() {
        val fake = FakeTransport().apply {
            on("users/web/member/check", Fixtures.load("oppo/member_check_ok.json"))
        }

        val profile = client(fake).profile(cookies)

        assertEquals("1234567890", profile?.uid)
        assertEquals("测试用户", profile?.name)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `profile 未登录返回 null`() {
        val fake = FakeTransport().apply {
            on("users/web/member/check", """{"code":403,"errorMessage":"authenticate fail"}""")
        }

        assertNull(client(fake).profile(cookies))
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `probeSession 登录有效`() {
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_ok.json"))
        }

        assertTrue(client(fake).probeSession(cookies) is SessionProbeResult.Ok)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `probeSession 未登录判过期`() {
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_unauth.json"))
        }

        assertTrue(client(fake).probeSession(cookies) is SessionProbeResult.Expired)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `probeSession 断网不算过期`() {
        val fake = FakeTransport().apply {
            fail("marketing/task/isLogin", IOException("no network"))
        }

        val result = client(fake).probeSession(cookies)

        assertTrue(result is SessionProbeResult.Unavailable)
        assertEquals(FailureKind.NETWORK, (result as SessionProbeResult.Unavailable).kind)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `单个签到组件也能解析`() {
        val fake = FakeTransport().apply {
            on("marketing/task/isLogin", Fixtures.load("oppo/is_login_ok.json"))
            on("configs/web/advert/300003", Fixtures.load("oppo/advert.json"))
            on("bp/b371ce270f7509f0", Fixtures.load("oppo/activity_page_single.html"))
            on("cumulativeSignIn/signIn", Fixtures.load("oppo/sign_in_ok.json"))
            on("cumulativeSignIn/getSignInDetail", Fixtures.load("oppo/sign_detail_miss.json"))
            on("users/web/member/infoDetail", Fixtures.load("oppo/member_info_ok.json"))
        }

        val result = client(fake).runDaily(cookies, PlatformOptions()) {}

        assertTrue(result.success)
        val sign = fake.requests.first { it.url.contains("cumulativeSignIn/signIn") }
        assertTrue(sign.body!!.contains("ACT-ONLY"))
        fake.assertAllRequestsMatched()
    }
}
