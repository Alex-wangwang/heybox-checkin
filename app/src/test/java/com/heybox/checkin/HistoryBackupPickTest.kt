package com.heybox.checkin

import com.heybox.checkin.data.HistoryBackup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动备份「写哪一份」的挑选规则。
 *
 * 背景：卸载重装后旧文件的归属标记被系统清掉，App 查不到它们，
 * 于是每次写都在目录里新建一份，最后撞满唯一名、整个备份写不进去。
 * 挑选规则定死：精确名优先，没有精确名就覆盖自己写的最新那份。
 */
class HistoryBackupPickTest {

    private fun row(id: Long, name: String, modified: Long) = HistoryBackup.BackupRow(
        id = id,
        name = name,
        modified = modified,
    )

    @Test
    fun 精确名优先于更新的其他文件() {
        val exact = row(1, "盒签备份.json", 100)
        val newer = row(2, "盒签备份-ab12cd34.json", 900)
        assertEquals(exact, HistoryBackup.pickBackup(exact, listOf(newer)))
    }

    @Test
    fun 没有精确名就取最新的一份() {
        val older = row(1, "盒签备份-aaaaaaaa.json", 100)
        val newer = row(2, "盒签备份-bbbbbbbb.json", 900)
        assertEquals(newer, HistoryBackup.pickBackup(null, listOf(older, newer)))
    }

    @Test
    fun 一份都没有就返回空() {
        assertNull(HistoryBackup.pickBackup(null, emptyList()))
    }

    @Test
    fun 撞名时的备用名字带随机后缀() {
        val name = HistoryBackup.uniqueName()
        assertTrue(name.startsWith("盒签备份-"))
        assertTrue(name.endsWith(".json"))
        assertNotEquals(name, HistoryBackup.uniqueName())
    }

    @Test
    fun 清理只删自己拥有的那几份() {
        // 卸载重装留下的旧文件归属标记已被清空，那些行里的历史是恢复提示唯一的来源，
        // 删了就再也回不来了——所以删除条件里必须带归属标记这一条。
        val selection = HistoryBackup.otherBackupsSelection()
        assertTrue("删除条件里没有归属标记", selection.contains("owner_package_name=?"))
        assertTrue("删除条件里没有排除保留的那一份", selection.contains("_id!=?"))
        assertTrue("删除条件没有限制在备份目录里", selection.contains("relative_path=?"))

        val args = HistoryBackup.otherBackupsArgs("com.heybox.checkin", 42L)
        assertEquals(4, args.size)
        assertEquals("com.heybox.checkin", args[2])
        assertEquals("42", args[3])
    }
}
