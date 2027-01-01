package com.heybox.checkin.core.platform.discuz

/** 论坛共用 Discuz 的身份初始化和会话更新规则；各站独立判定日常结果。 */
internal object DiscuzPage {
    private val SCRIPT = Regex(
        """<script\b((?:[^>"']|"[^"]*"|'[^']*')*)>([\s\S]*?)</script\s*>""",
        RegexOption.IGNORE_CASE,
    )
    private val HTML_COMMENT = Regex("""<!--[\s\S]*?-->""")
    // 只接受 Discuz 顶层字面量初始化，不从任意 JS 片段猜测执行结果。
    private val INIT_TOKEN = Regex(
        """\s+|//[^\r\n]*|/\*[\s\S]*?\*/|("(?:\\.|[^"\\\r\n])*"|'(?:\\.|[^'\\\r\n])*'|[A-Za-z_$][A-Za-z0-9_$]*|\d+|[=,;])""",
    )
    private val INIT_NAME = Regex("[A-Za-z_$][A-Za-z0-9_$]*")
    private val INIT_NUMBER = Regex("[0-9]+")
    private val SCRIPT_TYPES = setOf("", "text/javascript", "application/javascript", "text/ecmascript", "application/ecmascript")
    private val SCRIPT_ATTRIBUTE = Regex(
        """(?:^|\s+)([^\s=/>]+)(?:\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+))?""",
    )
    private val ATTR = Regex("""([\w:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
    private val SCRIPT_STYLE = Regex(
        """<(script|style)\b[^>]*>[\s\S]*?</\1\s*>|<!--[\s\S]*?-->""",
        RegexOption.IGNORE_CASE,
    )
    private val EXAMPLE_REGION = Regex(
        """<(aside|blockquote|code|pre|textarea|template)\b[^>]*>[\s\S]*?</\1\s*>""",
        RegexOption.IGNORE_CASE,
    )
    private val TAG = Regex("""<[^>]*>""")
    private val COOKIE_SEPARATOR = Regex(",(?=\\s*[^\\s;,=]+\\s*=)")
    private val NUMBER_ENTITY = Regex("""&#(x[0-9a-fA-F]+|\d+);""")

    fun hasCredential(cookies: Map<String, String>): Boolean =
        cookies.any { (name, value) -> name.endsWith("_auth") && value.isNotBlank() }

    data class Identity(val uid: String, val creditNames: String?)

    fun identity(body: String): Identity? {
        val identityHtml = EXAMPLE_REGION.replace(HTML_COMMENT.replace(body, " "), " ")
        val identities = SCRIPT.findAll(identityHtml).flatMap { script ->
            val attrs = attributes(script.groupValues[1])
            val type = attrs["type"].orEmpty().trim().lowercase()
            val language = attrs["language"].orEmpty().trim().lowercase()
            // 无值 src 也会让浏览器忽略内联正文；其他属性的引号值不能冒充属性名。
            val hasSource = SCRIPT_ATTRIBUTE.findAll(script.groupValues[1]).any {
                it.groupValues[1].equals("src", ignoreCase = true)
            }
            if (hasSource || type !in SCRIPT_TYPES || language !in setOf("", "javascript", "ecmascript")) {
                emptySequence()
            } else {
                initializations(script.groupValues[2]).asSequence()
            }
        }.toList()
        val uid = identities.map { it.uid }.distinct().singleOrNull() ?: return null
        return Identity(uid, identities.mapNotNull { it.creditNames }.distinct().singleOrNull())
    }

    fun withoutScripts(body: String): String = SCRIPT_STYLE.replace(body, " ")

    fun nickname(clean: String): String? {
        return Regex(
            """<strong\b[^>]*class\s*=\s*["'][^"']*\bvwmy\b[^"']*["'][^>]*>([\s\S]*?)</strong>""",
            RegexOption.IGNORE_CASE,
        ).find(clean)?.groupValues?.get(1)?.let(::plainText)?.takeIf { it.isNotBlank() }
    }

    /**
     * 支持 var STYLEID = '1', discuz_uid = '42'; 及独立赋值。
     * 含函数、条件、正则或表达式的脚本不在可确认范围内；其他脚本仍可单独提供身份。
     */
    private fun initializations(script: String): List<Identity> {
        val tokens = mutableListOf<String>()
        var offset = 0
        while (offset < script.length) {
            val match = INIT_TOKEN.matchAt(script, offset) ?: return emptyList()
            match.groups[1]?.value?.let(tokens::add)
            offset = match.range.last + 1
        }
        val uids = mutableListOf<String>()
        val creditNames = mutableSetOf<String>()
        var index = 0
        while (index < tokens.size) {
            val first = tokens[index++]
            if (first == ";") continue
            val declaration = first in setOf("var", "let", "const")
            if (!declaration && first != "discuz_uid") return emptyList()
            do {
                val name = if (declaration) tokens.getOrNull(index++) else first
                if (name == null || !INIT_NAME.matches(name) || tokens.getOrNull(index++) != "=") return emptyList()
                val literal = tokens.getOrNull(index++) ?: return emptyList()
                val quoted = literal.startsWith('"') || literal.startsWith('\'')
                if (!quoted && !INIT_NUMBER.matches(literal) && literal !in setOf("true", "false", "null")) return emptyList()
                if (name == "discuz_uid") {
                    val value = if (quoted) literal.substring(1, literal.length - 1) else literal
                    if (!INIT_NUMBER.matches(value)) return emptyList()
                    uids += value
                } else if (name == "creditnotice" && quoted) {
                    creditNames += literal.substring(1, literal.length - 1)
                }
                if (declaration && tokens.getOrNull(index) == ",") {
                    index++
                } else {
                    break
                }
            } while (true)
            if (index < tokens.size && tokens[index++] != ";") return emptyList()
        }
        return uids.map { Identity(it, creditNames.singleOrNull()) }
    }

    fun mergeCookies(base: Map<String, String>, headers: Map<String, List<String>>): Map<String, String> =
        base.filterValues { it.isNotBlank() }.toMutableMap().apply {
            headers.filterKeys { it.equals("Set-Cookie", ignoreCase = true) }.values.flatten()
                .flatMap { it.split(COOKIE_SEPARATOR) }.forEach { header ->
                    val pair = header.substringBefore(';')
                    val key = pair.substringBefore('=', "").trim()
                    if (key.isNotBlank() && key.matches(Regex("[A-Za-z0-9_.-]+"))) {
                        val value = pair.substringAfter('=', "").trim()
                        if (value.isBlank() || Regex("""(?i)\bmax-age\s*=\s*0\b""").containsMatchIn(header)) {
                            remove(key)
                        } else {
                            put(key, value)
                        }
                    }
                }
        }

    fun attributes(tag: String): Map<String, String> = ATTR.findAll(tag).associate {
        it.groupValues[1].lowercase() to decodeEntities(
            it.groups[2]?.value ?: it.groups[3]?.value ?: it.groupValues[4],
        )
    }
    fun plainText(html: String): String = decodeEntities(TAG.replace(html, " "))
        .replace(Regex("\\s+"), " ").trim()
    fun decodeEntities(text: String): String = NUMBER_ENTITY.replace(text) { match ->
        val number = match.groupValues[1]
        val code = if (number.startsWith('x')) number.drop(1).toIntOrNull(16) else number.toIntOrNull()
        code?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) } ?: match.value
    }.replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}
