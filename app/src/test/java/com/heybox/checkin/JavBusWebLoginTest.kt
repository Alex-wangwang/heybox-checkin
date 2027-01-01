package com.heybox.checkin

import com.heybox.checkin.core.platform.javbus.JavBusClient
import com.heybox.checkin.core.platform.javbus.JavBusWebProfile.BalanceIssue
import com.heybox.checkin.core.platform.javbus.confirmedJavBusVisit
import com.heybox.checkin.core.platform.javbus.needsJavBusVerification
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.Platform
import com.heybox.checkin.data.RunRecord
import com.heybox.checkin.ui.JavBusWebLogin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只模拟主文档导航及网页返回字段，禁止对论坛发真实请求。 */
class JavBusWebLoginTest {
    private var session: String? = "demo"
    private val login = JavBusWebLogin { session?.let { mapOf("demo_auth" to it) to it } }
    private val confirmed = """{"status":"profile","uid":"42","rows":[["里程:","21"]]}"""
    private var opens = 0
    private var reads = 0
    private var status: Int? = null
    private var page: suspend () -> String? = { confirmed }
    private val browser = object : JavBusWebLogin.Browser {
        override var url: String? = JavBusClient.LOGIN_URL
        override fun openCredits() {
            opens++
            login.started()
            url = JavBusClient.CREDIT_URL
            status?.let { login.failed(it) }
            login.visible(url)
        }

        override suspend fun profile(): String? {
            reads++
            return page()
        }
    }

    init {
        login.attach(browser)
        login.visible(browser.url)
    }

    private suspend fun failure(): FailureKind = try {
        login.verify()
        error("不应保存账号")
    } catch (e: JavBusClient.VisitFailure) {
        e.kind
    }

    @Test
    fun `验证完成跳回积分页自动接续且只打开一次`() = runBlocking {
        status = 403
        assertEquals(FailureKind.CAPTCHA, failure())
        assertEquals(0, reads)
        assertFalse(login.hasNewProfile())
        session = "new"
        assertFalse(login.hasNewProfile())
        login.started()
        login.visible(browser.url)
        assertTrue(login.hasNewProfile())
        val account = login.verify()
        assertEquals("42", account.accountId)
        assertEquals("new", account.cookies["demo_auth"])
        assertEquals(21L, account.loginVisit?.balance)
        assertFalse(login.hasNewProfile())
        assertEquals(1, opens)
        assertEquals(1, reads)
    }

    @Test
    fun `同页完成验证后手动核对不刷新网页`() = runBlocking {
        page = { """{"status":"verification"}""" }
        assertEquals(FailureKind.CAPTCHA, failure())
        assertFalse(login.hasNewProfile())
        page = { confirmed }
        assertEquals("42", login.verify().accountId)
        assertEquals(1, opens)
        assertEquals(2, reads)
    }

    @Test
    fun `网页加载中不因短暂空结果重开积分页`() = runBlocking {
        page = { if (reads == 1) "null" else confirmed }
        assertEquals("42", withTimeout(5_000L) { login.verify() }.accountId)
        assertEquals(2, reads)
        assertEquals(1, opens)
    }

    @Test
    fun `主站重登遇到两行同值里程和公式时一次读完并确认原账号访问`() = runBlocking {
        page = { """{"status":"profile","uid":"42","rows":[["金錢:","7"],["里程:","21"],["里程:","21 ( 總里程=里程 )"]]}""" }
        val account = login.verify()
        JavBusWebLogin.checkResult(account, "42", verifyVisit = true)
        val record = requireNotNull(account.loginVisit)
        assertTrue(record.confirmedJavBusVisit)
        assertEquals(21L, record.balance)
        assertEquals(mapOf("mileage_balance" to 21L, "money_balance" to 7L), record.rewards)
        assertEquals(1, opens)
        assertEquals(1, reads)
    }

    @Test
    fun `复用主站个人页时直接读当前页的简体零余额且不重开网页`() = runBlocking {
        login.started()
        browser.url = JavBusClient.CREDIT_URL
        login.visible(browser.url)
        page = { """{"status":"profile","uid":"42","rows":[["里程：","0 （总里程＝里程）"],["里程：","0"]]}""" }
        val account = login.verify()
        JavBusWebLogin.checkResult(account, "42", verifyVisit = true)
        assertEquals(0L, account.loginVisit?.balance)
        assertEquals(0, opens)
        assertEquals(1, reads)
    }

    @Test
    fun `里程总计冲突时不确认访问并可在同一网页核对更新后的余额`() = runBlocking {
        val rows = """{"status":"profile","uid":"42","rows":[["里程:","21"],["里程:","22 ( 總里程=里程 )"]]}"""
        page = { rows }
        var issue: BalanceIssue? = null
        val account = login.verify { issue = it }
        assertEquals(BalanceIssue.INVALID_OR_CONFLICTING, issue)
        assertNull(account.loginVisit)
        val failure = assertThrows(JavBusClient.VisitFailure::class.java) {
            JavBusWebLogin.checkResult(account, "42", verifyVisit = true, issue = issue)
        }
        assertEquals("balance", failure.step)
        page = { rows.replace("22", "21") }
        val retry = login.verify()
        JavBusWebLogin.checkResult(retry, "42", verifyVisit = true)
        assertEquals(21L, retry.loginVisit?.balance)
        assertEquals(1, opens)
    }

    @Test
    fun `先显示账号再显示里程时等待同页加载再交付访问记录`() = runBlocking {
        page = { if (reads == 1) """{"status":"profile","uid":"42","rows":[]}""" else confirmed }
        val account = withTimeout(5_000L) { login.verify { error("延迟出现的余额不应报缺失") } }
        assertEquals(21L, account.loginVisit?.balance)
        assertEquals(1, opens)
    }

    @Test
    fun `核对缺少余额时留在原页并可在渲染后重试`() = runBlocking {
        page = { """{"status":"profile","uid":"42","rows":[]}""" }
        val problems = mutableListOf<BalanceIssue>()
        val account = withTimeout(5_000L) { login.verify { problems += it } }
        assertEquals(listOf(BalanceIssue.MISSING_ROW), problems)
        assertNull(account.loginVisit)
        JavBusWebLogin.checkResult(account, null, verifyVisit = false)
        JavBusWebLogin.checkResult(account, "42", verifyVisit = false)
        val missing = assertThrows(JavBusClient.VisitFailure::class.java) {
            JavBusWebLogin.checkResult(account, "42", verifyVisit = true)
        }
        assertEquals("balance", missing.step)
        assertFalse(login.hasNewProfile())
        page = { confirmed }
        val retry = login.verify()
        JavBusWebLogin.checkResult(retry, "42", verifyVisit = true)
        assertEquals(21L, retry.loginVisit?.balance)
        assertEquals(1, opens)
        val wrong = assertThrows(JavBusClient.VisitFailure::class.java) {
            JavBusWebLogin.checkResult(retry, "43", verifyVisit = true)
        }
        assertEquals("account_mismatch", wrong.step)
    }

    @Test
    fun `同一页等待期间更换账号不能交付其他人的余额`() = runBlocking {
        page = { if (reads == 1) """{"status":"profile","uid":"73"}""" else confirmed }
        assertEquals(FailureKind.VERIFY, failure())
        assertEquals(1, opens)
    }

    @Test
    fun `验证失败转网页登录且成功替换旧失败后才允许跳过重复执行`() = runBlocking {
        val visit = requireNotNull(login.verify().loginVisit)
        for (kind in listOf(FailureKind.CAPTCHA, FailureKind.VERIFY)) {
            val failure = RunRecord.failure(visit.at, "待核对", kind).copy(platform = Platform.JAVBUS.id)
            assertTrue(failure.needsJavBusVerification)
            assertFalse(failure.confirmedJavBusVisit)
            val merged = failure.withAnotherRun(visit)
            assertFalse(merged.needsJavBusVerification)
            assertTrue(merged.confirmedJavBusVisit)
            assertFalse(merged.copy(balance = null).confirmedJavBusVisit)
            assertFalse(merged.copy(taskStates = emptyMap()).confirmedJavBusVisit)
            assertFalse(failure.copy(platform = Platform.MT.id).needsJavBusVerification)
            assertFalse(failure.copy(errorKind = FailureKind.NETWORK.key).needsJavBusVerification)
        }
    }

    @Test
    fun `网页核对只复用与当前槽位一致的唯一登录`() {
        val saved = mapOf("demo_auth" to "one", "demo_other" to "changed")
        assertTrue(JavBusWebLogin.canReuse(saved, mapOf("demo_auth" to "one")))
        assertFalse(JavBusWebLogin.canReuse(null, saved))
        assertFalse(JavBusWebLogin.canReuse(saved, null))
        assertFalse(JavBusWebLogin.canReuse(saved, mapOf("demo_auth" to "two")))
        assertFalse(JavBusWebLogin.canReuse(saved, mapOf("other_auth" to "one")))
        assertFalse(JavBusWebLogin.canReuse(saved, saved + ("other_auth" to "one")))
    }

    @Test
    fun `读取时切换会话不将旧页面与新账号拼接`() = runBlocking {
        page = { session = "other"; confirmed }
        assertEquals(FailureKind.VERIFY, failure())
        assertFalse(login.hasNewProfile())
        page = { """{"status":"profile","uid":"73"}""" }
        val account = login.verify()
        assertEquals("73", account.accountId)
        assertNull(account.loginVisit)
        assertEquals(2, opens)
    }

    @Test
    fun `重新导航后不接收上一页迟到的账号回调`() = runBlocking {
        page = {
            login.started()
            browser.url = JavBusClient.LOGIN_URL
            login.visible(browser.url)
            confirmed
        }
        assertEquals(FailureKind.VERIFY, failure())
        assertFalse(login.hasNewProfile())
        assertEquals(1, reads)
    }

    @Test
    fun `取消后回调不能交付并且没有登录标记时不访问`() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val result = CompletableDeferred<String>()
        page = { waiting.complete(Unit); result.await() }
        var delivered = false
        val attempt = launch { login.verify(); delivered = true }
        withTimeout(5_000L) { waiting.await() }
        attempt.cancelAndJoin()
        result.complete(confirmed)
        assertFalse(delivered)
        session = null
        assertEquals(FailureKind.SESSION, failure())
        assertEquals(1, opens)
    }
}
