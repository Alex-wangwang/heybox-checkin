package com.heybox.checkin

import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.SessionProbeResult
import com.heybox.checkin.core.platform.zaimanhua.ZaimanhuaClient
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
import java.net.URLEncoder
import java.util.Base64

/**
 * 再漫画契约：lginfo/addinfo 解析、签到 errno 语义、签到积分领取与登录态三态。
 *
 * 夹具按公开实现的响应形状构造（errno=0 成功、1 已签到、99 未登录），
 * 账号 id、昵称、token 都是假值；真实响应要等真机验证后再补。
 */
class ZaimanhuaContractTest {

    private val token = "eyJhbGciOiJIUzI1NiJ9.eyJ1aWQiOjEwMDAxfQ.fake-signature"

    private fun loginCookie(uid: String = "10001", name: String = "测试用户"): String {
        val json = """{"uid":"$uid","nickname":"$name","token":"$token"}"""
        val base64 = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        return URLEncoder.encode(base64, "UTF-8")
    }

    private fun cookies(): Map<String, String> = mapOf("lginfo" to loginCookie())

    private fun client(fake: FakeTransport) = ZaimanhuaClient(PlatformHttp(fake))

    @Test
    fun `签到成功并领取签到积分`() {
        val fake = FakeTransport().apply {
            on("task/sign_in", Fixtures.load("zaimanhua/sign_in_ok.json"))
            on("task/list", Fixtures.load("zaimanhua/task_list_claimable.json"))
            on("task/get_reward", Fixtures.load("zaimanhua/get_reward_ok.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals("再漫画 签到成功 · 积分 +5 · 连签 3 天", result.summary)
        assertEquals(1L, result.rewards["signed"])
        assertEquals(5L, result.rewards["points"])
        assertEquals(3L, result.rewards["days"])
        assertEquals("finish", result.tasks["checkin"])
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `已签到 errno 1 不算失败`() {
        val fake = FakeTransport().apply {
            on("task/sign_in", Fixtures.load("zaimanhua/sign_in_already.json"))
            on("task/list", Fixtures.load("zaimanhua/task_list_signed.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals("再漫画 今日已签到 · 连签 3 天", result.summary)
        assertEquals(1L, result.rewards["signed"])
        assertNull(result.rewards["points"])
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `领奖已领取文案也算成功`() {
        val fake = FakeTransport().apply {
            on("task/sign_in", Fixtures.load("zaimanhua/sign_in_ok.json"))
            on("task/list", Fixtures.load("zaimanhua/task_list_claimable.json"))
            on("task/get_reward", Fixtures.load("zaimanhua/get_reward_already.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertTrue(result.success)
        assertEquals(5L, result.rewards["points"])
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `未登录 errno 99 判为掉登录`() {
        val fake = FakeTransport().apply {
            on("task/sign_in", Fixtures.load("zaimanhua/sign_in_unauth.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertFalse(result.success)
        assertTrue(result.sessionExpired)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `业务错误是普通失败不是掉登录`() {
        val fake = FakeTransport().apply {
            on("task/sign_in", Fixtures.load("zaimanhua/sign_in_error.json"))
        }

        val result = client(fake).runDaily(cookies(), PlatformOptions()) {}

        assertFalse(result.success)
        assertFalse(result.sessionExpired)
        assertEquals(FailureKind.OTHER, result.errorKind)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `断网是网络失败不是掉登录`() {
        val fake = FakeTransport().apply {
            fail("task/sign_in", IOException("no network"))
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
    fun `profile 从 lginfo 解析账号并用 userInfo 校验`() {
        val fake = FakeTransport().apply {
            on("account-api.zaimanhua.com/v1/userInfo/get", Fixtures.load("zaimanhua/user_info_ok.json"))
        }

        val profile = client(fake).profile(cookies())

        assertEquals("10001", profile?.uid)
        assertEquals("测试用户", profile?.name)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `profile 能从 addinfo 兜底解析`() {
        val fake = FakeTransport().apply {
            on("account-api.zaimanhua.com/v1/userInfo/get", Fixtures.load("zaimanhua/user_info_ok.json"))
        }

        val addinfo = "10001|user|测试用户||0|0|$token"
        val profile = client(fake).profile(mapOf("addinfo" to addinfo))

        assertEquals("10001", profile?.uid)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `probeSession 登录有效`() {
        val fake = FakeTransport().apply {
            on("task/list", Fixtures.load("zaimanhua/task_list_signed.json"))
        }

        val result = client(fake).probeSession(cookies())

        assertTrue(result is SessionProbeResult.Ok)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `probeSession 未登录判过期`() {
        val fake = FakeTransport().apply {
            on("task/list", Fixtures.load("zaimanhua/task_list_unauth.json"))
        }

        val result = client(fake).probeSession(cookies())

        assertTrue(result is SessionProbeResult.Expired)
        fake.assertAllRequestsMatched()
    }

    @Test
    fun `probeSession 断网不算过期`() {
        val fake = FakeTransport().apply {
            fail("task/list", IOException("no network"))
        }

        val result = client(fake).probeSession(cookies())

        assertTrue(result is SessionProbeResult.Unavailable)
        assertEquals(FailureKind.NETWORK, (result as SessionProbeResult.Unavailable).kind)
        fake.assertAllRequestsMatched()
    }
}
