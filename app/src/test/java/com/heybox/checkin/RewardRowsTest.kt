package com.heybox.checkin

import com.heybox.checkin.data.Platform
import com.heybox.checkin.data.RunRecord
import com.heybox.checkin.ui.DayState
import com.heybox.checkin.ui.RewardRows
import com.heybox.checkin.ui.WeekCell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 记录页日历点开某一天时，各平台的奖励明细。
 *
 * 小黑盒的收益走顶层三个 delta，别的平台走 `rewards` 字典——
 * 之前日历弹窗只认前者，所以别的平台只有一行摘要。
 */
class RewardRowsTest {

    private fun cell(
        platform: Platform = Platform.HEYBOX,
        expDelta: Long? = null,
        coinDelta: Long = 0L,
        batteryDelta: Long? = null,
        summary: String? = null,
        rewards: Map<String, Long> = emptyMap(),
        error: String? = null,
    ) = WeekCell(
        monthDay = "12/15",
        monthLabel = "12月",
        weekday = "二",
        state = DayState.DONE,
        today = false,
        time = "09:10",
        executed = true,
        expDelta = expDelta,
        coinDelta = coinDelta,
        coin = 0L,
        batteryDelta = batteryDelta,
        error = error,
        summary = summary,
        platform = platform,
        rewards = rewards,
    )

    @Test
    fun 社区金钱奖励和余额分开展示() {
        val day = cell(Platform.FOURK2, rewards = mapOf("money_add" to 1L, "money_balance" to 0L), summary = "今日已签到")
        assertEquals(listOf("每天登录 · 金钱 +1", "金钱余额 0"), RewardRows.lines(Platform.FOURK2, day).map { it.text })
    }

    @Test
    fun 知道漫画只展示当日个人记录确认的积分() {
        val day = cell(
            Platform.ZHIDAO,
            rewards = mapOf("points_add" to 7L, "points" to 261L, "days" to 35L),
            summary = "知道漫画 今日已签到 · 积分 +7\n附加说明",
        )
        assertEquals(listOf("积分 +7", "附加说明"), RewardRows.lines(Platform.ZHIDAO, day).map { it.text })
        val unconfirmed = cell(Platform.ZHIDAO, summary = "个人签到记录尚未确认", rewards = mapOf("points" to 261L))
        assertEquals(listOf("个人签到记录尚未确认"), RewardRows.lines(Platform.ZHIDAO, unconfirmed).map { it.text })
    }

    @Test
    fun `老司机论坛余额和当日奖励分开展示且重复执行不丢失奖励`() {
        val first = RunRecord.fromPlatform(
            at = 1L, platform = Platform.JAVBUS, success = true,
            summary = "老司机论坛 今日已访问 · 里程 +1 · 里程余额 10",
            rewards = mapOf("mileage_add" to 1L, "mileage_balance" to 10L), balance = 10L,
        )
        val next = first.copy(
            summary = "老司机论坛 今日已访问 · 里程余额 12 · 金钱余额 0",
            rewards = mapOf("mileage_balance" to 12L, "money_balance" to 0L), balance = 12L,
        )
        fun lines(record: RunRecord) = RewardRows.lines(
            Platform.JAVBUS, cell(Platform.JAVBUS, rewards = record.rewards, summary = record.summary),
        ).map { it.text }
        assertEquals(listOf("里程余额 12", "金钱余额 0"), lines(next))
        assertEquals(listOf("里程 +1", "里程余额 12", "金钱余额 0"), lines(first.withAnotherRun(next)))
    }

    @Test
    fun `MT论坛积分明细保留累计天数而不是连签`() {
        val lines = RewardRows.lines(
            Platform.MT,
            cell(
                platform = Platform.MT,
                rewards = mapOf("signed" to 1L, "points" to 2L, "days" to 42L),
                summary = "MT论坛 签到成功 · 积分 +2 · 累计签到 42 天\n附加说明",
            ),
        )

        assertEquals(listOf("积分 +2", "累计签到 42 天", "附加说明"), lines.map { it.text })
        assertTrue(lines.none { it.text.contains("连签") })
    }

    @Test
    fun `MT论坛只有签到结果时保留摘要不虚构积分`() {
        val lines = RewardRows.lines(
            Platform.MT,
            cell(
                platform = Platform.MT,
                rewards = mapOf("signed" to 1L),
                summary = "MT论坛 今日已签到",
            ),
        )

        assertEquals(listOf("MT论坛 今日已签到"), lines.map { it.text })
    }

    @Test
    fun `小黑盒走顶层的三个 delta`() {
        val rows = RewardRows.rows(
            Platform.HEYBOX,
            cell(expDelta = 90, coinDelta = 300, batteryDelta = 1),
        )
        assertEquals(listOf("经验 +90", "H币 +300", "电池 +1"), rows)
    }

    @Test
    fun `B 站显示经验和投币`() {
        val rows = RewardRows.rows(
            Platform.BILIBILI,
            cell(platform = Platform.BILIBILI, rewards = mapOf("exp" to 15L, "coin" to 2L)),
        )
        assertEquals(listOf("经验 +15", "投币 2"), rows)
    }

    @Test
    fun `贴吧显示签到的吧数`() {
        val rows = RewardRows.rows(
            Platform.TIEBA,
            cell(platform = Platform.TIEBA, rewards = mapOf("forums" to 28L)),
        )
        assertEquals(listOf("签到 28 个吧"), rows)
    }

    @Test
    fun `网易云显示成长值和云贝`() {
        val rows = RewardRows.rows(
            Platform.NETEASE,
            cell(platform = Platform.NETEASE, rewards = mapOf("point" to 2L, "yunbei" to 100L)),
        )
        assertEquals(listOf("成长值 +2", "云贝 +100"), rows)
    }

    @Test
    fun `网易云摘要里的黑胶乐签不会被明细吃掉`() {
        val lines = RewardRows.lines(
            Platform.NETEASE,
            cell(
                platform = Platform.NETEASE,
                summary = "成长值 +2 · 云贝 +5 · 黑胶乐签已签",
                rewards = mapOf("point" to 2L, "yunbei" to 5L),
            ),
        )
        assertEquals(
            listOf(
                RewardRows.Line("成长值 +2", true),
                RewardRows.Line("云贝 +5", true),
                RewardRows.Line("黑胶乐签已签", false),
            ),
            lines,
        )
    }

    @Test
    fun `米游社显示角色和米游币`() {
        val rows = RewardRows.rows(
            Platform.MIHOYO,
            cell(
                platform = Platform.MIHOYO,
                rewards = mapOf("signed" to 4L, "roles" to 6L, "bbs_points" to 50L),
            ),
        )
        assertEquals(listOf("签到 4 个角色", "绑定 6 个角色", "米游币 +50"), rows)
    }

    @Test
    fun `森空岛显示角色`() {
        val rows = RewardRows.rows(
            Platform.SKLAND,
            cell(platform = Platform.SKLAND, rewards = mapOf("signed" to 1L, "roles" to 3L)),
        )
        assertEquals(listOf("签到 1 个角色", "绑定 3 个角色"), rows)
    }

    @Test
    fun `库街区显示签到的游戏数`() {
        val rows = RewardRows.rows(
            Platform.KURO,
            cell(platform = Platform.KURO, rewards = mapOf("signed" to 2L)),
        )
        assertEquals(listOf("签到 2 个游戏"), rows)
    }

    @Test
    fun `杉果显示果豆`() {
        val rows = RewardRows.rows(
            Platform.SONKWO,
            cell(platform = Platform.SONKWO, rewards = mapOf("beans" to 30L)),
        )
        assertEquals(listOf("果豆 +30"), rows)
    }

    @Test
    fun `微博显示签到的超话和关注的数量`() {
        val rows = RewardRows.rows(
            Platform.WEIBO,
            cell(platform = Platform.WEIBO, rewards = mapOf("signed" to 3L, "topics" to 5L)),
        )
        assertEquals(listOf("签到 3 个超话", "关注 5 个超话"), rows)
    }

    @Test
    fun `天翼云盘只列空间奖励，容量与签到次数不单列`() {
        val rows = RewardRows.rows(
            Platform.CLOUD189,
            cell(
                platform = Platform.CLOUD189,
                rewards = mapOf("signed" to 1L, "bonus" to 30L, "capacity" to 10_240L),
            ),
        )
        assertEquals(listOf("空间 +30 MB"), rows)
    }

    @Test
    fun `天翼云盘新签那天首行与明细重复，只留明细`() {
        val lines = RewardRows.lines(
            Platform.CLOUD189,
            cell(
                platform = Platform.CLOUD189,
                rewards = mapOf("signed" to 1L, "bonus" to 30L),
                summary = "天翼云盘 签到成功 +30 MB",
            ),
        )
        assertEquals(listOf("空间 +30 MB"), lines.map { it.text })
    }

    @Test
    fun `天翼云盘已签过的那天没有明细，摘要要留着`() {
        // 已签过时不记 bonus，明细是空的：首行「今日已签到」不能跟着被去掉
        val lines = RewardRows.lines(
            Platform.CLOUD189,
            cell(platform = Platform.CLOUD189, rewards = mapOf("signed" to 1L), summary = "天翼云盘 今日已签到"),
        )
        assertEquals(listOf("天翼云盘 今日已签到"), lines.map { it.text })
    }

    @Test
    fun `什么值得买显示积分和金币`() {
        val rows = RewardRows.rows(
            Platform.SMZDM,
            cell(
                platform = Platform.SMZDM,
                rewards = mapOf(
                    "points_add" to 5L,
                    "days" to 6L,
                    "gold" to 1234L,
                    "silver" to 56L,
                    "cards" to 1L,
                ),
            ),
        )
        assertEquals(listOf("积分 +5", "连签 6 天", "金币余额 1234", "碎银余额 56", "补签卡 1"), rows)
    }

    @Test
    fun `摘要首行和明细重复时不重复显示`() {
        // B 站的首行就是「经验 +15 · 投币 2」，第二行才是失败原因
        val lines = RewardRows.lines(
            Platform.BILIBILI,
            cell(
                platform = Platform.BILIBILI,
                rewards = mapOf("exp" to 15L),
                summary = "经验 +15 · 投币 2\n漫画签到失败：返回异常",
            ),
        )
        assertEquals(listOf("经验 +15", "漫画签到失败：返回异常"), lines.map { it.text })
    }

    @Test
    fun `摘要里有明细之外的信息时整段显示`() {
        // 贴吧的首行带着失败数与屏蔽数，明细行反而是重复的
        val lines = RewardRows.lines(
            Platform.TIEBA,
            cell(
                platform = Platform.TIEBA,
                rewards = mapOf("forums" to 28L),
                summary = "28 个吧已签到 · 2 个失败 · 1 个被屏蔽\n关注 40 个吧，本次签到前 30 个",
            ),
        )
        assertEquals(
            listOf("28 个吧已签到 · 2 个失败 · 1 个被屏蔽", "关注 40 个吧，本次签到前 30 个"),
            lines.map { it.text },
        )
    }

    @Test
    fun `米游社明细与摘要都要`() {
        // 摘要首行是游戏名单，明细是数量，两个都要
        val lines = RewardRows.lines(
            Platform.MIHOYO,
            cell(
                platform = Platform.MIHOYO,
                rewards = mapOf("signed" to 4L),
                summary = "原神 1/1 · 崩铁 1/1",
            ),
        )
        assertEquals(listOf("签到 4 个角色", "原神 1/1 · 崩铁 1/1"), lines.map { it.text })
    }

    @Test
    fun `微博有失败时首行要留`() {
        val lines = RewardRows.lines(
            Platform.WEIBO,
            cell(
                platform = Platform.WEIBO,
                rewards = mapOf("signed" to 3L, "topics" to 5L),
                summary = "微博 超话 3/5，1 个失败",
            ),
        )
        assertEquals(
            listOf("签到 3 个超话", "关注 5 个超话", "微博 超话 3/5，1 个失败"),
            lines.map { it.text },
        )
    }

    @Test
    fun `老记录没有 rewards 时退回摘要`() {
        val old = cell(platform = Platform.BILIBILI, summary = "经验 +15")
        assertTrue(RewardRows.rows(Platform.BILIBILI, old).isEmpty())
        assertEquals(listOf("经验 +15"), RewardRows.lines(Platform.BILIBILI, old).map { it.text })
    }

    @Test
    fun `同日再跑一次不会把第一次的奖励挤掉`() {
        val first = RunRecord.fromPlatform(
            at = 1_797_000_000_000L,
            platform = Platform.BILIBILI,
            success = true,
            summary = "经验 +15 · 投币 2",
            rewards = mapOf("exp" to 15L, "coin" to 2L),
        )
        // 第二次没投币
        val second = RunRecord.fromPlatform(
            at = 1_797_000_100_000L,
            platform = Platform.BILIBILI,
            success = true,
            summary = "经验 +15",
            rewards = mapOf("exp" to 15L),
        )
        val merged = first.withAnotherRun(second)
        assertEquals(2L, merged.rewards["coin"])
        assertEquals(15L, merged.rewards["exp"])
    }

    @Test
    fun `只是刷新余额时奖励沿用已经记下的那份`() {
        val first = RunRecord.fromPlatform(
            at = 1_797_000_000_000L,
            platform = Platform.SONKWO,
            success = true,
            summary = "杉果 果豆 +30",
            rewards = mapOf("signed" to 1L, "beans" to 30L),
        )
        val refreshed = RunRecord.fromPlatform(
            at = 1_797_000_100_000L,
            platform = Platform.SONKWO,
            success = true,
            summary = "杉果 今日已签到",
        )
        val merged = first.withBalanceOnly(refreshed)
        assertEquals(30L, merged.rewards["beans"])
    }
}
