package com.heybox.checkin.ui

import android.webkit.WebView
import com.heybox.checkin.R
import com.heybox.checkin.core.platform.PlatformAuth
import com.heybox.checkin.core.platform.javbus.JavBusClient
import com.heybox.checkin.core.platform.javbus.JavBusWebProfile
import com.heybox.checkin.data.FailureKind
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout

/** 在用户正在操作的网页登录页确认身份，访问验证交给页面处理。所有回调均在主线程。 */
internal class JavBusWebLogin(private val readAccount: () -> Pair<Map<String, String>, String>?) {
    companion object {
        /** 只复用网页本来就有、且和该槽位相符的主站登录。最终身份仍由个人页核实。 */
        fun canReuse(saved: Map<String, String>?, browser: Map<String, String>?): Boolean {
            val active = browser?.entries?.singleOrNull { it.key.endsWith("_auth") } ?: return false
            return active.value.isNotBlank() && saved?.entries?.singleOrNull { it.key.endsWith("_auth") } == active
        }

        /** 新增账号和普通重登可单独保存身份；「网页登录核对」还要有本次访问记录。 */
        fun checkResult(
            account: PlatformAuth,
            expectedUid: String?,
            verifyVisit: Boolean,
            issue: JavBusWebProfile.BalanceIssue? = null,
        ) {
            if (expectedUid != null && account.accountId != expectedUid) {
                throw JavBusClient.VisitFailure(
                    FailureKind.VERIFY, "这不是原来的论坛账号。请用原账号重登，或返回后添加新账号。", "account_mismatch",
                )
            }
            if (verifyVisit && account.loginVisit == null) {
                val hint = when (issue) {
                    JavBusWebProfile.BalanceIssue.INVALID_OR_CONFLICTING ->
                        "账号已确认，但里程数字格式异常或多行数值不一致。请核对「我的里程」中的余额，无需重复登录。"
                    JavBusWebProfile.BalanceIssue.MISSING_ROW ->
                        "账号已确认，未找到里程余额行。请打开「我的里程」，等余额显示后点「我已登录」。"
                    null -> "账号已确认，尚未读到里程余额。请在网页打开「我的里程」核对。"
                }
                throw JavBusClient.VisitFailure(FailureKind.VERIFY, hint, "balance")
            }
        }
    }

    interface Browser {
        val url: String?
        fun openCredits()
        suspend fun profile(): String?
    }

    class VisibleBrowser(private val view: WebView) : Browser {
        override val url get() = view.url
        override fun openCredits() = view.loadUrl(JavBusClient.CREDIT_URL)
        private val script by lazy {
            view.resources.openRawResource(R.raw.javbus_profile).bufferedReader().use { it.readText() }
        }

        override suspend fun profile(): String? = suspendCancellableCoroutine { pending ->
            view.evaluateJavascript(script) { if (pending.isActive) pending.resume(it) }
        }
    }

    private var web: Browser? = null
    private var navigation = 0L
    private var checked = -1L
    private var committed = false
    private var credentialAtCommit: String? = null
    private var error: Int? = null

    fun attach(view: Browser?) {
        web = view
        started()
    }

    fun started() {
        navigation++
        committed = false
        credentialAtCommit = null
        error = null
    }

    fun visible(url: String?) {
        if (committed || url == null || url != web?.url) return
        committed = true
        if (JavBusWebProfile.isCreditPage(url)) credentialAtCommit = readAccount()?.second
    }

    fun failed(status: Int) {
        error = status
    }

    // 验证后网页会再次跳回积分页。只自动读取新文档一次，不因凭据更新重载验证页。
    fun hasNewProfile(): Boolean = committed && checked != navigation && error == null &&
        credentialAtCommit != null && JavBusWebProfile.isCreditPage(web?.url)

    suspend fun verify(onMissingBalance: (JavBusWebProfile.BalanceIssue) -> Unit = {}): PlatformAuth {
        val view = web ?: JavBusWebProfile.unconfirmed()
        val startedAt = System.currentTimeMillis()
        val key = readAccount()?.second ?: JavBusWebProfile.guest()
        if (!committed || credentialAtCommit != key || !JavBusWebProfile.isCreditPage(view.url) || error != null) {
            started()
            view.openCredits()
        }
        return withTimeout(30_000L) { readWhenReady(view, onMissingBalance).login(startedAt) }
    }

    private suspend fun readWhenReady(
        view: Browser,
        onMissingBalance: (JavBusWebProfile.BalanceIssue) -> Unit,
    ): JavBusClient.Page {
        var profileNavigation = -1L
        var profileUid: String? = null
        var balanceChecks = 0
        while (web === view) {
            checked = navigation
            when (error ?: 0) {
                0 -> Unit
                401 -> JavBusWebProfile.guest()
                403 -> JavBusWebProfile.verificationRequired()
                429 -> throw JavBusClient.VisitFailure(FailureKind.RATE_LIMIT, "论坛请求太频繁，请稍后再试")
                in 500..599 -> throw JavBusClient.VisitFailure(FailureKind.SERVER, "老司机论坛服务暂时异常")
                else -> throw JavBusClient.VisitFailure(FailureKind.NETWORK, "积分页未能加载，请检查网络后重试")
            }
            if (!committed) {
                delay(200)
                continue
            }
            val url = view.url
            if (!JavBusWebProfile.isCreditPage(url)) JavBusWebProfile.unconfirmed()
            val generation = navigation
            val json = view.profile()
            if (generation != navigation || view.url != url || error != null) continue
            if (json == null || json == "null") {
                // 主文档仍在解析。只等 DOM，不等广告、图片等资源。
                delay(250)
                continue
            }
            val current = readAccount() ?: JavBusWebProfile.guest()
            if (current.second != credentialAtCommit) JavBusWebProfile.unconfirmed()
            var issue: JavBusWebProfile.BalanceIssue? = null
            val page = JavBusWebProfile.read(url, json, current.first) { issue = it }
            // 个人菜单可能早于积分列表出现。只复读当前 DOM，不能刷新页面或拼接两次读取。
            if (profileNavigation != generation) {
                profileNavigation = generation
                profileUid = page.auth.accountId
                balanceChecks = 0
            } else if (profileUid != page.auth.accountId) {
                JavBusWebProfile.unconfirmed()
            }
            if (page.balance != null) return page
            if (balanceChecks >= 8) {
                issue?.let(onMissingBalance)
                return page
            }
            balanceChecks++
            delay(250)
        }
        JavBusWebProfile.unconfirmed()
    }
}
