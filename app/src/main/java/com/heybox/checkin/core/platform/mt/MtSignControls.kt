package com.heybox.checkin.core.platform.mt

import com.heybox.checkin.core.platform.discuz.DiscuzMarkup

/** 仅提取已知每日控件的文字和图形证据，保留冲突供客户端判断。 */
internal object MtSignControls {
    private val legacyIds = setOf("jd_sign", "midaben_sign")
    private val actions = setOf("a", "button")
    private val visitedClasses = setOf("btn", "btnvisted") // 论坛实际拼写
    private val dailyLinkClasses = setOf("btn", "j_chkitot")
    private val personalRank = Regex("您的签到排名[：:][1-9][0-9]*")
    private val validHash = Regex("[A-Za-z0-9]{4,64}")

    data class Evidence(
        val labels: List<String>,
        val signedGraphic: Boolean,
        val unsignedGraphic: Boolean,
        val conflicting: Boolean,
    )

    // 桌面按钮只有背景图，文字在旁边的排名栏。只配对同一 qdleft 的直接子控件。
    private enum class Part { LINE, DAILY, VISITED, DAILY_LINK, RANKING, RANK_TEXT }

    private class Element(
        val tag: String,
        val excluded: Boolean,
        val inLine: Boolean,
        val inSignArea: Boolean,
        val inLegacy: Boolean,
        val label: StringBuilder?,
        val part: Part?,
        val contentStart: Int,
    ) {
        var visited = false
        var dailyLink = false
        var ranked = false
        var unsignedNotice = false
    }

    fun read(html: String, formhash: String? = null): Evidence {
        val stack = mutableListOf<Element>()
        val found = mutableListOf<String>()
        var signedGraphic = false
        var unsignedGraphic = false
        var conflicting = false
        var offset = 0

        fun appendText(end: Int) {
            if (end > offset && stack.lastOrNull()?.excluded == false) {
                val text = html.substring(offset, end)
                stack.forEach { it.label?.append(text) }
            }
        }

        for (token in DiscuzMarkup.tokens.findAll(html)) {
            appendText(token.range.first)
            offset = token.range.last + 1
            // 注释和原始文本元素整段跳过，内部伪造的 HTML 不参与标签栈。
            val tag = token.groups[3]?.value?.lowercase() ?: continue
            if (token.groupValues[2] == "/") {
                val closing = stack.indexOfLast { it.tag == tag }
                if (closing < 0) continue
                // 畸形嵌套中被祖先结束标签弹出的控件不作为完整标签采用。
                while (stack.lastIndex > closing) stack.removeAt(stack.lastIndex)
                val element = stack.removeAt(closing)
                element.label?.toString()?.let(DiscuzMarkup::normalize)?.takeIf {
                    it.isNotBlank() && !it.contains("补签") && !it.contains("帮助")
                }?.let(found::add)
                val parent = stack.lastOrNull()
                // 直接检查叶节点原文，避免把有隐藏子节点或示例内容的控件当成空图标。
                when (element.part) {
                    Part.VISITED -> if (html.substring(element.contentStart, token.range.first).isBlank()) {
                        parent?.visited = true
                    }
                    Part.DAILY_LINK -> if (html.substring(element.contentStart, token.range.first).isBlank()) {
                        parent?.dailyLink = true
                    }
                    Part.RANK_TEXT -> {
                        val text = DiscuzMarkup.normalize(html.substring(element.contentStart, token.range.first))
                        if (personalRank.matches(text)) parent?.ranked = true
                        if (text == "您今天还没有签到") parent?.unsignedNotice = true
                    }
                    Part.RANKING -> {
                        if (element.ranked) parent?.ranked = true
                        if (element.unsignedNotice) parent?.unsignedNotice = true
                    }
                    Part.DAILY -> {
                        if (element.visited && element.ranked) signedGraphic = true
                        if (element.dailyLink && element.unsignedNotice) unsignedGraphic = true
                        if ((element.visited || element.ranked) && (element.dailyLink || element.unsignedNotice)) {
                            conflicting = true
                        }
                    }
                    else -> Unit
                }
                continue
            }

            val attrs = DiscuzMarkup.attributes(token.groupValues[4])
            val classes = DiscuzMarkup.classes(attrs)
            val parent = stack.lastOrNull()
            val excluded = parent?.excluded == true || DiscuzMarkup.excluded(tag, attrs, classes) ||
                "disabled" in attrs || attrs["aria-disabled"].equals("true", ignoreCase = true)
            val inLine = parent?.inLine == true || "lineb" in classes
            val inSignArea = parent?.inSignArea == true || parent?.inLine == true && "qdleft" in classes
            val legacy = attrs["id"].orEmpty().lowercase() in legacyIds
            val inLegacy = parent?.inLegacy == true || legacy
            val candidate = !excluded && (legacy || tag in actions &&
                (parent?.inLegacy == true || inSignArea && classes.any { it == "btn" || it == "btnvisted" }))
            val part = when {
                excluded -> null
                tag == "div" && "lineb" in classes -> Part.LINE
                parent?.part == Part.LINE && tag == "div" && "qdleft" in classes -> Part.DAILY
                parent?.part == Part.DAILY && tag == "span" && classes == visitedClasses -> Part.VISITED
                parent?.part == Part.DAILY && tag == "a" && classes == dailyLinkClasses &&
                    attrs["id"] == "JD_sign" && isDailyLink(attrs["href"], formhash) -> Part.DAILY_LINK
                parent?.part == Part.DAILY && tag == "div" && "paiming" in classes -> Part.RANKING
                parent?.part == Part.RANKING && tag == "div" && "font" in classes -> Part.RANK_TEXT
                else -> null
            }
            if (tag !in DiscuzMarkup.voidTags) stack += Element(
                tag, excluded, inLine, inSignArea, inLegacy, if (candidate) StringBuilder() else null, part, offset,
            )
        }
        // 只收集已闭合的控件；未闭合的页面不能提供确定状态。
        return Evidence(found.distinct(), signedGraphic, unsignedGraphic, conflicting)
    }

    // 仅核对站内每日操作，不执行网页链接。重复参数、其他插件或补签不作为证据。
    private fun isDailyLink(href: String?, formhash: String?): Boolean {
        if (href == null || !href.startsWith("plugin.php?")) return false
        val fields = href.substringAfter('?').split('&')
        if (fields.size != 4) return false
        val query = fields.associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val hash = query["formhash"] ?: return false
        return (query["id"] == "k_misign:sign" || query["id"] == "k_misign%3Asign") &&
            query["operation"] == "qiandao" && query["format"] == "empty" &&
            validHash.matches(hash) && (formhash == null || hash == formhash)
    }
}
