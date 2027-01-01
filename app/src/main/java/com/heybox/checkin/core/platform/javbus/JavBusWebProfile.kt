package com.heybox.checkin.core.platform.javbus

import com.heybox.checkin.core.platform.PlatformAuth
import com.heybox.checkin.core.platform.discuz.DiscuzPage
import com.heybox.checkin.data.FailureKind
import com.heybox.checkin.data.JAVBUS_HOST
import org.json.JSONObject
import java.net.URI

/** 网页确认只接收个人积分概况的最小字段，不解析整页或直接把登录标记当账号。 */
internal object JavBusWebProfile {
    private val uidPattern = Regex("[1-9][0-9]{0,18}")

    /** 仅用于说明未确认原因，不输出原始标签、金额或账户字段。 */
    enum class BalanceIssue { MISSING_ROW, INVALID_OR_CONFLICTING }

    fun isCreditPage(url: String?): Boolean {
        val uri = runCatching { URI(url ?: return false) }.getOrNull() ?: return false
        if (uri.scheme != "https" || uri.rawAuthority != JAVBUS_HOST || uri.rawPath != "/forum/home.php") {
            return false
        }
        val query = uri.rawQuery?.split('&') ?: return false
        return listOf("mod=spacecp", "ac=credit", "op=base").all { required ->
            val key = required.substringBefore('=')
            query.singleOrNull { it.substringBefore('=') == key } == required
        }
    }

    fun read(
        url: String?,
        json: String?,
        cookies: Map<String, String>,
        onMissingBalance: (BalanceIssue) -> Unit = {},
    ): JavBusClient.Page {
        if (!isCreditPage(url)) unconfirmed()
        val data = json?.takeIf { it.length <= 4096 }?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: unconfirmed()
        when (data.optString("status")) {
            "verification" -> verificationRequired()
            "guest" -> guest()
            "profile" -> Unit
            else -> unconfirmed()
        }
        if (!DiscuzPage.hasCredential(cookies)) guest()
        val current = data.optString("uid")
        val profile = data.optString("profileUid")
        if (current == "0") guest()
        if (current.isNotEmpty() && profile.isNotEmpty() && current != profile) unconfirmed()
        // 自定义模板没有初始化变量时，只接受用户菜单自己的资料链接和退出入口同时存在。
        val uid = current.ifEmpty { if (data.optBoolean("logout")) profile else "" }
        if (!uidPattern.matches(uid) || uid.toLongOrNull() == null) unconfirmed()
        val name = data.optString("name").trim().takeIf { profile == uid && it.isNotBlank() && it.length <= 64 }
        val account = PlatformAuth(JavBusCredits.withoutNotices(cookies), uid, name)
        val rows = rows(data)
        val balance = rows?.let(JavBusCredits::balances)
        if (balance == null) {
            onMissingBalance(
                if (rows != null && rows.none { it.first.trim().startsWith("里程") }) BalanceIssue.MISSING_ROW
                else BalanceIssue.INVALID_OR_CONFLICTING,
            )
        }
        return JavBusClient.Page(account, balance)
    }

    private fun rows(data: JSONObject): List<Pair<String, String>>? {
        val raw = data.optJSONArray("rows") ?: return emptyList()
        if (raw.length() > 16) return null
        return (0 until raw.length()).map { index ->
            val row = raw.optJSONArray(index) ?: return null
            if (row.length() != 2) return null
            (row.opt(0) as? String ?: return null) to (row.opt(1) as? String ?: return null)
        }
    }

    fun verificationRequired(): Nothing = throw JavBusClient.VisitFailure(
        FailureKind.CAPTCHA, "论坛要求访问验证，请在当前网页完成验证后点「我已登录」",
    )

    fun guest(): Nothing = throw JavBusClient.VisitFailure(
        FailureKind.SESSION, "论坛网页尚未登录，请完成登录后重试",
    )

    fun unconfirmed(): Nothing = throw JavBusClient.VisitFailure(
        FailureKind.VERIFY, "未能确认当前论坛账号，请在个人积分页核对后再点「我已登录」",
    )
}
