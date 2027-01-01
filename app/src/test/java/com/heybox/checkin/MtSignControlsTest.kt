package com.heybox.checkin

import com.heybox.checkin.core.platform.mt.MtSignControls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MtSignControlsTest {
    private val visited = "<span class='btn btnvisted'></span>"
    private val ranking = "<div class='paiming cl'><div class='font'>您的签到排名：123</div></div>"
    private val dailyLink = "<a class='btn J_chkitot' id='JD_sign' " +
        "href='plugin.php?id=k_misign:sign&operation=qiandao&formhash=a1b2c3d4&format=empty'></a>"
    private val unsignedNotice = "<div class='paiming cl'><div class='font'>您今天还没有签到</div></div>"

    private fun labels(html: String) = MtSignControls.read(html).labels

    private fun area(content: String): String =
        "<div class='lineB'><div class='qdleft'>$content</div></div>"

    @Test
    fun `只有同区的空每日链接和个人未签提示可以组成未签图形证据`() {
        val link = dailyLink.replace("btn J_chkitot", "J_chkitot  btn").replace("&", "&amp;")
        val notice = unsignedNotice.replace("没有签到", "没&nbsp;有&#31614;到")
        val evidence = MtSignControls.read(area(notice + link + "<a class='btn'>补签</a>"))
        assertTrue(evidence.unsignedGraphic)
        assertFalse(evidence.signedGraphic)
        assertFalse(evidence.conflicting)
        assertTrue(evidence.labels.isEmpty())
        for (html in listOf(
            area(dailyLink), area(unsignedNotice), area(dailyLink) + area(unsignedNotice),
            area(dailyLink + area(unsignedNotice)), area(dailyLink + "<div>$unsignedNotice</div>"),
            area("<div>$dailyLink</div>" + unsignedNotice), area(dailyLink + unsignedNotice).removeSuffix("</div></div>"),
            area(dailyLink + unsignedNotice).replace("qdleft", "qdright"),
            area(dailyLink + unsignedNotice).replace("lineB", "lineBefore"),
            area(dailyLink + unsignedNotice.replace("paiming", "paiming-example")),
            area(dailyLink + unsignedNotice.replace("font", "font-other")),
            area(dailyLink + unsignedNotice.replace("您今天", "如果您今天")),
            area(dailyLink + unsignedNotice.replace("签到", "签到，点击补签")),
            area(dailyLink + unsignedNotice.replace("签到", "<span hidden>签到</span>")),
        )) assertFalse(html, MtSignControls.read(html).unsignedGraphic)
    }

    @Test
    fun `未签图标不接受补签或站外链接及冲突参数`() {
        for (link in listOf(
            dailyLink.replace("JD_sign", "JD_sign_extra"), dailyLink.replace("J_chkitot", "J_chkitot2"),
            dailyLink.replace("J_chkitot", "J_chkitot example"), dailyLink.replace("qiandao", "buqian"),
            dailyLink.replace("plugin.php", "https://example.invalid/plugin.php"),
            dailyLink.replace("k_misign:sign", "another:sign"), dailyLink.replace("empty", "example"),
            dailyLink.replace("qiandao", "qiandao&operation=buqian"), dailyLink.replace("a1b2c3d4", "different"),
            dailyLink.replace("a1b2c3d4", ""), dailyLink.replace("</a>", "<i hidden>补签</i></a>"),
            dailyLink.replace("</a>", "补签</a>"), dailyLink.replace("</a>", ""),
        )) assertFalse(link, MtSignControls.read(area(link + unsignedNotice), "a1b2c3d4").unsignedGraphic)
    }

    @Test
    fun `帮助示例隐藏或禁用控件中的未签证据不参与配对`() {
        for (attr in listOf("hidden", "aria-hidden='true'", "style='display:none'", "disabled", "aria-disabled='true'")) {
            for (html in listOf(
                area(dailyLink.replace("<a ", "<a $attr ") + unsignedNotice),
                area(dailyLink + unsignedNotice.replaceFirst("<div", "<div $attr")),
                area(dailyLink + unsignedNotice.replace("class='font'", "class='font' $attr")),
                "<div $attr>" + area(dailyLink + unsignedNotice) + "</div>",
            )) assertFalse(html, MtSignControls.read(html).unsignedGraphic)
        }
        val example = area(dailyLink + unsignedNotice)
        for (html in listOf(
            "<template><template></template>$example</template>", "<div class='help'>$example</div>",
            "<!-- $example -->", "<script>var example = \"$example\";</script>",
        )) assertFalse(html, MtSignControls.read(html).unsignedGraphic)
    }

    @Test
    fun `图形状态须由同区的空按钮和个人签到排名共同确认`() {
        val evidence = MtSignControls.read(area(
            "<span class=' btnvisted  btn '> </span>" +
                ranking.replace("：123", "&nbsp;: &#49;23") + "<a class='btn'>补签</a>",
        ))
        assertTrue(evidence.signedGraphic)
        assertTrue(evidence.labels.isEmpty())
        for (html in listOf(
            area(visited), area(ranking), area(visited) + area(ranking),
            area(visited + area(ranking)), area(visited + "<div>$ranking</div>"),
            area(visited + ranking).replace("qdleft", "qdright"),
            area(visited + ranking).replace("lineB", "lineBefore"),
            area(visited + ranking).removeSuffix("</div></div>"),
            area(visited + ranking.replace("您的签到排名", "今日签到排名")),
            area(visited + ranking.replace("123", "0")),
            area(visited + ranking.replace("123", "123 人已补签")),
            area(visited + ranking.replace("paiming", "paiming-example")),
            area(visited + ranking.replace("font", "font-other")),
        )) assertFalse(html, MtSignControls.read(html).signedGraphic)
    }

    @Test
    fun `隐藏或帮助中的图形按钮及排名都不采信`() {
        for (attr in listOf("hidden", "aria-hidden='true'", "style='display:none'", "style='visibility: hidden'")) {
            for (html in listOf(
                area(visited.replace("<span", "<span $attr") + ranking),
                area(visited + ranking.replaceFirst("<div", "<div $attr")),
                area(visited + ranking.replace("class='font'", "class='font' $attr")),
                "<div $attr>" + area(visited + ranking) + "</div>",
            )) assertFalse(html, MtSignControls.read(html).signedGraphic)
        }
        val graphic = area(visited + ranking)
        for (html in listOf(
            "<template><template></template>$graphic</template>", "<div class='help'>$graphic</div>",
            "<!-- $graphic -->", "<script>var example = \"$graphic\";</script>",
        )) assertFalse(html, MtSignControls.read(html).signedGraphic)
    }

    @Test
    fun `普通空元素近似类及带子节点的图标不作已签依据`() {
        for (control in listOf(
            "<span class='btn'></span>", "<span class='btnvisted'></span>",
            "<span class='btn btnvisted-more'></span>", "<a class='btn btnvisted'></a>",
            "<span class='btn btnvisted'>补签</span>", "<span class='btn btnvisted'><i hidden>补签</i></span>",
            "<span class='btn btnvisted'>", "<span title=\" class='btn btnvisted'\"></span>",
        )) assertFalse(control, MtSignControls.read(area(control + ranking)).signedGraphic)
    }

    @Test
    fun `主签到区域按类名读取按钮且不包含兄弟排名统计`() {
        assertEquals(
            listOf("已签到"),
            labels(area(
                "<a class='btnvisted other'><span>已</span> <span>签到</span></a>" +
                    "<div class='paiming'>今日排名 12 累计签到 42 天</div>",
            )),
        )
        assertEquals(listOf("签到"), labels(area("<button class='other btn'>签到</button>")))
    }

    @Test
    fun `旧ID控件允许同名标签嵌套和内部实际按钮`() {
        assertEquals(
            listOf("已签到"),
            labels("<div id='midaben_sign'><div><span>已</span><span>签到</span></div></div>"),
        )
        val labels = labels(
            "<div id='JD_sign'><div><a><em>立即</em>签到</a></div><p>累计 42 天</p></div>",
        )
        assertTrue("立即签到" in labels)
    }

    @Test
    fun `相同按钮类在其他区域或反向祖先关系中不提供状态`() {
        for (html in listOf(
            "<a class='btn'>签到</a>",
            "<div class='qdleft'><a class='btn'>签到</a></div>",
            "<div class='qdleft'><div class='lineB'><a class='btn'>签到</a></div></div>",
            area("<a class='btn-example'>签到</a>"),
            area("<div class='btn'>签到</div>"),
        )) assertTrue(html, labels(html).isEmpty())
    }

    @Test
    fun `隐藏或示例祖先及补签按钮不能提供主签到状态`() {
        for (wrapper in listOf(
            "<div hidden>", "<div hidden='false'>", "<div aria-hidden='true'>",
            "<div style='color:red; display : none !important'>",
            "<div style='display:/**/none'>", "<div style='visibility:hidden'>",
            "<div class='help'>", "<aside>", "<blockquote>", "<code>",
            "<pre>", "<template>", "<noscript>",
        )) {
            val name = Regex("<[A-Za-z]+").find(wrapper)!!.value.drop(1)
            assertTrue(wrapper, labels(
                area("$wrapper<a class='btn'>签到</a></$name>"),
            ).isEmpty())
        }
        assertTrue(labels(area("<a class='btn'>补<span>签到</span></a>")).isEmpty())
        assertTrue(labels(area("<a class='btnvisted'>已补签</a>")).isEmpty())
        assertTrue(labels(area("<a class='btn'>签到帮助</a>")).isEmpty())
    }

    @Test
    fun `注释和原始文本中的伪造控件不参与HTML栈`() {
        val fake = area("<a class='btn'>签到</a>")
        for (html in listOf(
            "<!-- $fake -->", "<script>var example = \"$fake\";</script>",
            "<style>/* $fake */</style>", "<textarea>$fake</textarea>",
        )) assertTrue(labels(html).isEmpty())
        assertEquals(listOf("已签到"), labels(
            "<script>var example = \"$fake\";</script>" + area("<a class='btnvisted'>已签到</a>"),
        ))
    }

    @Test
    fun `属性引号中的大于号或伪造属性不改变范围`() {
        assertEquals(listOf("已签到"), labels(area(
            "<a title='x > y' class='btnvisted'>已签到</a>",
        )))
        assertTrue(labels("<div title=\" id='JD_sign'\">签到</div>").isEmpty())
        assertTrue(labels(area("<a title=\" class='btn'\">签到</a>")).isEmpty())
    }

    @Test
    fun `标签中的实体和布局空白被规范化但展示HTML不再次解析`() {
        assertEquals(listOf("已签到"), labels(area(
            "<a class='btnvisted'>已&nbsp;<span>&#x7b7e;</span>&#21040;</a>",
        )))
        assertEquals(listOf("&lt;span&gt;签到&lt;/span&gt;"), labels(area(
            "<a class='btn'>&amp;lt;span&amp;gt;签到&amp;lt;/span&amp;gt;</a>",
        )))
    }

    @Test
    fun `冲突标签全部保留供调用方拒绝不猜状态`() {
        assertEquals(listOf("签到", "已签到"), labels(area(
            "<a class='btn'>签到</a><a class='btnvisted'>已签到</a>",
        )))
        assertTrue(labels("<div id='JD_sign'>签到").isEmpty())
    }
}
