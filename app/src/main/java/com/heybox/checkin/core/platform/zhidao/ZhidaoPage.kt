package com.heybox.checkin.core.platform.zhidao

import com.heybox.checkin.core.platform.discuz.DiscuzMarkup
import com.heybox.checkin.core.platform.discuz.DiscuzPage
import java.net.URI
import java.net.URLDecoder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

/** dc_signin 的个人区域、表单与历史各自核对，页面示例不参与判定。 */
internal object ZhidaoPage {
    enum class HistoryStatus { CONFIRMED, MISSING, UNKNOWN, CONFLICT }
    data class History(val status: HistoryStatus, val reward: Long? = null)
    data class Overview(val unsigned: Boolean, val formUrl: String?)
    data class SignForm(val url: String, val fields: Map<String, String>)

    private val columns = listOf("", "心情", "内容", "奖励[积分]", "签到时间")
    private val timestamp = DateTimeFormatter.ofPattern("uuuu-M-d H:mm[:ss]", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)
    private val spaces = Regex("[\\s\u00a0\u3000]+")
    private val ignored = setOf("menu", "example", "hidden")

    fun overview(body: String): Overview {
        val root = parse(body).all().filter { it.attrs["id"] == "dcsignin" }.singleOrNull()
            ?: return Overview(false, null)
        val unsigned = root.all().filter { it.tag == "h1" && "mt" in it.classes }.map { compact(it.value()) }
            .toList() == listOf("您今天还未签到~~")
        val links = root.all().filter { it.tag == "a" && compact(it.value()) == "签到" && !it.disabled }
            .mapNotNull { it.attrs["href"]?.let(::formUrl) }.distinct().toList()
        return Overview(unsigned, links.singleOrNull())
    }

    fun history(body: String, day: LocalDate): History {
        val root = parse(body).all().filter { it.attrs["id"] == "dcsignin" }.singleOrNull()
            ?: return History(HistoryStatus.UNKNOWN)
        val tables = root.all().filter { node ->
            node.tag == "table" && setOf("dt", "mtm").all(node.classes::contains) &&
                node.ancestors().takeWhile { it !== root }.any { "mn" in it.classes }
        }.toList()
        val matches = tables.mapNotNull { table ->
            val rows = table.all().filter { it.tag == "tr" && it.ancestors().firstOrNull { a -> a.tag == "table" } === table }
                .map { row -> row.children.filter { it.tag in setOf("th", "td") && !it.hidden }.map { it.value() } }.toList()
            rows.takeIf { it.firstOrNull()?.map(::compact) == columns }
        }
        if (matches.size != 1) return History(if (matches.size > 1) HistoryStatus.CONFLICT else HistoryStatus.UNKNOWN)
        val evidence = mutableListOf<Long?>()
        for (row in matches.single().drop(1)) {
            if (row.size != columns.size) return History(HistoryStatus.UNKNOWN)
            val date = try { LocalDateTime.parse(row[4], timestamp).toLocalDate() } catch (_: DateTimeParseException) { null }
                ?: return History(HistoryStatus.UNKNOWN)
            if (date != day) continue
            evidence += compact(row[3]).takeIf { it.matches(Regex("[+]?[0-9]+")) }?.removePrefix("+")
                ?.toLongOrNull()?.takeIf { it > 0L }
        }
        return when {
            evidence.isEmpty() -> History(HistoryStatus.MISSING)
            evidence.size == 1 && evidence.single() != null -> History(HistoryStatus.CONFIRMED, evidence.single())
            else -> History(HistoryStatus.CONFLICT)
        }
    }

    fun signForm(body: String): SignForm? {
        val form = parse(body).all().filter { it.tag == "form" && it.attrs["id"] == "signform" }.singleOrNull() ?: return null
        if (form.disabled || !form.attrs["method"].equals("post", ignoreCase = true)) return null
        val url = form.attrs["action"]?.let(::formUrl) ?: return null
        val nodes = form.all().toList()
        // 嵌套表单与 form= 会改变浏览器实际提交的控件归属，不能按标签位置猜测。
        if (nodes.any { it !== form && it.tag == "form" }) return null
        val fields = nodes.filter { it.attrs["name"] != null && it !== form }
        val expected = setOf("formhash", "signsubmit", "handlekey", "emotid", "referer", "content", "signpn")
        if (fields.map { it.attrs["name"] }.toSet() != expected || fields.size != expected.size ||
            fields.any { it.disabled || it.attrs["form"]?.let { owner -> owner != "signform" } == true }) return null
        val byName = fields.associateBy { requireNotNull(it.attrs["name"]) }
        val values = linkedMapOf<String, String>()
        for (name in listOf("formhash", "signsubmit", "handlekey", "emotid", "referer")) {
            val field = byName.getValue(name)
            if (field.tag != "input" || !field.attrs["type"].equals("hidden", ignoreCase = true)) return null
            // 本站 emotid 初始没有 value，核实开心控件后才赋值；其他参数仍须由实时表单提供。
            val value = field.attrs["value"] ?: if (name == "emotid") "" else return null
            if (value.length > 2048 || value.any { it == '\r' || it == '\n' }) return null
            values[name] = value
        }
        if (!values.getValue("formhash").matches(Regex("[A-Za-z0-9]{4,64}")) ||
            values.getValue("signsubmit").isBlank() || values.getValue("handlekey").isBlank()) return null
        val content = byName.getValue("content")
        if (content.tag != "textarea" || content.attrs["id"] != "content") return null
        val submit = byName.getValue("signpn")
        if (submit.tag != "button" || !submit.attrs["type"].equals("submit", ignoreCase = true) ||
            submit.attrs["value"] != "true" || compact(submit.value()) != "确定" ||
            setOf("formaction", "formmethod", "formenctype").any(submit.attrs::containsKey)) return null
        val mood = form.all().filter { node ->
            node.tag == "img" && !node.disabled && node.attrs["id"] == "emot_1" && node.attrs["alt"] == "开心" &&
                node.ancestors().takeWhile { it !== form }.any { it.tag == "ul" && "dcsignin_list" in it.classes } &&
                node.ancestors().firstOrNull { it.tag == "li" }?.let { li ->
                    !li.disabled && Regex("\\s*check\\(this,\\s*1\\)\\s*;?\\s*").matches(li.attrs["onclick"].orEmpty())
                } == true
        }.singleOrNull() ?: return null
        val text = mood.attrs["title"]?.takeIf { it.isNotBlank() && it.length <= 500 } ?: return null
        values["emotid"] = "1"
        values["content"] = text
        values["signpn"] = "true"
        return SignForm(url, values)
    }

    private fun formUrl(raw: String): String? = controlledUrl(raw, "dc_signin:sign")

    private fun controlledUrl(raw: String, plugin: String): String? = try {
        val uri = URI(ZhidaoClient.WEB).resolve(raw)
        val query = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.map {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        if (uri.scheme != "https" || uri.host != "www.1wwh.net" || uri.port != -1 || uri.userInfo != null ||
            uri.fragment != null || uri.path != "/plugin.php" || query.count { it.first == "id" } != 1 ||
            query.singleOrNull { it.first == "id" }?.second != plugin ||
            query.map { it.first }.distinct().size != query.size ||
            query.any { it.first !in setOf("id", "infloat", "handlekey", "inajax", "ajaxtarget", "mobile") }
        ) null else uri.toASCIIString()
    } catch (_: Exception) { null }

    private fun compact(value: String): String = spaces.replace(value, "")

    private class Node(
        val tag: String, val attrs: Map<String, String>, val parent: Node?, val hidden: Boolean,
    ) {
        val classes = DiscuzMarkup.classes(attrs)
        val disabled: Boolean get() = "disabled" in attrs ||
            attrs["aria-disabled"].orEmpty().trim().equals("true", ignoreCase = true) || parent?.disabled == true
        val children = mutableListOf<Node>()
        val text = StringBuilder()
        var complete = false
        fun value(): String = spaces.replace(DiscuzPage.decodeEntities(text.toString()), " ").trim()
        fun all(): Sequence<Node> = sequence {
            if (!hidden && complete) { yield(this@Node); for (child in children) yieldAll(child.all()) }
        }
        fun ancestors(): Sequence<Node> = generateSequence(parent) { it.parent }
    }

    private fun parse(body: String): Node {
        val root = Node("root", emptyMap(), null, false)
        val stack = mutableListOf(root)
        var offset = 0
        for (token in DiscuzMarkup.tokens.findAll(body)) {
            if (!stack.last().hidden) for (node in stack) node.text.append(body, offset, token.range.first)
            offset = token.range.last + 1
            val tag = token.groups[3]?.value?.lowercase()
            if (tag == null) {
                if (token.groupValues[1].equals("textarea", ignoreCase = true)) {
                    val raw = Regex("^<textarea\\b([^>]*)>", RegexOption.IGNORE_CASE).find(token.value)?.groupValues?.get(1).orEmpty()
                    val attrs = DiscuzMarkup.attributes(raw)
                    val parent = stack.last()
                    parent.children += Node("textarea", attrs, parent, parent.hidden ||
                        DiscuzMarkup.excluded("textarea", attrs, DiscuzMarkup.classes(attrs))).apply {
                            complete = token.value.trimEnd().endsWith("</textarea>", ignoreCase = true)
                        }
                }
                continue
            }
            if (token.groupValues[2] == "/") {
                val index = stack.indexOfLast { it.tag == tag }
                if (index > 0) {
                    stack[index].complete = index == stack.lastIndex
                    while (stack.size > index) stack.removeAt(stack.lastIndex)
                }
                continue
            }
            val attrs = DiscuzMarkup.attributes(token.groupValues[4])
            val parent = stack.last()
            val classes = DiscuzMarkup.classes(attrs)
            val node = Node(tag, attrs, parent, parent.hidden || DiscuzMarkup.excluded(tag, attrs, classes) ||
                classes.any { it in ignored } || tag in setOf("header", "footer", "nav"))
            parent.children += node
            node.complete = tag in DiscuzMarkup.voidTags || token.groupValues[4].trimEnd().endsWith('/')
            if (tag == "img" && !node.hidden) attrs["alt"]?.let { for (entry in stack) entry.text.append(it) }
            if (tag !in DiscuzMarkup.voidTags && !token.groupValues[4].trimEnd().endsWith('/')) stack += node
        }
        root.complete = true
        return root
    }
}
