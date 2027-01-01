package com.heybox.checkin

import com.heybox.checkin.data.MigrationAccount
import com.heybox.checkin.data.MigrationHeyboxCredential
import com.heybox.checkin.data.MigrationPackage
import com.heybox.checkin.data.MigrationPayload
import com.heybox.checkin.data.MigrationPush
import com.heybox.checkin.data.MigrationSettings
import com.heybox.checkin.data.Platform
import com.heybox.checkin.data.PlatformOptions
import com.heybox.checkin.data.PushKind
import com.heybox.checkin.data.RunRecord
import java.util.Calendar
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationPackageTest {

    private fun at(day: Int, hour: Int = 9): Long =
        Calendar.getInstance().apply {
            clear()
            set(2026, 11, day, hour, 10)
        }.timeInMillis

    private fun heyboxRecord(day: Int) = RunRecord.fromPlatform(
        at = at(day),
        platform = Platform.HEYBOX,
        success = true,
        summary = "H币 +100",
        rewards = mapOf("coin" to 100L),
    )

    private fun biliRecord(day: Int) = RunRecord.fromPlatform(
        at = at(day),
        platform = Platform.BILIBILI,
        success = true,
        summary = "经验 +15",
        rewards = mapOf("exp" to 15L),
    )

    private fun heyboxAccount(
        slot: Int = 0,
        id: String = "10001",
        alias: String = "夜航",
        records: List<RunRecord> = listOf(heyboxRecord(1)),
    ) = MigrationAccount(
        platform = Platform.HEYBOX,
        slot = slot,
        accountId = id,
        displayName = null,
        alias = alias,
        paused = false,
        expiresAt = null,
        heybox = MigrationHeyboxCredential(id, "pkey-secret", "device-id", "token-id"),
        cookies = null,
        options = null,
        shares = setOf("1", "19"),
        records = records,
    )

    private fun biliAccount(
        slot: Int = 0,
        id: String = "20002",
        records: List<RunRecord> = listOf(biliRecord(1)),
    ) = MigrationAccount(
        platform = Platform.BILIBILI,
        slot = slot,
        accountId = id,
        displayName = "哔哩用户",
        alias = "B站号",
        paused = true,
        expiresAt = 1_800_000_000_000L,
        heybox = null,
        cookies = mapOf("SESSDATA" to "sess-secret", "DedeUserID" to id),
        options = PlatformOptions(share = true),
        shares = emptySet(),
        records = records,
    )

    private fun settings(
        push: List<MigrationPush> = listOf(
            MigrationPush(PushKind.WeCom, "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=abc123", null, true),
        ),
    ) = MigrationSettings(
        scheduled = true,
        startHour = 9,
        endHour = 21,
        windowBias = "early",
        hideFromRecents = true,
        appearance = "dark",
        successNotify = false,
        nightQuiet = true,
        pushDigest = true,
        push = push,
    )

    private fun payload(
        accounts: List<MigrationAccount> = listOf(heyboxAccount(), biliAccount()),
        settings: MigrationSettings = settings(),
        order: List<String> = listOf("bilibili:20002", "heybox:10001"),
        deviceIds: Map<String, String> = mapOf("mihoyo" to "mihoyo-device", "skland" to "skland-device"),
    ) = MigrationPayload(
        version = "2.7.0",
        createdAt = 1_766_000_000_000L,
        accounts = accounts,
        settings = settings,
        order = order,
        deviceIds = deviceIds,
    )

    @Test
    fun `完整迁移包往返`() {
        val original = payload()
        val text = MigrationPackage.encode(original)
        val decoded = MigrationPackage.decode(text)

        assertEquals(original, decoded)
        assertEquals(2, decoded!!.accounts.size)
        val heybox = decoded.accounts.first { it.platform == Platform.HEYBOX }
        assertEquals("pkey-secret", heybox.heybox?.pkey)
        assertEquals(setOf("1", "19"), heybox.shares)
        val bili = decoded.accounts.first { it.platform == Platform.BILIBILI }
        assertEquals("sess-secret", bili.cookies?.get("SESSDATA"))
        assertTrue(bili.options?.share == true)
        assertEquals(1_800_000_000_000L, bili.expiresAt)
        assertEquals("early", decoded.settings.windowBias)
        assertEquals(1, decoded.settings.push.size)
        assertEquals("mihoyo-device", decoded.deviceIds["mihoyo"])
        assertEquals(listOf("bilibili:20002", "heybox:10001"), decoded.order)
    }

    @Test
    fun `编码结果不包含设备指纹与官方身份字段`() {
        val text = MigrationPackage.encode(payload())
        listOf("device_token", "official_device_id", "official_token", "width_dp", "next_trigger").forEach {
            assertFalse("不应包含 $it", text.contains(it))
        }
    }

    @Test
    fun `不是迁移包与版本过新分开识别`() {
        assertTrue(MigrationPackage.inspect("不是 JSON") is MigrationPackage.Inspection.Invalid)
        assertTrue(MigrationPackage.inspect("""{"app":"other","schema":1}""") is MigrationPackage.Inspection.Invalid)

        val root = JSONObject(MigrationPackage.encode(payload()))
        root.put("schema", 2)
        val result = MigrationPackage.inspect(root.toString())
        assertTrue(result is MigrationPackage.Inspection.Unsupported)
        assertEquals(2, (result as MigrationPackage.Inspection.Unsupported).schema)
    }

    @Test
    fun `重复账号或重复槽位整包拒绝`() {
        val duplicateId = payload(
            accounts = listOf(heyboxAccount(slot = 0), heyboxAccount(slot = 1)),
        )
        assertNull(MigrationPackage.decode(MigrationPackage.encode(duplicateId)))

        val duplicateSlot = payload(
            accounts = listOf(
                biliAccount(slot = 0, id = "20002"),
                biliAccount(slot = 0, id = "20003"),
            ),
        )
        assertNull(MigrationPackage.decode(MigrationPackage.encode(duplicateSlot)))
    }

    @Test
    fun `账号字段非法时整包拒绝`() {
        val badPlatform = JSONObject(MigrationPackage.encode(payload()))
        badPlatform.getJSONArray("accounts").getJSONObject(0).put("platform", "unknown")
        assertNull(MigrationPackage.decode(badPlatform.toString()))

        val badSlot = JSONObject(MigrationPackage.encode(payload()))
        badSlot.getJSONArray("accounts").getJSONObject(0).put("slot", 2)
        assertNull(MigrationPackage.decode(badSlot.toString()))

        val badId = JSONObject(MigrationPackage.encode(payload()))
        badId.getJSONArray("accounts").getJSONObject(0).put("accountId", "")
        assertNull(MigrationPackage.decode(badId.toString()))

        val badCredential = JSONObject(MigrationPackage.encode(payload()))
        badCredential.getJSONArray("accounts").getJSONObject(0).put("credential", JSONObject())
        assertNull(MigrationPackage.decode(badCredential.toString()))
    }

    @Test
    fun 社区奖励与其他平台同槽位迁移不串号() {
        val visit = RunRecord.fromPlatform(
            at = at(3), platform = Platform.FOURK2, success = true, summary = "金钱 +1",
            tasks = mapOf("daylogin" to "finish"), rewards = mapOf("money_add" to 1L, "money_balance" to 51L), balance = 51L,
        )
        val account = biliAccount(records = listOf(visit)).copy(
            platform = Platform.FOURK2, cookies = mapOf("demo_auth" to "demo"), options = null,
        )
        val original = payload(accounts = listOf(account, biliAccount()))
        val restored = requireNotNull(MigrationPackage.decode(MigrationPackage.encode(original)))
        assertEquals(original.accounts.associateBy { it.platform to it.slot }, restored.accounts.associateBy { it.platform to it.slot })
    }

    @Test
    fun `主站论坛凭据单独往返且旧版凭据只恢复设置与历史`() {
        val visit = RunRecord.fromPlatform(
            at = at(3), platform = Platform.JAVBUS, success = true, summary = "今日已访问",
            tasks = mapOf("visit" to "finish"), balance = 21L,
        )
        val forum = biliAccount(records = listOf(visit)).copy(
            platform = Platform.JAVBUS, cookies = mapOf("demo_auth" to "demo"), options = null,
        )
        val json = JSONObject(MigrationPackage.encode(payload(accounts = listOf(forum, biliAccount()))))
        val accounts = json.getJSONArray("accounts")
        val item = (0 until accounts.length()).map { accounts.getJSONObject(it) }
            .single { it.getString("platform") == Platform.JAVBUS.id }
        assertFalse(item.has("credential"))
        assertEquals(forum, MigrationPackage.decode(json.toString())!!.accounts.single { it.platform == Platform.JAVBUS })
        item.put("credential", JSONObject().put("demo_auth", "mirror-only"))
        assertNull(MigrationPackage.decode(json.toString()))
        item.remove("credential:www.javbus.com")
        val imported = requireNotNull(MigrationPackage.decode(json.toString()))
        assertEquals(forum.copy(cookies = null), imported.accounts.single { it.platform == Platform.JAVBUS })
        assertEquals(biliAccount(), imported.accounts.single { it.platform == Platform.BILIBILI })
        val savedAgain = MigrationPackage.encode(imported)
        assertFalse(savedAgain.contains("mirror-only"))
        assertEquals(imported, MigrationPackage.decode(savedAgain))
    }

    @Test
    fun `平台账号的 Cookie 不能为空`() {
        val account = biliAccount().copy(cookies = emptyMap())
        assertNull(MigrationPackage.decode(MigrationPackage.encode(payload(accounts = listOf(account)))))
    }

    @Test
    fun `知道漫画凭据按指定主站迁移且拒绝其他站点标记`() {
        val record = RunRecord.fromPlatform(
            at = at(3), platform = Platform.ZHIDAO, success = true, summary = "今日已签到",
            tasks = mapOf("checkin" to "finish"), rewards = mapOf("points_add" to 7L, "signed" to 1L),
        )
        val account = biliAccount(records = listOf(record)).copy(
            platform = Platform.ZHIDAO, cookies = mapOf("demo_auth" to "main-only"), options = null,
        )
        val original = payload(
            accounts = listOf(biliAccount(), account),
            order = listOf("bilibili:20002", "zhidao:20002"),
        )
        val json = JSONObject(MigrationPackage.encode(original))
        val accounts = json.getJSONArray("accounts")
        val item = (0 until accounts.length()).map { accounts.getJSONObject(it) }
            .single { it.getString("platform") == Platform.ZHIDAO.id }
        val mainKey = "credential:www.1wwh.net"
        assertTrue(item.has(mainKey))
        assertFalse(item.has("credential"))
        assertEquals(original, MigrationPackage.decode(json.toString()))

        for (otherKey in listOf("credential", "credential:kindle.smgzd.com", "credential:www.javbus.com")) {
            item.put(otherKey, JSONObject().put("demo_auth", "other-site"))
            assertNull("混用 $otherKey 必须拒绝", MigrationPackage.decode(json.toString()))
            val mainCredential = item.remove(mainKey)
            assertNull("仅含 $otherKey 必须拒绝", MigrationPackage.decode(json.toString()))
            item.put(mainKey, mainCredential)
            item.remove(otherKey)
        }
        assertEquals(original, MigrationPackage.decode(json.toString()))
        assertFalse(Platform.ZHIDAO.rewardsLogin)
    }

    @Test
    fun `记录过多整包拒绝而坏记录被丢弃`() {
        val tooMany = List(401) { heyboxRecord(1) }
        assertNull(
            MigrationPackage.decode(
                MigrationPackage.encode(payload(accounts = listOf(heyboxAccount(records = tooMany)))),
            ),
        )

        val future = RunRecord.fromPlatform(
            at = System.currentTimeMillis() + 48L * 3600_000L,
            platform = Platform.HEYBOX,
            success = true,
            summary = "来自未来",
        )
        val mismatched = biliRecord(2)
        val duplicateDay = heyboxRecord(1).copy(summary = "同一天后来写的")
        val account = heyboxAccount(records = listOf(heyboxRecord(1), future, mismatched, duplicateDay))
        val decoded = MigrationPackage.decode(
            MigrationPackage.encode(payload(accounts = listOf(account))),
        )!!

        val records = decoded.accounts.single().records
        assertEquals(1, records.size)
        assertEquals("同一天后来写的", records.single().summary)
    }

    @Test
    fun `设置越界时回退或夹紧`() {
        val root = JSONObject(MigrationPackage.encode(payload()))
        val settings = root.getJSONObject("settings")
        settings.put("startHour", 23)
        settings.put("endHour", 3)
        settings.put("appearance", "neon")
        settings.put("windowBias", "random")
        settings.put("push", org.json.JSONArray().put(
            JSONObject()
                .put("kind", "wecom")
                .put("url", "http://evil.example/hook?key=abc")
                .put("enabled", true),
        ))
        val decoded = MigrationPackage.decode(root.toString())!!
        val parsed = decoded.settings
        assertEquals(23, parsed.startHour)
        assertEquals(24, parsed.endHour)
        assertEquals("auto", parsed.appearance)
        assertEquals("uniform", parsed.windowBias)
        assertTrue(parsed.push.isEmpty())
    }

    @Test
    fun `order 只保留迁移包里的账号`() {
        val decoded = MigrationPackage.decode(
            MigrationPackage.encode(
                payload(order = listOf("bilibili:20002", "heybox:99999", "bilibili:20002")),
            ),
        )!!
        assertEquals(listOf("bilibili:20002"), decoded.order)
    }

    @Test
    fun `超过大小上限拒绝`() {
        val huge = " ".repeat(16 * 1024 * 1024 + 1)
        assertTrue(MigrationPackage.inspect(huge) is MigrationPackage.Inspection.Invalid)
    }
}
