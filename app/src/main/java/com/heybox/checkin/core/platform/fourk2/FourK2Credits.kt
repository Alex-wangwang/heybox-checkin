package com.heybox.checkin.core.platform.fourk2

import com.heybox.checkin.core.platform.discuz.DiscuzMarkup
import com.heybox.checkin.core.platform.discuz.DiscuzPage
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

/** 4k2「我的积分」只列最近十条。被其他收入挤出时，才看「系统奖励」的最后奖励时间。 */
internal object FourK2Credits {
    enum class Status { CONFIRMED, MISSING, CONFLICT }
    data class Overview(val status: Status, val money: Long?)

    private val detail = listOf("操作", "积分变更", "详情", "变更时间")
    private val rules = listOf("动作名称", "总次数", "周期次数", "积分", "金钱", "贡献", "最后奖励时间")
    private val timestamp = DateTimeFormatter.ofPattern("uuuu-M-d H:mm[:ss]", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)
    private val whitespace = Regex("""[\s\u00a0\u3000]+""")
    private val moneyRow = Regex("""金钱[:：](-?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+))""")

    private fun date(text: String): LocalDate? = try {
        LocalDateTime.parse(text, timestamp).toLocalDate()
    } catch (_: DateTimeParseException) {
        null
    }

    fun read(body: String, day: LocalDate, systemLog: Boolean = false): Overview {
        val balances = mutableSetOf<Long?>()
        val evidence = mutableListOf<Boolean>()
        val columns = if (systemLog) rules else detail
        val stack = mutableListOf<Element>()
        var offset = 0
        for (token in DiscuzMarkup.tokens.findAll(body)) {
            val parent = stack.lastOrNull()
            if (parent != null && !parent.hidden) parent.text?.append(body, offset, token.range.first)
            offset = token.range.last + 1
            val tag = token.groups[3]?.value?.lowercase() ?: continue
            if (token.groupValues[2] == "/") {
                val closing = stack.indexOfLast { it.tag == tag }
                if (closing < 0) continue
                val complete = closing == stack.lastIndex
                while (stack.lastIndex > closing) stack.removeAt(stack.lastIndex)
                val element = stack.removeAt(closing)
                if (!complete || element.hidden) continue
                when (tag) {
                    "li" -> if (stack.lastOrNull()?.overview == true) {
                        val text = element.value().replace(" ", "")
                        if (text.startsWith("金钱:") || text.startsWith("金钱：")) {
                            balances += moneyRow.matchEntire(text)?.groupValues?.get(1)?.replace(",", "")?.toLongOrNull()
                        }
                    }
                    "td", "th" -> stack.lastOrNull()?.cells?.add(element.value())
                    "tr" -> element.cells?.let { row -> element.table?.add(row) }
                    "table" -> {
                        val rows = element.table ?: continue
                        if (rows.firstOrNull() != columns) continue
                        for (row in rows.drop(1)) {
                            if (row.size != columns.size) continue
                            if (systemLog) {
                                if (row[0] != "每天登录" || date(row.last()) != day) continue
                                evidence += row[2] == "1" && row[4] in setOf("1", "+1")
                            } else {
                                if (row[2] != "每天登录" || date(row.last()) != day) continue
                                evidence += row[0] == "积分规则" && row[1].replace(" ", "") == "金钱+1"
                            }
                        }
                    }
                }
                continue
            }
            if (tag in DiscuzMarkup.voidTags) continue
            val attrs = DiscuzMarkup.attributes(token.groupValues[4])
            val classes = DiscuzMarkup.classes(attrs)
            val hidden = parent?.hidden == true || DiscuzMarkup.excluded(tag, attrs, classes) ||
                classes.any { it in ignoredClasses } || tag in ignoredTags ||
                tag == "table" && parent?.table != null || tag == "ul" && parent?.text != null
            val main = parent?.main == true || parent?.content == true && "mn" in classes
            val table = when {
                !main || hidden -> null
                tag == "table" -> if ("dt" in classes) mutableListOf() else null
                else -> parent?.table
            }
            val text = when {
                hidden -> null
                tag == "li" && parent?.overview == true -> StringBuilder()
                (tag == "td" || tag == "th") && parent?.cells != null -> StringBuilder()
                else -> parent?.text
            }
            stack += Element(
                tag, hidden, parent?.content == true || attrs["id"] == "ct", main,
                overview = main && !hidden && tag == "ul" && "creditl" in classes,
                table = table,
                cells = if (tag == "tr" && table != null) mutableListOf() else null,
                text = text,
            )
        }
        val status = when {
            evidence.isEmpty() -> Status.MISSING
            evidence.singleOrNull() == true -> Status.CONFIRMED
            else -> Status.CONFLICT
        }
        return Overview(status, balances.singleOrNull())
    }

    private val ignoredTags = setOf("header", "footer", "nav")
    private val ignoredClasses = setOf("menu", "example", "hidden")

    /** 只保留 #ct .mn 下的余额行与各表格的独立单元格，不拼接不同记录。 */
    private class Element(
        val tag: String,
        val hidden: Boolean,
        val content: Boolean,
        val main: Boolean,
        val overview: Boolean,
        val table: MutableList<List<String>>?,
        val cells: MutableList<String>?,
        val text: StringBuilder?,
    ) {
        fun value(): String = whitespace.replace(DiscuzPage.decodeEntities(text?.toString().orEmpty()), " ").trim()
    }
}
