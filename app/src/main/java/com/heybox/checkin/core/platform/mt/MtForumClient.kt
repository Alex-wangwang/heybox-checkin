package com.heybox.checkin.core.platform.mt

import com.heybox.checkin.core.HttpStatusException
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.platform.PlatformHttp
import com.heybox.checkin.core.platform.PlatformRunResult
import com.heybox.checkin.core.platform.SessionProbeResult
import com.heybox.checkin.core.platform.discuz.DiscuzPage
import com.heybox.checkin.data.FailureKind
import java.io.IOException

/**
 * MT论坛：官方网页登录后读取身份与 CSRF 字段，只执行每日签到。
 * HTTP 路径参考 qd-today/templates 的 MT管理器论坛.har，自行实现解析和状态判定。
 * 匿名页面也有 formhash，先确认 discuz_uid；个人签到状态不明时不提交。
 * 桌面图形按钮需由同一签到区的个人未签提示或个人排名印证。
 */
internal class MtForumClient(
    private val http: PlatformHttp,
    private val onDiagnostic: (String) -> Unit = {},
) {
    companion object {
        const val WEB = "https://bbs.binmt.cc/"
        // 移动版 Comiis 模板将 UID 和对象/表达式混在同一脚本，不能用字面量规则确认身份。
        // 仅切换读取模板，继续沿用网页登录时的 UA/Cookie 和严格 UID 判定。
        const val SIGN_PAGE = "${WEB}plugin.php?id=k_misign%3Asign&mobile=no"
        const val SIGN_IN = "${WEB}k_misign-sign.html"
        const val LOGIN_URL = "${WEB}member.php?mod=logging&action=login"

        /** Discuz 前缀可能变化；saltkey / formhash 本身不能证明已登录。 */
        fun hasCredential(cookies: Map<String, String>): Boolean =
            DiscuzPage.hasCredential(cookies)

        private val INPUT = Regex("""<input\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val SIGNED_MESSAGE = Regex(
            """您(?:今天|今日)(?:已经|已)签到(?:[，,]\s*谢谢(?:您的)?参与)?[。！!]?""",
        )
        private val UNSIGNED_MESSAGE = Regex("""您(?:今天|今日)(?:还没有|尚未|未)签到[。！!]?""")
    }

    data class Profile(val uid: String, val name: String?, val cookies: Map<String, String>)
    private enum class SignState { SIGNED, UNSIGNED, UNKNOWN }

    private sealed interface Inspection {
        data class Page(
            val profile: Profile,
            val formhash: String?,
            val state: SignState,
            val days: Long?,
        ) : Inspection
        data class Failed(val kind: FailureKind, val message: String) : Inspection
    }

    /** 稳定 UID 来自服务器，不以认证 Cookie 或其哈希代替账号 ID。 */
    fun profile(cookies: Map<String, String>): Profile? = when (val result = inspect(cookies)) {
        is Inspection.Page -> {
            onDiagnostic("profile_confirmed template=desktop")
            result.profile
        }
        is Inspection.Failed -> {
            // 不记录 UID、昵称、Cookie、页面正文或异常消息。
            onDiagnostic("profile_unconfirmed kind=${result.kind.name} template=desktop")
            null
        }
    }

    /** 自检只读签到页，不调用 operation=qiandao。 */
    fun probeSession(cookies: Map<String, String>): SessionProbeResult =
        when (val result = inspect(cookies)) {
            is Inspection.Page -> SessionProbeResult.Ok(result.profile.cookies.takeIf { it != cookies })
            is Inspection.Failed -> if (result.kind == FailureKind.SESSION) {
                SessionProbeResult.Expired(result.message)
            } else {
                SessionProbeResult.Unavailable(result.kind, result.message)
            }
        }

    fun runDaily(
        cookies: Map<String, String>,
        expectedUid: String?,
        onStage: (String) -> Unit,
    ): PlatformRunResult {
        if (expectedUid.isNullOrBlank()) return unconfirmed("缺少 MT论坛 账号信息，本次未提交签到，请重新登录")
        onStage("正在读取 MT论坛 签到状态…")
        val before = when (val result = inspect(cookies)) {
            is Inspection.Failed -> return failure(result)
            is Inspection.Page -> result.also(::reportState)
        }
        if (before.profile.uid != expectedUid) {
            return unconfirmed("MT论坛 当前账号与已保存的账号不一致，本次未提交签到，请重新登录")
        }
        if (before.state == SignState.SIGNED) return success(before, cookies, already = true)
        if (before.state != SignState.UNSIGNED) {
            return unconfirmed("无法识别 MT论坛 当前签到状态，本次未提交签到")
        }
        if (before.formhash == null) {
            return unconfirmed("无法读取 MT论坛 签到参数，本次未提交签到")
        }

        onStage("正在签到…")
        val query = PlatformHttp.encodeForm(
            linkedMapOf(
                "operation" to "qiandao", "format" to "button", "formhash" to before.formhash,
                "inajax" to "1", "ajaxtarget" to "midaben_sign",
            ),
        )
        var currentCookies = before.profile.cookies
        val submitFailure = try {
            val response = http.getWithHeaders("$SIGN_IN?$query", currentCookies, headers(), privateResponse = true)
            currentCookies = DiscuzPage.mergeCookies(currentCookies, response.headers)
            // 响应文案只是失败线索；声称成功也必须重读个人签到状态。
            pageFailure(response.body)
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Exception) {
            val failed = exceptionFailure(e)
            if (failed.kind != FailureKind.NETWORK && failed.kind != FailureKind.SERVER) {
                return failure(failed)
            }
            // 请求可能已送达：只复查，不在这里重发签到。
            failed
        }
        if (submitFailure != null &&
            submitFailure.kind != FailureKind.NETWORK && submitFailure.kind != FailureKind.SERVER
        ) return failure(submitFailure)

        onStage("正在核对签到结果…")
        return when (val after = inspect(currentCookies)) {
            is Inspection.Failed -> failure(after)
            is Inspection.Page -> {
                reportState(after)
                when {
                    after.profile.uid != before.profile.uid ->
                        unconfirmed("MT论坛 返回的账号发生变化，请重新登录后核对")
                    after.state == SignState.SIGNED -> success(after, cookies, already = false)
                    else -> unconfirmed("已尝试提交 MT论坛 签到，尚未确认结果")
                }
            }
        }
    }

    private fun reportState(page: Inspection.Page) {
        // state 是 OAuth 敏感字段，使用独立的签到分类，保留全局脱敏规则。
        onDiagnostic("checkin_status=" + page.state.name + " formhash_present=" + (page.formhash != null) + " template=desktop")
    }

    private fun inspect(cookies: Map<String, String>): Inspection {
        if (!hasCredential(cookies)) return expired()
        val response = try {
            http.getWithHeaders(SIGN_PAGE, cookies, headers(), privateResponse = true)
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Exception) {
            return exceptionFailure(e)
        }
        val body = response.body
        pageFailure(body)?.let { return it }
        val uid = DiscuzPage.identity(body)?.uid
            ?: return Inspection.Failed(FailureKind.VERIFY, "无法读取 MT论坛 账号，请在官方网页确认登录")
        if (uid.toLongOrNull()?.let { it > 0L } != true) return expired()
        val clean = DiscuzPage.withoutScripts(body)
        val inputs = INPUT.findAll(clean).map { DiscuzPage.attributes(it.value) }.toList()
        val formhash = inputs.firstOrNull { it["name"].equals("formhash", ignoreCase = true) }
            ?.get("value")?.takeIf { it.matches(Regex("[A-Za-z0-9]{4,64}")) }
        val days = inputs.firstOrNull { it["id"].equals("lxtdays", ignoreCase = true) }
            ?.get("value")?.toLongOrNull()?.takeIf { it >= 0L }
        // 保留完整嵌套，避免预删示例区域后暴露其内部按钮。图形和文字证据冲突时不提交。
        val controls = MtSignControls.read(body, formhash)
        val unsigned = controls.unsignedGraphic || controls.labels.any {
            UNSIGNED_MESSAGE.matches(it) || it in setOf("签到", "立即签到", "今日未签到", "签到领奖")
        }
        val signed = controls.signedGraphic || controls.labels.any {
            SIGNED_MESSAGE.matches(it) || it in setOf("今日已签到", "今日已签", "已签到")
        }
        val state = when {
            controls.conflicting -> SignState.UNKNOWN
            signed && !unsigned -> SignState.SIGNED
            unsigned && !signed -> SignState.UNSIGNED
            else -> SignState.UNKNOWN
        }
        val name = DiscuzPage.nickname(clean)
        return Inspection.Page(
            Profile(uid, name, DiscuzPage.mergeCookies(cookies, response.headers)), formhash, state, days,
        )
    }

    private fun headers(): Map<String, String> = http.mobileHeaders(SIGN_PAGE) + mapOf(
        "Accept" to "text/html, application/xhtml+xml, */*",
        "X-Requested-With" to "XMLHttpRequest",
    )

    private fun pageFailure(body: String): Inspection.Failed? {
        val text = DiscuzPage.plainText(DiscuzPage.withoutScripts(body)).lowercase()
        // 挑战优先于 guest：挑战页并不代表凭据过期。
        if (listOf(
                "人机验证", "安全验证", "访问验证", "验证码错误", "验证码不正确", "请输入验证码",
                "checking your browser", "just a moment", "attention required", "verify you are human",
            ).any(text::contains)
        ) return Inspection.Failed(FailureKind.CAPTCHA, "MT论坛 需要人工验证，请在官方网页完成后重试")
        if (listOf("请求过于频繁", "访问过于频繁", "操作过于频繁", "稍后再试").any(text::contains)) {
            return Inspection.Failed(FailureKind.RATE_LIMIT, "MT论坛 请求受限，请稍后再试")
        }
        if (listOf("您需要先登录", "请先登录", "您还未登录", "您尚未登录", "登录状态已失效").any(text::contains)) {
            return expired()
        }
        if (text.contains("访问请求当中含有非法字符") || text.contains("没有权限") || text.contains("access denied")) {
            return Inspection.Failed(FailureKind.OTHER, "MT论坛 拒绝访问，请在官方网页核对")
        }
        return null
    }

    private fun exceptionFailure(error: Exception): Inspection.Failed = when {
        error is HttpStatusException -> when {
            error.status == 401 -> expired()
            // WAF / 网络限制也可能返回403，不能把它当成账号掉登录。
            error.status == 403 -> Inspection.Failed(FailureKind.CAPTCHA, "MT论坛 拒绝访问，请在官方网页核对或完成验证")
            error.status == 429 -> Inspection.Failed(FailureKind.RATE_LIMIT, "MT论坛 请求太频繁，请稍后重试")
            error.status >= 500 -> Inspection.Failed(FailureKind.SERVER, "MT论坛 服务暂时异常")
            else -> Inspection.Failed(FailureKind.OTHER, "MT论坛 请求失败（HTTP ${error.status}）")
        }
        error is IOException -> Inspection.Failed(FailureKind.NETWORK, "MT论坛 网络请求失败，请稍后重试")
        else -> Inspection.Failed(FailureKind.OTHER, "MT论坛 读取失败，请在官方网页核对")
    }

    private fun expired() = Inspection.Failed(FailureKind.SESSION, "MT论坛 登录已过期，请重新登录")
    private fun failure(failed: Inspection.Failed): PlatformRunResult = PlatformRunResult.failure(
        failed.message, failed.kind, sessionExpired = failed.kind == FailureKind.SESSION,
    )
    private fun unconfirmed(message: String) = PlatformRunResult.failure(message, FailureKind.VERIFY)

    private fun success(page: Inspection.Page, original: Map<String, String>, already: Boolean) = PlatformRunResult(
        success = true,
        summary = buildString {
            append(if (already) "MT论坛 今日已签到" else "MT论坛 签到成功")
            page.days?.let { append(" · 累计签到 $it 天") }
        },
        tasks = mapOf("checkin" to "finish"),
        // lxreward 的当日/累计含义未实证，不作为当日积分或奖励到账证据。
        rewards = buildMap {
            put("signed", 1L)
            page.days?.let { put("days", it) }
        },
        refreshedCookies = page.profile.cookies.takeIf { it != original },
    )
}
