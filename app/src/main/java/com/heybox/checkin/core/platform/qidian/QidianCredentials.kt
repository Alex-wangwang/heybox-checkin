package com.heybox.checkin.core.platform.qidian

/**
 * 起点登录凭据解析。
 *
 * 支持三种粘贴形态：
 * - 抓包工具导出的 cURL（`-H 'Cookie: ...'`、`-H 'SDKSign: ...'`、`-b '...'`）；
 * - 纯请求头文本（每行 `Name: Value`）；
 * - 直接一行 Cookie（`QDInfo=...; SDKSign=...; ywkey=...; ywguid=...`）。
 *
 * 起点的 SDKSign 是请求头、不在 Cookie 里，所以不能只复用通用的 Cookie 解析。
 */
internal object QidianCredentials {

    private val HEADER_ARG = Regex(
        """(?:-H|--header)\s+(['"])(.*?)\1""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val COOKIE_ARG = Regex(
        """(?:-b|--cookie)\s+(['"])(.*?)\1""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val HEADER_LINE = Regex("""^\s*([A-Za-z0-9_-]+)\s*:\s*(.+?)\s*$""")

    fun parse(raw: String): Map<String, String> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyMap()

        val headers = linkedMapOf<String, String>()
        HEADER_ARG.findAll(text).forEach { match ->
            addHeader(match.groupValues[2], headers)
        }
        text.lineSequence().forEach { line ->
            addHeader(line, headers)
        }

        val cookies = linkedMapOf<String, String>()
        headers["cookie"]?.let { parseCookieString(it, cookies) }
        COOKIE_ARG.findAll(text).forEach { match ->
            parseCookieString(match.groupValues[2], cookies)
        }
        if (!cookies.containsKey("QDInfo")) parseCookieString(text, cookies)
        headers["sdksign"]?.takeIf { it.isNotBlank() }?.let { cookies["SDKSign"] = it.trim() }
        return cookies.filterValues { it.isNotBlank() }
    }

    private fun addHeader(line: String, out: MutableMap<String, String>) {
        val match = HEADER_LINE.matchEntire(line.trim()) ?: return
        val name = match.groupValues[1].lowercase()
        val value = match.groupValues[2].trim().trim('"', '\'')
        if (name in setOf("cookie", "sdksign")) {
            if (name == "cookie" && out.containsKey("cookie")) {
                out["cookie"] = out.getValue("cookie") + "; " + value
            } else {
                out[name] = value
            }
        }
    }

    private fun parseCookieString(raw: String, out: MutableMap<String, String>) {
        raw.split(';').forEach { part ->
            val item = part.trim()
            val pos = item.indexOf('=')
            if (pos <= 0) return@forEach
            val name = item.substring(0, pos).trim()
            val value = item.substring(pos + 1).trim().trim('"', '\'')
            if (name.isNotEmpty() && value.isNotEmpty()) out[name] = value
        }
    }
}
