package com.heybox.checkin

import com.heybox.checkin.core.RetryingTransport
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.testing.FakeTransport
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.Charset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformHttpTest {
    @Test
    fun `旧有表单保持UTF8内容类型和Cookie规则`() {
        val transport = FakeTransport().apply { on("example.test", "ok") }
        PlatformHttp(transport).postFormWithHeaders(
            "https://example.test/form", mapOf("content" to "开心 + &"),
            mapOf("auth" to "demo", "empty" to ""),
        )
        val request = transport.requests.single()
        assertEquals("application/x-www-form-urlencoded", request.headers["Content-Type"])
        assertEquals("content=开心 + &", URLDecoder.decode(request.body, "UTF-8"))
        assertEquals("auth=demo", request.headers["Cookie"])
        assertFalse(request.privateResponse)
        assertEquals(Charsets.UTF_8, request.responseCharset)
    }

    @Test
    fun `读页保留指定响应编码并且既有请求默认UTF8`() {
        val transport = FakeTransport().apply { on("example.test", "ok") }
        val http = PlatformHttp(transport)
        http.getWithHeaders("https://example.test/old")
        http.getWithHeaders("https://example.test/forum", responseCharset = Charset.forName("GBK"))
        assertEquals(listOf("UTF-8", "GBK"), transport.requests.map { it.responseCharset.name() })
    }

    @Test
    fun `GBK心情表单保持中文并且提交失败不自动重放`() {
        val transport = FakeTransport().apply { fail("example.test", IOException("offline")) }
        val http = PlatformHttp(RetryingTransport(transport) { error("POST must not retry") })
        assertThrows(IOException::class.java) {
            http.postFormWithHeaders(
                "https://example.test/form", mapOf("content" to "记上一笔，hold住我的快乐！"),
                privateResponse = true, charset = "GBK", responseCharset = Charset.forName("GBK"),
            )
        }
        val request = transport.requests.single()
        assertEquals("application/x-www-form-urlencoded;charset=GBK", request.headers["Content-Type"])
        assertEquals("content=记上一笔，hold住我的快乐！", URLDecoder.decode(request.body, "GBK"))
        assertTrue(request.privateResponse)
        assertEquals("GBK", request.responseCharset.name())
    }
}
