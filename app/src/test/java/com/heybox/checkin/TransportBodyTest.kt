package com.heybox.checkin

import com.heybox.checkin.core.decodeResponseBody
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

/** 森空岛会回 gzip；HttpTransport 必须解成 JSON 文本再交给协议层。 */
class TransportBodyTest {

    private fun gzip(text: String, charset: Charset = Charsets.UTF_8): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(text.toByteArray(charset)) }
        return out.toByteArray()
    }

    @Test
    fun `gzip 响应会先解压`() {
        val body = """{"code":0,"data":{"records":[]}}"""
        assertEquals(body, decodeResponseBody(gzip(body)))
    }

    @Test
    fun `普通文本原样返回`() {
        assertEquals("plain", decodeResponseBody("plain".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun `知道漫画的GBK普通页和压缩页按指定编码读取`() {
        val charset = Charset.forName("GBK")
        val body = "<h1>您今天还未签到~~</h1><th>奖励[积分]</th>"
        assertEquals(body, decodeResponseBody(body.toByteArray(charset), charset))
        assertEquals(body, decodeResponseBody(gzip(body, charset), charset))
    }

    @Test
    fun `既有中文API默认仍按UTF8读取`() {
        val body = "{\"message\":\"签到成功\"}"
        assertEquals(body, decodeResponseBody(body.toByteArray(Charsets.UTF_8)))
        assertEquals(body, decodeResponseBody(gzip(body)))
    }

    @Test
    fun `坏掉的 gzip 退化为原文`() {
        val broken = byteArrayOf(0x1f, 0x8b.toByte(), 0x00, 0x01)
        assertEquals(broken.toString(Charsets.UTF_8), decodeResponseBody(broken))
    }
}
