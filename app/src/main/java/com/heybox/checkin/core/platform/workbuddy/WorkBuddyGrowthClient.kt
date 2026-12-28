package com.heybox.checkin.core.platform.workbuddy

import com.heybox.checkin.core.HeyboxHttpException
import com.heybox.checkin.core.RunTimeoutException
import com.heybox.checkin.core.platform.PlatformHttp
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * WorkBuddy 成长中心（国内版）的「领奖类」操作。
 *
 * 这里只做**领取服务端已经判定完成的奖励**，不伪造使用事件、不跑对话、
 * 不上报埋点、也不接任务单。上游三个项目里只有 88lin/workbuddy-auto-signin
 * 守这条线；L0NE-6/WorkBuddy-Daily 会合成事件与真实对话，超出本类的范围。
 *
 * 覆盖九件事：
 * 1. 成长中心任务领奖（桌面口径 + 小程序口径 + 等级族三处任务表）
 * 2. 新手礼包
 * 3. 一次性补偿积分
 * 4. 活动页任务（campaign）
 * 5. 断登补登（消耗补登卡）
 * 6. 连登奖励兑换（入门 / 进阶 / 巅峰三档）
 * 7. 盲盒抽奖
 * 8. Buddy 盲盒（消耗能量）
 * 9. Buddy 旅行礼物
 *
 * 协议事实参考 L0NE-6/WorkBuddy-Daily（MIT）与 88lin/workbuddy-auto-signin（MIT），
 * 2026-12-28 实现时**尚未用真实账号验证**。
 */
internal class WorkBuddyGrowthClient(
    private val http: PlatformHttp,
) {

    companion object {
        /** 上游 88lin 用的 UA 就是这个裸值；成长中心的请求头比签到接口简单得多。 */
        private const val UA = "WorkBuddy"

        /** 小程序口径的任务表只有带上这个头才下发。 */
        private const val MP_HEADER = "X-Client-Platform"
        private const val MP_VALUE = "miniprogram"

        /** 一轮最多补一张登、一轮最多抽一次盲盒：写操作不可逆，机会留给下一轮。 */
        private const val MAX_MAKEUP_PER_RUN = 1
        private const val MAX_LOTTERY_PER_RUN = 1

        /** 兑换档位：tier 传的是档位标识（"7d"），传天数或档位名都会被服务端拒。 */
        private val REDEEM_TIERS = listOf(
            Triple("7d", "starter_status", "入门"),
            Triple("14d", "advanced_status", "进阶"),
            Triple("28d", "legendary_status", "巅峰"),
        )

        /**
         * 成长中心可能在哪个域名下。
         *
         * L0NE-6 用 www.workbuddy.cn，88lin 用自己凭据里的 endpoint
         * （桌面端那边落在 copilot.tencent.com），活动页又都在 www.codebuddy.cn。
         * 网关对这几个域名统一鉴权，未登录时一律 401，看不出路由存不存在——
         * 只能带着令牌逐个试，谁先返回 200 就用谁。
         */
        private val BASE_CANDIDATES = listOf(
            "https://www.workbuddy.cn",
            "https://copilot.tencent.com",
            "https://www.codebuddy.cn",
        )

        /** 任务码会拼进 URL，必须是安全的短标识。 */
        private val SAFE_CODE = Regex("^[A-Za-z0-9_.-]{1,64}$")
    }

    /** 成长中心整体不可用（企业账号、路由全都不通、凭据不被接受）。 */
    class Unavailable(message: String) : Exception(message)

    /** 一轮成长的结果。 */
    data class Outcome(
        /** 各步骤状态：任务 id → finish / skipped / failed。 */
        val tasks: Map<String, String>,
        /** 这一轮从成长中心领到的积分合计。 */
        val credits: Long,
        /** 这一轮拿到的能量合计。 */
        val energy: Long,
        /** 展示用明细，一行一条。 */
        val details: List<String>,
        /** 不可用原因；不可用时用它解释为什么没领。 */
        val note: String?,
    )

    private data class Reply(
        val status: Int,
        val code: Int?,
        val msg: String,
        val data: JSONObject?,
        /** 整段响应体：小错误文案常藏在 data.msg 里，JSON 解析不了时只能扫原文。 */
        val raw: String,
    ) {
        val httpOk: Boolean get() = status in 200..299

        /** 整段响应体的小写形式，用来认「企业账号」「已领取」这类文案。 */
        val blob: String get() = raw.lowercase()
    }

    /** 一处任务表里的一行。 */
    private data class TaskRow(
        val title: String,
        val claimable: Boolean,
    )

    /** 一个步骤的结果。 */
    private data class Step(
        val state: String,
        val credit: Long,
        val energy: Long,
        val details: List<String>,
        /** 这一步是不是断网导致的：只有断网才值得整轮补跑。 */
        val networkFailed: Boolean = false,
    )

    /* ------------------------------------------------------------------ 主流程 */

    fun run(creds: Map<String, String>, onStage: (String) -> Unit): Outcome {
        // 成长中心不可用不该把当天的签到判死——签到已经拿到结果了。
        return try {
            execute(creds, onStage)
        } catch (e: RunTimeoutException) {
            throw e
        } catch (e: Unavailable) {
            Outcome(
                tasks = mapOf(
                    "growth" to "skipped",
                    "gift" to "skipped",
                    "makeup" to "skipped",
                    "redeem" to "skipped",
                    "lottery" to "skipped",
                    "buddy" to "skipped",
                ),
                credits = 0L,
                energy = 0L,
                details = emptyList(),
                note = e.message,
            )
        }
    }

    private fun execute(creds: Map<String, String>, onStage: (String) -> Unit): Outcome {
        val base = lockGrowthBase(creds)
        val headers = headers(creds, base)

        val tasks = linkedMapOf<String, String>()
        var credits = 0L
        var energy = 0L
        var networkFailed = false
        val details = mutableListOf<String>()

        // 1. 成长任务（云端桌面口径 + 小程序口径 + 等级族）
        onStage("正在领取成长任务…")
        val growth = step { claimGrowthTasks(base, headers) }
        tasks["growth"] = growth.state
        credits += growth.credit
        energy += growth.energy
        networkFailed = networkFailed || growth.networkFailed
        details += growth.details

        // 2/3. 新手礼包与一次性补偿
        onStage("正在领取礼包…")
        val gift = step { claimGifts(base, headers) }
        tasks["gift"] = gift.state
        credits += gift.credit
        networkFailed = networkFailed || gift.networkFailed
        details += gift.details

        // 4. 活动页任务
        onStage("正在领取活动奖励…")
        val campaign = step { claimCampaign(base, headers) }
        tasks["growth"] = mergeState(tasks["growth"], campaign.state)
        credits += campaign.credit
        networkFailed = networkFailed || campaign.networkFailed
        details += campaign.details

        // 5. 断登补登
        onStage("正在查看连登状态…")
        val makeup = step { makeup(base, headers) }
        tasks["makeup"] = makeup.state
        networkFailed = networkFailed || makeup.networkFailed
        details += makeup.details

        // 6. 连登兑换
        val redeem = step { redeem(base, headers) }
        tasks["redeem"] = redeem.state
        credits += redeem.credit
        energy += redeem.energy
        networkFailed = networkFailed || redeem.networkFailed
        details += redeem.details

        // 7. 盲盒抽奖
        val lottery = step { lottery(base, headers) }
        tasks["lottery"] = lottery.state
        credits += lottery.credit
        networkFailed = networkFailed || lottery.networkFailed
        details += lottery.details

        // 8/9. Buddy 盲盒与旅行礼物
        val buddy = step { buddy(base, headers) }
        tasks["buddy"] = buddy.state
        credits += buddy.credit
        networkFailed = networkFailed || buddy.networkFailed
        details += buddy.details

        return Outcome(
            tasks = tasks,
            credits = credits,
            energy = energy,
            details = details,
            note = null,
        )
    }

    /** 一步失败不许带倒整轮：只有断网要记下来让上层补跑。 */
    private inline fun step(block: () -> Step): Step = try {
        block()
    } catch (e: RunTimeoutException) {
        throw e
    } catch (e: Unavailable) {
        Step("skipped", 0L, 0L, listOf(e.message.orEmpty()))
    } catch (e: IOException) {
        Step("failed", 0L, 0L, listOf("网络不通：${e.message?.take(24) ?: "连接失败"}"), networkFailed = true)
    } catch (e: Exception) {
        Step("failed", 0L, 0L, listOf("失败：${e.message?.take(24) ?: "未知错误"}"))
    }

    private fun mergeState(a: String?, b: String): String = when {
        a == "finish" || b == "finish" -> "finish"
        a == "failed" || b == "failed" -> "failed"
        else -> "skipped"
    }

    /* ------------------------------------------------------------------ 域名 */

    /**
     * 锁定一个真的挂着成长中心路由的域名。
     *
     * 网关统一鉴权，未登录时一律 401；只有带对令牌时，路由缺失才会露出来。
     *
     * 全部候选都 401 时不能当成「登录过期」：同一枚令牌刚签到成功，
     * 说明它没过期，只是成长中心不认这种凭据。
     */
    private fun lockGrowthBase(creds: Map<String, String>): String {
        var lastError: String? = null
        for (candidate in BASE_CANDIDATES) {
            val reply = try {
                get("$candidate/v2/activity/growth/tasks", headers(creds, candidate))
            } catch (e: IOException) {
                lastError = "网络不通"
                continue
            }
            if (reply.status == 401) {
                lastError = "成长中心不认当前凭据"
                continue
            }
            if (reply.status == 403 && isEnterprise(reply)) {
                throw Unavailable("企业账号不支持成长中心")
            }
            if (reply.httpOk) return candidate
            lastError = reply.msg.ifBlank { "HTTP ${reply.status}" }
        }
        throw Unavailable("成长中心不可用${lastError?.let { "（$it）" } ?: ""}")
    }

    /* ------------------------------------------------------------------ 成长任务 */

    private fun claimGrowthTasks(base: String, headers: Map<String, String>): Step {
        val rows = linkedMapOf<String, Pair<TaskRow, Map<String, String>>>()

        // 三处任务表互不为超集：桌面口径、小程序口径、等级族（无 /v2 前缀）。
        collect(rows, base, headers) { "$base/v2/activity/growth/tasks" }
        collect(rows, base, headers + mapOf(MP_HEADER to MP_VALUE)) { "$base/v2/activity/growth/tasks" }
        collect(rows, base, headers) { "$base/activity/growth/tasks" }

        var credit = 0L
        var energy = 0L
        var claimedAny = false
        val details = mutableListOf<String>()
        for ((code, entry) in rows) {
            val (row, rowHeaders) = entry
            if (!row.claimable) continue
            val result = claimTask(base, code, rowHeaders) ?: continue
            claimedAny = true
            credit += result.credit
            energy += result.energy
            details += if (result.already) {
                "「${row.title}」已领过"
            } else {
                "「${row.title}」+${result.credit} 积分"
            }
        }
        return Step(
            state = if (claimedAny) "finish" else "skipped",
            credit = credit,
            energy = energy,
            details = details,
        )
    }

    private fun collect(
        sink: MutableMap<String, Pair<TaskRow, Map<String, String>>>,
        base: String,
        headers: Map<String, String>,
        url: () -> String,
    ) {
        val reply = try {
            get(url(), headers)
        } catch (e: IOException) {
            return
        }
        if (reply.status == 401) return
        if (!reply.httpOk) return
        val tasks = reply.data?.optJSONArray("tasks") ?: return
        for (index in 0 until tasks.length()) {
            val task = tasks.optJSONObject(index) ?: continue
            val code = sequenceOf("task_code", "code")
                .map { task.optString(it).trim() }
                .firstOrNull { it.isNotEmpty() }
                ?.takeIf { SAFE_CODE.matches(it) }
                ?: continue
            val title = sequenceOf("title", "name")
                .map { task.optString(it).trim() }
                .firstOrNull { it.isNotEmpty() }
                ?: code
            val status = sequenceOf("accept_status", "status")
                .map { task.optString(it).trim().lowercase() }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
            val claimed = status == "claimed" || flag(task.opt("claimed"))
            val progress = task.optJSONObject("progress")
            val current = longOrNull(progress?.opt("current")) ?: 0L
            val target = longOrNull(progress?.opt("target")) ?: 0L
            // 只认服务端已经判完成的两类：状态是 completed，或进度已经够了。
            // 「接了单但没做完」不算——那需要真的去用 WorkBuddy，不是这里能做的事。
            val claimable = !claimed &&
                !flag(task.opt("locked")) &&
                (status == "completed" || (target > 0L && current >= target))
            val existing = sink[code]
            val merged = if (existing == null) {
                TaskRow(title, claimable)
            } else {
                TaskRow(existing.first.title, existing.first.claimable || claimable)
            }
            sink[code] = merged to headers
        }
    }

    /** 领一个任务奖励：路径与请求头都有两种形态，都试过再放弃。 */
    private fun claimTask(base: String, code: String, headers: Map<String, String>): Claimed? {
        val attempts = listOf(
            "$base/v2/activity/growth/tasks/$code/claim" to headers,
            "$base/activity/growth/tasks/$code/claim" to headers,
            // 上游的降级口径：加上 web 渠道的头再试一次同一路径。
            "$base/activity/growth/tasks/$code/claim" to headers + mapOf(
                "x-client-platform" to "web",
                "Referer" to "$base/profile/growth-center",
            ),
        )
        for ((path, attemptHeaders) in attempts) {
            val reply = try {
                post(path, JSONObject(), attemptHeaders)
            } catch (e: IOException) {
                return null
            }
            if (reply.status == 401) return null
            if (reply.status == 404 || reply.status == 405) continue
            if (reply.status == 403 && isEnterprise(reply)) {
                throw Unavailable("企业账号不支持成长中心")
            }
            if (!reply.httpOk) return null
            if (reply.code != null && reply.code != 0) return null
            val data = reply.data
            val already = flag(data?.opt("already_claimed")) ||
                data?.opt("claimed") == true ||
                reply.blob.contains("已领取") ||
                reply.blob.contains("already_claimed")
            val credit = longOrNull(data?.opt("credit")) ?:
                longOrNull(data?.opt("reward_credit")) ?: 0L
            val energy = longOrNull(data?.opt("energy")) ?:
                longOrNull(data?.opt("reward_energy")) ?: 0L
            // 回执必须带实际奖励或明确的已领凭据，不能拿一个 200 冒充领到了。
            if (credit <= 0L && energy <= 0L && !already && data?.opt("claimed") != true) {
                continue
            }
            return Claimed(credit, energy, already)
        }
        return null
    }

    private data class Claimed(
        val credit: Long,
        val energy: Long,
        val already: Boolean,
    )

    /* ------------------------------------------------------------------ 礼包 */

    private fun claimGifts(base: String, headers: Map<String, String>): Step {
        var credit = 0L
        var any = false
        val details = mutableListOf<String>()
        val pairs = listOf(
            Triple("新手礼包", "/billing/meter/check-gift-claimed", "/billing/meter/claim-gift"),
            Triple("补偿积分", "/billing/meter/compensation-status", "/billing/meter/claim-compensation"),
        )
        for ((label, statusPath, claimPath) in pairs) {
            val status = postFirst(base, statusPath, headers) ?: continue
            if (status.status == 401) continue
            if (!status.httpOk) continue
            val data = status.data ?: continue
            if (!flag(data.opt("active"))) continue
            if (flag(data.opt("claimed"))) continue
            val expected = longOrNull(data.opt("credit_num")) ?: 0L
            if (expected <= 0L) continue
            val claim = postFirst(base, claimPath, headers) ?: continue
            if (claim.status == 401) continue
            if (!claim.httpOk || (claim.code != null && claim.code != 0)) continue
            val got = longOrNull(claim.data?.opt("credit")) ?: expected
            if (got <= 0L) continue
            credit += got
            any = true
            details += "$label +$got 积分"
        }
        return Step(if (any) "finish" else "skipped", credit, 0L, details)
    }

    /** 这两个接口在上游一条带 `/v2` 一条不带，两个路径都试。 */
    private fun postFirst(base: String, path: String, headers: Map<String, String>): Reply? {
        for (candidate in listOf("$base$path", "$base/v2$path")) {
            val reply = try {
                post(candidate, JSONObject(), headers)
            } catch (e: IOException) {
                return null
            }
            if (reply.status == 404 || reply.status == 405) continue
            return reply
        }
        return null
    }

    /* ------------------------------------------------------------------ 活动页 */

    /**
     * 活动页任务：活动码只从官方横幅里取，不内置任何活动码（活动码会过期）。
     *
     * 活动域的上游一份用 www.codebuddy.cn、一份用成长中心的域名，两边都试。
     */
    private fun claimCampaign(base: String, headers: Map<String, String>): Step {
        val mpHeaders = headers + mapOf(MP_HEADER to MP_VALUE)
        val bases = (listOf(base) + BASE_CANDIDATES).distinct()
        var credit = 0L
        var any = false
        val details = mutableListOf<String>()
        for (campaignBase in bases) {
            val codes = campaignCodes(campaignBase, headers)
            if (codes.isEmpty()) continue
            for (code in codes) {
                val reply = try {
                    get("$campaignBase/portal/activity/tasks?activity_code=$code", mpHeaders)
                } catch (e: IOException) {
                    continue
                }
                if (reply.status == 401) continue
                if (reply.status == 404 || reply.status == 405) continue
                if (!reply.httpOk) continue
                val tasks = reply.data?.optJSONArray("tasks") ?: continue
                val progress = reply.data?.optJSONArray("progress")
                for (index in 0 until tasks.length()) {
                    val task = tasks.optJSONObject(index) ?: continue
                    if (task.optInt("enabled", 1) == 0) continue
                    val taskCode = task.optString("task_code").trim()
                        .takeIf { SAFE_CODE.matches(it) } ?: continue
                    val row = progressRow(progress, taskCode)
                    if (row?.optString("claimed_at").orEmpty().isNotEmpty()) continue
                    val target = longOrNull(task.opt("target_count")) ?: 0L
                    val current = longOrNull(row?.opt("progress")) ?: 0L
                    val done = row?.optString("completed_at").orEmpty().isNotEmpty() ||
                        (target > 0L && current >= target)
                    if (!done) continue
                    val claim = try {
                        post(
                            "$campaignBase/portal/activity/tasks/$taskCode/claim?activity_code=$code",
                            JSONObject(),
                            mpHeaders,
                        )
                    } catch (e: IOException) {
                        continue
                    }
                    if (claim.status == 401) continue
                    if (!claim.httpOk || (claim.code != null && claim.code != 0)) continue
                    val got = longOrNull(claim.data?.opt("credit"))
                        ?: longOrNull(task.opt("reward_credit"))
                        ?: 0L
                    credit += got
                    any = true
                    details += "活动奖励 +$got 积分"
                }
            }
            if (any) break
        }
        return Step(if (any) "finish" else "skipped", credit, 0L, details)
    }

    private fun progressRow(progress: org.json.JSONArray?, taskCode: String): JSONObject? {
        if (progress == null) return null
        for (index in 0 until progress.length()) {
            val row = progress.optJSONObject(index) ?: continue
            if (row.optString("task_code").trim() == taskCode) return row
        }
        return null
    }

    /** 从官方横幅里找活动码：横幅跳转链接里的 activity_code 参数。 */
    private fun campaignCodes(base: String, headers: Map<String, String>): List<String> {
        val out = linkedSetOf<String>()
        val reply = try {
            get("$base/v2/activity/workbuddy/banner", headers)
        } catch (e: IOException) {
            return emptyList()
        }
        if (!reply.httpOk) return emptyList()
        val data = reply.data ?: return emptyList()
        val action = data.optJSONObject("action")
        for (key in listOf("url", "fallback_url")) {
            val link = action?.optString(key).orEmpty()
            if (link.isEmpty()) continue
            val marker = "activity_code="
            val index = link.indexOf(marker)
            if (index < 0) continue
            val raw = link.substring(index + marker.length)
            val value = raw.substringBefore('&').substringBefore('"')
            if (SAFE_CODE.matches(value)) out += value
        }
        return out.toList()
    }

    /* ------------------------------------------------------------------ 补登 */

    /**
     * 断登补登：先读服务端日历再挑断点，绝不靠本地时钟猜。
     *
     * 补登卡是稀缺的（只能补当月），所以一轮只补最近的一张，剩下的留给下一轮。
     */
    private fun makeup(base: String, headers: Map<String, String>): Step {
        val streakReply = get("$base/v2/activity/growth/streak", headers)
        if (!streakReply.httpOk) return Step("skipped", 0L, 0L, emptyList())
        val cards = streakReply.data?.opt("makeup_cards")
        val balance = when (cards) {
            is JSONObject -> longOrNull(cards.opt("balance")) ?: 0L
            else -> longOrNull(cards) ?: 0L
        }
        if (balance <= 0L) return Step("skipped", 0L, 0L, emptyList())

        val heatmapReply = get("$base/v2/activity/growth/heatmap", headers)
        if (!heatmapReply.httpOk) return Step("skipped", 0L, 0L, emptyList())
        val heatmap = heatmapReply.data ?: return Step("skipped", 0L, 0L, emptyList())

        val today = parseDate(heatmap.optJSONObject("today")?.optString("date"))
            ?: return Step("skipped", 0L, 0L, emptyList())
        val launch = parseDate(streakReply.data?.optString("launch_date"))
        val madeUp = streakReply.data?.optJSONObject("streak")
            ?.optJSONArray("makeup_dates")
            ?.let { array -> (0 until array.length()).mapNotNull { parseDate(array.optString(it)) }.toSet() }
            ?: emptySet()
        val cells = heatmap.optJSONArray("cells") ?: return Step("skipped", 0L, 0L, emptyList())

        val candidates = mutableListOf<LocalDate>()
        for (index in 0 until cells.length()) {
            val cell = cells.optJSONObject(index) ?: continue
            val day = parseDate(cell.optString("date")) ?: continue
            if (!day.isBefore(today)) continue
            if (day.month != today.month || day.year != today.year) continue
            if (launch != null && day.isBefore(launch)) continue
            if (day in madeUp) continue
            val score = longOrNull(cell.opt("score")) ?: continue
            if (score != 0L) continue
            candidates += day
        }
        if (candidates.isEmpty()) return Step("skipped", 0L, 0L, emptyList())

        val target = candidates.sortedDescending().first().toString()
        val reply = try {
            post(
                "$base/v2/activity/growth/makeup-cards/use",
                JSONObject().put("target_date", target),
                headers,
            )
        } catch (e: IOException) {
            return Step("failed", 0L, 0L, listOf("网络不通"), networkFailed = true)
        }
        if (!reply.httpOk || (reply.code != null && reply.code != 0)) {
            return Step("skipped", 0L, 0L, emptyList())
        }
        val left = when (val value = reply.data?.opt("makeup_cards")) {
            is JSONObject -> longOrNull(value.opt("balance")) ?: (balance - 1)
            else -> longOrNull(value) ?: (balance - 1)
        }
        return Step(
            state = "finish",
            credit = 0L,
            energy = 0L,
            details = listOf("补登 $target（剩 $left 张卡）"),
        )
    }

    /* ------------------------------------------------------------------ 兑换 */

    private fun redeem(base: String, headers: Map<String, String>): Step {
        val summary = get("$base/v2/activity/growth/redeem/summary", headers)
        if (!summary.httpOk) return Step("skipped", 0L, 0L, emptyList())
        val data = summary.data ?: return Step("skipped", 0L, 0L, emptyList())
        var credit = 0L
        var energy = 0L
        var any = false
        val details = mutableListOf<String>()
        for ((tier, statusKey, label) in REDEEM_TIERS) {
            val status = data.optString(statusKey).trim().lowercase()
            // 字段缺失时不该无脑 POST：接口改版了不能对三档一齐试。
            if (status.isEmpty() || status == "claimed" || status == "locked") continue
            val reply = try {
                post(
                    "$base/v2/activity/growth/redeem",
                    JSONObject().put("tier", tier).put("client_token", clientToken()),
                    headers,
                )
            } catch (e: IOException) {
                continue
            }
            if (reply.status == 403 && reply.blob.contains("连登天数不足")) continue
            if (!reply.httpOk || (reply.code != null && reply.code != 0)) continue
            val got = longOrNull(reply.data?.opt("credit_granted")) ?: 0L
            credit += got
            energy += longOrNull(reply.data?.opt("energy_granted")) ?: 0L
            any = true
            details += if (got > 0L) "连登兑换「$label」+$got 积分" else "连登兑换「$label」"
        }
        return Step(if (any) "finish" else "skipped", credit, energy, details)
    }

    /* ------------------------------------------------------------------ 盲盒 */

    private fun lottery(base: String, headers: Map<String, String>): Step {
        val chances = get("$base/v2/activity/growth/lottery/chances", headers)
        if (!chances.httpOk) return Step("skipped", 0L, 0L, emptyList())
        val balance = longOrNull(chances.data?.opt("balance")) ?: 0L
        if (balance <= 0L) return Step("skipped", 0L, 0L, emptyList())
        var drawn = 0
        var credit = 0L
        val details = mutableListOf<String>()
        while (drawn < MAX_LOTTERY_PER_RUN) {
            val reply = try {
                post(
                    "$base/v2/activity/growth/lottery/draw",
                    JSONObject().put("client_token", clientToken()),
                    headers,
                )
            } catch (e: IOException) {
                break
            }
            if (!reply.httpOk || (reply.code != null && reply.code != 0)) break
            val prize = reply.data?.opt("prize_name") ?: reply.data?.opt("prize")
            val name = when (prize) {
                null -> "未知"
                is String -> prize
                else -> prize.toString()
            }
            val needsAddress = flag(reply.data?.opt("need_address")) ||
                flag(reply.data?.opt("require_address"))
            credit += longOrNull(reply.data?.opt("credit")) ?: 0L
            details += "开盲盒获得：$name" +
                if (needsAddress) "（实物奖，需在成长中心填写收件信息）" else ""
            drawn++
        }
        return Step(if (drawn > 0) "finish" else "skipped", credit, 0L, details)
    }

    /* ------------------------------------------------------------------ Buddy */

    private fun buddy(base: String, headers: Map<String, String>): Step {
        var credit = 0L
        var any = false
        val details = mutableListOf<String>()

        // 旅行礼物：只有已经回来的那趟才领。
        val travel = get("$base/v2/activity/growth/buddy/travel/status", headers)
        var travelState = ""
        if (travel.httpOk) {
            val data = travel.data
            travelState = data?.optString("state")?.trim()?.lowercase().orEmpty()
            if (travelState == "arrived") {
                val recordId = data?.optString("record_id")?.trim().orEmpty()
                if (recordId.isNotEmpty()) {
                    val claim = try {
                        post(
                            "$base/v2/activity/growth/buddy/travel/claim",
                            JSONObject().put("record_id", recordId),
                            headers,
                        )
                    } catch (e: IOException) {
                        null
                    }
                    if (claim != null && claim.httpOk && (claim.code == null || claim.code == 0)) {
                        val got = longOrNull(claim.data?.opt("reward_credit")) ?: 0L
                        credit += got
                        any = true
                        details += "领旅行礼物 +$got 积分"
                        // 礼物领回来了，Buddy 才算空闲下来
                        travelState = "idle"
                    }
                }
            }
        }

        // Buddy 盲盒：能量没有别的出口，攒够了就开。
        // 但开盒可能覆盖旅行记录——旅行还没结束、礼物没领回来时不能开。
        if (travelState != "idle") {
            return Step(if (any) "finish" else "skipped", credit, 0L, details)
        }
        val quota = get("$base/v2/activity/growth/buddy/quota", headers)
        if (quota.httpOk) {
            val affordable = longOrNull(quota.data?.opt("affordable")) ?: 0L
            val maxOpen = longOrNull(quota.data?.opt("max_open_count")) ?: 1L
            if (affordable > 0L) {
                val count = minOf(affordable, maxOf(1L, maxOpen))
                val open = try {
                    post(
                        "$base/v2/activity/growth/buddy/open",
                        JSONObject().put("count", count).put("client_token", clientToken()),
                        headers,
                    )
                } catch (e: IOException) {
                    null
                }
                if (open != null && open.httpOk && (open.code == null || open.code == 0)) {
                    val name = sequenceOf("buddy", "name", "buddies")
                        .map { open.data?.opt(it) }
                        .firstOrNull { it != null && it.toString().isNotBlank() }
                        ?.toString()
                        ?: "新 Buddy"
                    any = true
                    details += "开 Buddy 盲盒 ×$count（$name）"
                }
            }
        }

        return Step(if (any) "finish" else "skipped", credit, 0L, details)
    }

    /* ------------------------------------------------------------------ 工具 */

    private fun headers(creds: Map<String, String>, base: String): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("User-Agent", UA)
        put("Origin", base)
        put("Referer", "$base/")
        creds["accessToken"]?.takeIf { it.isNotBlank() }
            ?.let { put("Authorization", "Bearer $it") }
        creds["uid"]?.takeIf { it.isNotBlank() }?.let { put("X-User-Id", it) }
        creds["enterpriseId"]?.takeIf { it.isNotBlank() }?.let {
            put("X-Enterprise-Id", it)
            put("X-Tenant-Id", it)
        }
        creds["domain"]?.takeIf { it.isNotBlank() }?.let { put("X-Domain", it) }
    }

    /**
     * GET 并保留状态码。
     *
     * 传输层对非 2xx 直接抛异常（传输层），
     * 这里接住转成 [Reply]：成长中心要靠状态码区分「路由不在」「企业号」「没登录」。
     */
    private fun get(url: String, headers: Map<String, String>): Reply = try {
        parse(200, http.get(url, emptyMap(), headers))
    } catch (e: HeyboxHttpException) {
        parse(e.status, e.body)
    }

    private fun post(url: String, body: JSONObject, headers: Map<String, String>): Reply = try {
        parse(200, http.postJson(url, body.toString(), emptyMap(), headers))
    } catch (e: HeyboxHttpException) {
        parse(e.status, e.body)
    }

    /**
     * 解析响应。
     *
     * 非 2xx 在传输层就抛异常了，所以这里只处理 2xx；
     * 错误码与文案从 JSON 里取，JSON 解析不了就退回正则扫原文。
     */
    private fun parse(status: Int, text: String): Reply {
        val json = runCatching { JSONObject(text) }.getOrNull()
        val code = when (val value = json?.opt("code")) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }
        val msg = sequenceOf("msg", "message", "error_description", "error")
            .map { json?.optString(it)?.trim().orEmpty() }
            .firstOrNull { it.isNotEmpty() }
            ?.takeIf { it.isNotBlank() }
            ?: json?.optJSONObject("data")?.optString("msg")?.trim().orEmpty()
            ?: Regex("\"(?:msg|message|error)\"\\s*:\\s*\"([^\"]{1,120})\"")
                .find(text)?.groupValues?.getOrNull(1).orEmpty()
        return Reply(
            status = status,
            code = code,
            msg = msg,
            data = json?.optJSONObject("data"),
            raw = text,
        )
    }

    /** 企业账号访问成长中心一律被拒：403「growth system is only available for personal users」。 */
    private fun isEnterprise(reply: Reply): Boolean {
        val blob = reply.blob
        return blob.contains("growth system") ||
            blob.contains("personal user") ||
            (blob.contains("成长") && blob.contains("个人")) ||
            blob.contains("enterprise")
    }

    private fun flag(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> value.trim().lowercase() in setOf("true", "1", "yes")
        else -> false
    }

    private fun longOrNull(value: Any?): Long? = when (value) {
        is Number -> value.toLong()
        is String -> value.trim().toDoubleOrNull()?.toLong()
        else -> null
    }

    private fun parseDate(value: String?): LocalDate? {
        val text = value?.trim()?.take(10).orEmpty()
        if (text.isEmpty()) return null
        return try {
            LocalDate.parse(text)
        } catch (e: DateTimeParseException) {
            null
        }
    }

    /** 活动接口要的防重放 token：官方前端是 "u-<uuid>"，缺了 /lottery/draw 直接 400。 */
    private fun clientToken(): String = "u-${UUID.randomUUID()}"
}
