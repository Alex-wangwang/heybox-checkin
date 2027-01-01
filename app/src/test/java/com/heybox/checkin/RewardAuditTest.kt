package com.heybox.checkin

import com.heybox.checkin.data.AccountEntry
import com.heybox.checkin.data.AccountRef
import com.heybox.checkin.data.Platform
import com.heybox.checkin.data.RunRecord
import com.heybox.checkin.data.canAuditReward
import com.heybox.checkin.data.reconcileRecord
import com.heybox.checkin.data.rewardAuditReport
import com.heybox.checkin.data.unpaidStreak
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class RewardAuditTest {

    private fun at(daysAgo: Int, hour: Int = 9): Long = Calendar.getInstance().apply {
        // 月内汇总场景固定在月中，不让运行当天恰为月初时把昨天归到上个月。
        clear()
        set(2027, Calendar.JANUARY, 15, hour, 10, 0)
        add(Calendar.DAY_OF_YEAR, -daysAgo)
    }.timeInMillis

    private fun record(
        daysAgo: Int,
        platform: Platform,
        rewards: Map<String, Long>,
        signed: Boolean = true,
        unpaid: Boolean = false,
        summary: String = "签到成功",
    ) = RunRecord.fromPlatform(
        at = at(daysAgo),
        platform = platform,
        success = signed,
        summary = summary,
        rewards = rewards,
        signUnpaid = unpaid,
    )

    private fun account(ref: AccountRef, label: String) = AccountEntry(
        ref = ref,
        label = label,
        platform = ref.platform,
        slot = ref.slot,
        expired = false,
        paused = false,
        hasCredentials = true,
    )

    @Test
    fun `只有四个平台能自动核对奖励`() {
        assertTrue(Platform.HEYBOX.canAuditReward())
        assertTrue(Platform.BILIBILI.canAuditReward())
        assertTrue(Platform.CLOUD189.canAuditReward())
        assertTrue(Platform.SMZDM.canAuditReward())
        assertFalse(Platform.TIEBA.canAuditReward())
        assertFalse(Platform.NETEASE.canAuditReward())
        assertFalse(Platform.SONKWO.canAuditReward())
    }

    @Test
    fun `天翼容量没有增加时标记未入账`() {
        val previous = record(1, Platform.CLOUD189, mapOf("capacity" to 10_000L), summary = "签到成功 +30 MB")
        val today = record(0, Platform.CLOUD189, mapOf("bonus" to 30L, "capacity" to 10_000L))

        val audited = reconcileRecord(Platform.CLOUD189, today, listOf(previous, today), at(0, 12))

        assertTrue(audited.signUnpaid)
        assertTrue(audited.summary.orEmpty().contains("容量未增加"))
    }

    @Test
    fun `天翼容量增加时不算未入账`() {
        val previous = record(1, Platform.CLOUD189, mapOf("capacity" to 10_000L))
        val today = record(0, Platform.CLOUD189, mapOf("bonus" to 30L, "capacity" to 10_030L))

        val audited = reconcileRecord(Platform.CLOUD189, today, listOf(previous, today), at(0, 12))

        assertFalse(audited.signUnpaid)
    }

    @Test
    fun `什么值得买积分没有增加时标记未入账`() {
        val previous = record(1, Platform.SMZDM, mapOf("points" to 100L), summary = "签到成功 · 积分 +5")
        val today = record(0, Platform.SMZDM, mapOf("points_add" to 5L, "points" to 100L))

        val audited = reconcileRecord(Platform.SMZDM, today, listOf(previous, today), at(0, 12))

        assertTrue(audited.signUnpaid)
        assertTrue(audited.summary.orEmpty().contains("积分未入账"))
    }

    @Test
    fun `没有前一日基线时不判未入账`() {
        val today = record(0, Platform.SMZDM, mapOf("points_add" to 5L, "points" to 100L))
        val audited = reconcileRecord(Platform.SMZDM, today, listOf(today), at(0, 12))
        assertFalse(audited.signUnpaid)
    }

    @Test
    fun `余额后来补上时撤销未入账`() {
        val previous = record(1, Platform.SMZDM, mapOf("points" to 100L))
        val today = record(
            0,
            Platform.SMZDM,
            mapOf("points_add" to 5L, "points" to 105L),
            unpaid = true,
            summary = "签到成功 · 积分 +5 · 积分未入账",
        )

        val audited = reconcileRecord(Platform.SMZDM, today, listOf(previous, today), at(0, 12))

        assertFalse(audited.signUnpaid)
        assertFalse(audited.summary.orEmpty().contains("积分未入账"))
    }

    @Test
    fun `连续未入账天数从最近一天往前数`() {
        val history = listOf(
            record(3, Platform.HEYBOX, emptyMap(), unpaid = true),
            record(2, Platform.HEYBOX, emptyMap(), unpaid = true),
            record(1, Platform.HEYBOX, emptyMap(), unpaid = true),
            record(0, Platform.HEYBOX, emptyMap(), unpaid = true),
        )
        assertEquals(4, unpaidStreak(history, at(0, 12)))
    }

    @Test
    fun `今天还没记录时不打断连续未入账`() {
        val history = listOf(
            record(2, Platform.HEYBOX, emptyMap(), unpaid = true),
            record(1, Platform.HEYBOX, emptyMap(), unpaid = true),
        )
        assertEquals(2, unpaidStreak(history, at(0, 12)))
    }

    @Test
    fun `中间缺记录就中断连续`() {
        val history = listOf(
            record(3, Platform.HEYBOX, emptyMap(), unpaid = true),
            record(1, Platform.HEYBOX, emptyMap(), unpaid = true),
        )
        assertEquals(1, unpaidStreak(history, at(0, 12)))
    }

    @Test
    fun `对账报告按账号汇总本月未入账与可核对账号`() {
        val heybox = account(AccountRef.heybox(0), "夜航")
        val tieba = account(AccountRef(Platform.TIEBA, 0), "贴吧号")
        val histories = mapOf(
            heybox.ref to listOf(
                record(1, Platform.HEYBOX, emptyMap(), unpaid = true),
                record(0, Platform.HEYBOX, emptyMap()),
            ),
            tieba.ref to listOf(record(0, Platform.TIEBA, mapOf("forums" to 3L))),
        )

        val report = rewardAuditReport(listOf(heybox, tieba), histories, at(0, 12))

        assertEquals(3, report.signedDays)
        assertEquals(1, report.unpaidDays)
        assertEquals(1, report.auditableAccounts)
        assertEquals(1, report.issueAccounts)
        assertTrue(report.hasIssue)
    }

    @Test
    fun `跨年后的月初对账只统计本月记录`() {
        val now = Calendar.getInstance().apply {
            clear()
            set(2027, Calendar.JANUARY, 1, 12, 0, 0)
        }
        val previousDay = (now.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, -1)
        }.timeInMillis
        val entry = account(AccountRef.heybox(0), "账号")
        val histories = mapOf(entry.ref to listOf(
            record(0, Platform.HEYBOX, emptyMap(), unpaid = true).copy(at = previousDay),
            record(0, Platform.HEYBOX, emptyMap()).copy(at = now.timeInMillis),
        ))

        val report = rewardAuditReport(listOf(entry), histories, now.timeInMillis)

        assertEquals(1, report.signedDays)
        assertEquals(0, report.unpaidDays)
        assertEquals(0, report.issueAccounts)
        assertFalse(report.hasIssue)
    }
}
