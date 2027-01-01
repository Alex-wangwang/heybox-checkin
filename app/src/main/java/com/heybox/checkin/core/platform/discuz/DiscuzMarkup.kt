package com.heybox.checkin.core.platform.discuz

/** 论坛共用静态页面的标签切分与隐藏区域规则，不执行任何页面脚本。 */
internal object DiscuzMarkup {
    val tokens = Regex(
        """<!--[\s\S]*?(?:-->|$)|<(script|style|textarea)(?=[\s/>])(?:[^>"']|"[^"]*"|'[^']*')*>[\s\S]*?(?:</\1\s*>|$)|<(/?)([A-Za-z][A-Za-z0-9:-]*)(?=[\s/>])((?:[^>"']|"[^"]*"|'[^']*')*)>""",
        RegexOption.IGNORE_CASE,
    )
    private val attributes = Regex(
        """(?:^|\s+)([^\s=/>]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?""",
    )
    private val hiddenStyle = Regex(
        """(?:^|;)\s*(?:display\s*:\s*none|visibility\s*:\s*(?:hidden|collapse))\s*(?:!important\s*)?(?=;|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val cssComment = Regex("""/\*[\s\S]*?\*/""")
    private val spaces = Regex("""\s+""")
    private val entity = Regex("""&(?:#(x[0-9a-fA-F]+|[0-9]+)|(nbsp|quot|apos|lt|gt|amp));""")
    private val excludedTags = setOf("aside", "blockquote", "code", "pre", "template", "noscript")
    val voidTags = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")

    fun attributes(raw: String): Map<String, String> {
        val attrs = linkedMapOf<String, String>()
        for (attribute in attributes.findAll(raw)) {
            val name = attribute.groupValues[1].lowercase()
            // HTML 重复属性以第一个为准，也不让引号里的属性文字冒充真实属性。
            if (name !in attrs) attrs[name] = decode(
                attribute.groups[2]?.value ?: attribute.groups[3]?.value ?: attribute.groupValues[4],
            )
        }
        return attrs
    }

    fun classes(attrs: Map<String, String>): Set<String> =
        attrs["class"].orEmpty().trim().lowercase().split(spaces).toSet()

    fun excluded(tag: String, attrs: Map<String, String>, classes: Set<String>): Boolean =
        tag in excludedTags || "help" in classes ||
            "hidden" in attrs || attrs["aria-hidden"].orEmpty().trim().equals("true", ignoreCase = true) ||
            hiddenStyle.containsMatchIn(cssComment.replace(attrs["style"].orEmpty(), ""))

    fun normalize(text: String): String = spaces.replace(decode(text), "")

    private fun decode(text: String): String = entity.replace(text) { match ->
        val number = match.groupValues[1]
        if (number.isNotEmpty()) {
            val code = if (number.startsWith('x')) number.drop(1).toIntOrNull(16) else number.toIntOrNull()
            code?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) } ?: match.value
        } else {
            when (match.groupValues[2]) {
                "nbsp" -> " "
                "quot" -> "\""
                "apos" -> "'"
                "lt" -> "<"
                "gt" -> ">"
                "amp" -> "&"
                else -> match.value
            }
        }
    }
}
