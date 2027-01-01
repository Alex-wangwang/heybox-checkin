package com.heybox.checkin.core.platform.javbus

import com.heybox.checkin.core.platform.discuz.DiscuzMarkup
import com.heybox.checkin.core.platform.discuz.DiscuzPage
import java.net.URLDecoder

/** 只读积分概况中已闭合的「<li><em>里程: </em>数字</li>」行。 */
internal object JavBusCredits {
    data class Balance(val mileage: Long, val money: Long?)
    private data class Element(
        val tag: String,
        val excluded: Boolean,
        val inContent: Boolean,
        val inMain: Boolean,
        val creditList: CreditList?,
        val row: Row?,
        val inLabel: Boolean,
    )

    private class Row {
        val label = StringBuilder()
        val value = StringBuilder()
    }

    private class CreditList(val standard: Boolean) {
        val rows = mutableListOf<Pair<String, String>>()

        // 没有 creditl 的自定义模板：个人主栏同一列表内必须同时出现两个明确的标签。
        fun isOverview(): Boolean = standard ||
            (rows.any { it.first == "里程" } && rows.any { it.first == "金錢" || it.first == "金钱" })
    }

    private val number = Regex("""([0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:點|点|元|枚|里|公里)?""")
    private val mileageFormula = Regex("""(?:\([總总]里程[=＝]里程\)|（[總总]里程[=＝]里程）)$""")

    private fun amount(text: String): Long? =
        number.matchEntire(text)?.groupValues?.get(1)?.replace(",", "")?.toLongOrNull()

    /** 可见网页只传回个人积分行的文字，和后台 HTML 使用同一套金额、冲突与单位规则。 */
    fun balances(rows: List<Pair<String, String>>): Balance? {
        val mileage = mutableSetOf<Long>()
        var hasBalanceRow = false
        val money = mutableSetOf<Long?>()
        for ((label, text) in rows) {
            // 网页 DOM 里的 &nbsp; 已被浏览器解码，可能出现在数字和单位之间。
            val value = DiscuzMarkup.normalize(text).replace("\u00a0", "")
            when (DiscuzMarkup.normalize(label).trimEnd(':', '：')) {
                "里程" -> {
                    // 主站把积分总计也标成「里程」。只认等值公式，并用总计复核独立余额行。
                    val plain = mileageFormula.replace(value, "")
                    if (plain == value) hasBalanceRow = true
                    mileage += amount(plain) ?: return null
                }
                "金钱", "金錢" -> money += amount(value)
            }
        }
        if (!hasBalanceRow) return null
        return Balance(mileage.singleOrNull() ?: return null, money.singleOrNull())
    }

    fun read(body: String): Balance? {
        val stack = mutableListOf<Element>()
        val rows = mutableListOf<Pair<String, String>>()
        var offset = 0
        for (token in DiscuzMarkup.tokens.findAll(body)) {
            val current = stack.lastOrNull()
            if (current?.row != null && !current.excluded && offset < token.range.first) {
                val output = if (current.inLabel) current.row.label else current.row.value
                output.append(body, offset, token.range.first)
            }
            offset = token.range.last + 1
            val tag = token.groups[3]?.value?.lowercase() ?: continue
            if (token.groupValues[2] == "/") {
                val closing = stack.indexOfLast { it.tag == tag }
                if (closing < 0) continue
                val complete = closing == stack.lastIndex
                while (stack.lastIndex > closing) stack.removeAt(stack.lastIndex)
                val element = stack.removeAt(closing)
                if (!complete || element.excluded) continue
                if (tag == "li") {
                    val row = element.row ?: continue
                    val list = stack.lastOrNull()?.creditList ?: continue
                    val label = DiscuzMarkup.normalize(row.label.toString()).trimEnd(':', '：')
                    if (label == "里程" || label == "金錢" || label == "金钱") {
                        list.rows += label to row.value.toString()
                    }
                } else if (element.creditList?.isOverview() == true) {
                    rows += element.creditList.rows
                }
                continue
            }
            if (tag in DiscuzMarkup.voidTags) continue
            val attrs = DiscuzMarkup.attributes(token.groupValues[4])
            val classes = DiscuzMarkup.classes(attrs)
            val excluded = current?.excluded == true || DiscuzMarkup.excluded(tag, attrs, classes) ||
                "example" in classes || "hidden" in classes || "menu" in classes ||
                tag == "nav" || tag == "header" || tag == "footer" ||
                (tag == "ul" || tag == "ol") && stack.any { it.tag == "li" } ||
                // Discuz 允许在主积分余额后附带兑换链接，不能并入金额。
                tag == "a" && current?.row != null && "xi2" in classes
            val row = when {
                excluded -> null
                tag != "li" -> current?.row
                current?.creditList != null -> Row()
                else -> null
            }
            stack += Element(
                tag, excluded,
                current?.inContent == true || attrs["id"] == "ct",
                current?.inMain == true || current?.inContent == true && "mn" in classes,
                if (!excluded && tag == "ul" && ("creditl" in classes || current?.inMain == true)) {
                    CreditList(standard = "creditl" in classes)
                } else null,
                row,
                row != null && (tag == "em" || current?.inLabel == true),
            )
        }
        return balances(rows)
    }

    // 提示是一次性的。不能把登录时弹过的提示再发回论坛，或用余额差额反推每日奖励。
    private val notices = listOf("_creditnotice", "_creditbase", "_creditrule")

    fun withoutNotices(cookies: Map<String, String>): Map<String, String> =
        cookies.filterKeys { key -> notices.none { key.endsWith(it) } }

    /** 只接受本次响应中同一前缀、同一 UID、唯一登录规则明确标注的里程增量。 */
    fun loginMileage(identity: DiscuzPage.Identity, headers: Map<String, List<String>>): Long? {
        val definitions = identity.creditNames?.split(',')?.map { it.split('|') } ?: return null
        val slot = definitions.singleOrNull { it.getOrNull(1) == "里程" }?.first()?.toIntOrNull()
            ?.takeIf { it in 1..8 } ?: return null
        if (definitions.count { it.first().toIntOrNull() == slot } != 1) return null
        val fresh = DiscuzPage.mergeCookies(emptyMap(), headers)
        val notice = fresh.entries.singleOrNull { it.key.endsWith("_creditnotice") } ?: return null
        val prefix = notice.key.removeSuffix("creditnotice")
        val rule = fresh[prefix + "creditrule"] ?: return null
        val reason = try {
            URLDecoder.decode(rule, "UTF-8").trim()
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (reason !in setOf("每天登录", "每天登錄", "每日登录", "每日登錄", "每天登入", "每日登入")) return null
        val fields = notice.value.split('D')
        if (fields.size != 10 || fields.last() != identity.uid) return null
        return fields[slot].toLongOrNull()?.takeIf { it > 0 }
    }
}
