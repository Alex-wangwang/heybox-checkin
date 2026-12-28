package com.heybox.checkin

import com.heybox.checkin.core.HeyboxHttpException
import com.heybox.checkin.core.TransportResponse
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.SessionProbeResult
import com.heybox.checkin.core.platform.baidupan.BaiduPanClient
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.PlatformOptions
import com.heybox.checkin.data.toJsonObject
import com.heybox.checkin.testing.FakeTransport
import com.heybox.checkin.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 百度网盘契约：成长值签到、每日答题、PC 积分签到、掉登录与探测。
 *
 * 夹具按 Sitoi/dailycheckin、xvkong233/qlscript 的公开响应形状构造；
 * BDUSS、昵称、积分数值都是测试值，真实响应要等真机验证后再补。
 */
class BaiduPanContractTest {

    private fun cookies(): Map<String, String> = mapOf(
        "BDUSS" to "test-bduss",
        "STOKEN" to "test-stoken",
    )

    private fun client(fake: FakeTransport) = BaiduPanClient(PlatformHttp(fake))

    private fun FakeTransport.pcRoutes(): FakeTransport {
        var calls = 0
        on("pc/signinlist") {
            calls++
            TransportResponse(
                if (calls == 1) Fixtures.load("baidupan/pc_status_unsigned.json")
                else Fixtures.load("baidupan/pc_status_signed.json"),
            )
        }
        on("pc/signin", Fixtures.load("baidupan/pc_sign_ok.json"))
        return this
    }

    @Test
    fun `签到答题积分全成功`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/growth_status_unsigned.json"))
            on("method=signin", Fixtures.load("baidupan/growth_sign_ok.json"))
            on("getdailyquestion", Fixtures.load("baidupan/question_ok.json"))
            on("answerquestion", Fixtures.load("baidupan/answer_ok.json"))
            pcRoutes()
            on("membership/user", Fixtures.load("baidupan/member_info.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals(
            "百度网盘 签到成功 · 成长值 +17 · 连签 5 天 · 积分 1206",
            result.summary,
        )
        assertEquals(1L, result.rewards["signed"])
        assertEquals(17L, result.rewards["growth"])
        assertEquals(5L, result.rewards["days"])
        assertEquals(1206L, result.rewards["points"])
        assertEquals(34567L, result.rewards["growth_value"])
        assertEquals(7L, result.rewards["level"])
        assertEquals(1206L, result.balance)
        assertEquals("finish", result.tasks["growth"])
        assertEquals("finish", result.tasks["answer"])
        assertEquals("finish", result.tasks["points"])
        assertTrue(fake.requests.any { it.url.contains("method=signin") && !it.url.contains("signinlist") })
        assertTrue(fake.requests.any { it.url.contains("answerquestion") })
        assertTrue(fake.requests.any { it.url.contains("pc/signin") && !it.url.contains("signinlist") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `今日已签到不重复发请求`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/growth_status_signed.json"))
            on("getdailyquestion", Fixtures.load("baidupan/question_answered.json"))
            on("pc/signinlist", Fixtures.load("baidupan/pc_status_signed.json"))
            on("membership/user", Fixtures.load("baidupan/member_info.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals("百度网盘 今日已签到 · 连签 5 天 · 积分 1206", result.summary)
        assertEquals(5L, result.rewards["days"])
        assertEquals(1206L, result.rewards["points"])
        assertEquals("finish", result.tasks["growth"])
        assertEquals("finish", result.tasks["answer"])
        assertEquals("finish", result.tasks["points"])
        assertTrue(
            fake.requests.none {
                it.url.contains("&method=signin") && !it.url.contains("signinlist")
            },
        )
        assertTrue(fake.requests.none { it.url.contains("answerquestion") })
        assertTrue(fake.requests.none { it.url.contains("pc/signin") && !it.url.contains("signinlist") })
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `非会员跳过成长值和答题但积分签到成功`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/growth_status_no_member.json"))
            on("getdailyquestion", Fixtures.load("baidupan/question_no_member.json"))
            pcRoutes()
            on("membership/user", Fixtures.load("baidupan/member_info.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals("百度网盘 签到成功 · 积分 1206", result.summary)
        assertEquals("skipped", result.tasks["growth"])
        assertEquals("skipped", result.tasks["answer"])
        assertEquals("finish", result.tasks["points"])
        assertNull(result.rewards["growth"])
        assertEquals(1206L, result.balance)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `非会员成长值签到无权限跳过不报待重试`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/growth_status_unsigned.json"))
            on("method=signin", Fixtures.load("baidupan/growth_sign_not_allowed.json"))
            on("getdailyquestion", Fixtures.load("baidupan/question_ok.json"))
            on("answerquestion", Fixtures.load("baidupan/answer_ok.json"))
            pcRoutes()
            on("membership/user", Fixtures.load("baidupan/member_info.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals("百度网盘 签到成功 · 成长值 +3 · 积分 1206", result.summary)
        assertEquals("skipped", result.tasks["growth"])
        assertEquals("finish", result.tasks["answer"])
        assertEquals("finish", result.tasks["points"])
        assertEquals(3L, result.rewards["growth"])
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `成长值签到失败但积分兜底算成功`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/growth_status_unsigned.json"))
            on("method=signin", Fixtures.load("baidupan/growth_sign_error.json"))
            on("getdailyquestion", Fixtures.load("baidupan/question_no_member.json"))
            pcRoutes()
            on("membership/user", Fixtures.load("baidupan/member_info.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals("百度网盘 签到成功 · 积分 1206（成长值签到待重试）", result.summary)
        assertEquals("failed", result.tasks["growth"])
        assertEquals("finish", result.tasks["points"])
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `成长值已签但答题重复不重复提交`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/growth_status_signed.json"))
            on("getdailyquestion", Fixtures.load("baidupan/question_ok.json"))
            on("answerquestion", Fixtures.load("baidupan/answer_repeat.json"))
            on("pc/signinlist", Fixtures.load("baidupan/pc_status_signed.json"))
            on("membership/user", Fixtures.load("baidupan/member_info.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals("finish", result.tasks["answer"])
        assertEquals("百度网盘 今日已签到 · 连签 5 天 · 积分 1206", result.summary)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `未登录文案判为掉登录`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/login_expired.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertFalse(result.success)
        assertTrue(result.sessionExpired)
        assertEquals(FailureKind.SESSION, result.errorKind)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `HTTP 401 判为掉登录`() {
        val fake = FakeTransport().apply {
            on("method=signinlist") { throw HeyboxHttpException(401, "Unauthorized") }
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertFalse(result.success)
        assertTrue(result.sessionExpired)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `三条通道都断网是网络失败不是掉登录`() {
        val fake = FakeTransport().apply {
            fail("method=signinlist", IOException("no network"))
            fail("getdailyquestion", IOException("no network"))
            fail("pc/signinlist", IOException("no network"))
            on("membership/user", "{}")
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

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
    fun `请求带 BDUSS 与对应客户端身份`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/growth_status_signed.json"))
            on("getdailyquestion", Fixtures.load("baidupan/question_answered.json"))
            on("pc/signinlist", Fixtures.load("baidupan/pc_status_signed.json"))
            on("membership/user", Fixtures.load("baidupan/member_info.json"))
        }

        client(fake).runDaily(cookies(), PlatformOptions()) {}

        val growth = fake.requests.first { it.url.contains("method=signinlist") }
        assertEquals("BDUSS=test-bduss; STOKEN=test-stoken", growth.headers["Cookie"])
        assertTrue(growth.headers["User-Agent"].orEmpty().contains("Chrome/90"))
        assertEquals("https://pan.baidu.com/wap/svip/growth/task", growth.headers["Referer"])

        val pc = fake.requests.first { it.url.contains("pc/signinlist") }
        assertTrue(pc.headers["User-Agent"].orEmpty().contains("baidunetdisk/8.8.8"))
        assertEquals("https://pan.baidu.com/operation/activitys/goldcoin", pc.headers["Referer"])
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `profile 用 getinfo 读昵称`() {
        val fake = FakeTransport().apply {
            on("api/user/getinfo", Fixtures.load("baidupan/getinfo_ok.json"))
        }

        val profile = client(fake).profile(cookies())

        assertEquals("123456789", profile?.uid)
        assertEquals("测试用户", profile?.name)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `probeSession 登录有效`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/growth_status_signed.json"))
        }

        val result = client(fake).probeSession(cookies())

        assertTrue(result is SessionProbeResult.Ok)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `probeSession 未登录判过期`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/login_expired.json"))
        }

        val result = client(fake).probeSession(cookies())

        assertTrue(result is SessionProbeResult.Expired)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `任务状态写进历史再读回来不丢`() {
        val record = com.heybox.checkin.data.RunRecord.fromPlatform(
            at = 1_700_000_000_000L,
            platform = com.heybox.checkin.data.Platform.BAIDUPAN,
            success = true,
            summary = "百度网盘 今日已签到 · 积分 11",
            tasks = mapOf("growth" to "skipped", "answer" to "finish", "points" to "finish"),
            rewards = mapOf("points" to 11L),
            balance = 11L,
        )

        val restored = com.heybox.checkin.data.runRecordFromJson(
            record.toJsonObject(),
        )

        assertEquals("skipped", restored?.taskStates?.get("growth"))
        assertEquals("finish", restored?.taskStates?.get("answer"))
        assertEquals("finish", restored?.taskStates?.get("points"))
    }

    @Test
    fun `probeSession 非会员用积分通道确认登录`() {
        val fake = FakeTransport().apply {
            on("method=signinlist", Fixtures.load("baidupan/growth_status_no_member.json"))
            on("pc/signinlist", Fixtures.load("baidupan/pc_status_signed.json"))
        }

        val result = client(fake).probeSession(cookies())

        assertTrue(result is SessionProbeResult.Ok)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `probeSession 断网不算过期`() {
        val fake = FakeTransport().apply {
            fail("method=signinlist", IOException("no network"))
        }

        val result = client(fake).probeSession(cookies())

        assertTrue(result is SessionProbeResult.Unavailable)
        assertEquals(FailureKind.NETWORK, (result as SessionProbeResult.Unavailable).kind)
        fake.assertAllRequestsMatched()
    }
}
