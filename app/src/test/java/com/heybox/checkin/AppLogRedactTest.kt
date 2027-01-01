package com.heybox.checkin

import com.heybox.checkin.data.AppLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日志脱敏：日志会通过微信发出去，等同公开发布。
 * 这里锁死「凭据绝不进日志」——改脱敏规则时这些用例必须一起改。
 */
class AppLogRedactTest {

    @Test
    fun `论坛积分提示中的账号和明细不进入诊断`() {
        val source = "demo_creditnotice=0D0D1D0D0D0D0D0D0D424242; demo_creditbase=0D7D1234; " +
            "demo_creditrule=login-debug-value " + """{"demo_creditnotice":"0D424242","demo_creditbase":"0D1234"}"""
        val safe = AppLog.redact(source)
        assertTrue(safe.contains("demo_creditnotice"))
        assertFalse(safe.contains("424242"))
        assertFalse(safe.contains("1234"))
        assertFalse(safe.contains("login-debug-value"))
    }

    @Test
    fun `MT论坛 formhash 的 query 和 JSON 值脱敏且保留字段名`() {
        val text = "/sign?formhash=query-secret&operation=qiandao " +
            """{"formhash":"json-secret","discuz_uid":123456,"status":"ok"}"""
        val redacted = AppLog.redact(text)

        listOf("query-secret", "json-secret", "123456").forEach { assertFalse(redacted.contains(it)) }
        assertTrue(redacted.contains("formhash=<脱敏>&operation=qiandao"))
        assertTrue(redacted.contains("\"formhash\":\"<脱敏>\""))
        assertTrue(redacted.contains("\"status\":\"ok\""))
    }

    @Test
    fun `MT论坛隐藏 formhash 任意属性顺序和引号都只覆盖 value`() {
        val inputs = listOf(
            """<input type="hidden" name="formhash" value="first-secret">""" to
                """<input type="hidden" name="formhash" value="<脱敏>">""",
            "<INPUT value='second-secret' disabled NAME = 'FORMHASH' type=hidden />" to
                "<INPUT value='<脱敏>' disabled NAME = 'FORMHASH' type=hidden />",
            "<input\nvalue=third-secret name=formhash/>" to
                "<input\nvalue=<脱敏> name=formhash/>",
            """<input data-note="a > b" value="fourth-secret" name="formhash">""" to
                """<input data-note="a > b" value="<脱敏>" name="formhash">""",
        )

        inputs.forEach { (input, expected) -> assertEquals(expected, AppLog.redact(input)) }
    }

    @Test
    fun `普通 input 和属性内容里的 name 字样不会被误当 formhash 字段`() {
        val text = """<input name="operation" value="qiandao"><input data-name="formhash" value="visible">""" +
            """<input title=" name='formhash' " value="ordinary">"""

        assertEquals(text, AppLog.redact(text))
    }

    @Test
    fun `Discuz 任意站点前缀的 auth 和 saltkey Cookie 值脱敏`() {
        val text = "AbC_2132_auth=auth-secret; AbC_2132_saltkey=salt-secret; theme=dark\n" +
            "other_auth = 'quoted-secret'; PREFIX_saltkey=\"double-secret\"; operation=qiandao"
        val redacted = AppLog.redact(text)

        listOf("auth-secret", "salt-secret", "quoted-secret", "double-secret")
            .forEach { assertFalse(redacted.contains(it)) }
        assertTrue(redacted.contains("AbC_2132_auth=<脱敏>; AbC_2132_saltkey=<脱敏>; theme=dark"))
        assertTrue(redacted.contains("other_auth = '<脱敏>'"))
        assertTrue(redacted.contains("PREFIX_saltkey=\"<脱敏>\"; operation=qiandao"))
    }

    @Test
    fun `Discuz Cookie 的 JSON 表达同样脱敏`() {
        val text = """{"AbC_2132_auth":"auth-secret","ABC_2132_saltkey":"salt-secret","status":"ok"}"""

        assertEquals(
            """{"AbC_2132_auth":"<脱敏>","ABC_2132_saltkey":"<脱敏>","status":"ok"}""",
            AppLog.redact(text),
        )
    }

    @Test
    fun `MT论坛 discuz_uid 脚本变量脱敏但保留引号和其它变量`() {
        val text = "<script>var discuz_uid = '246810'; discuz_uid=\"135790\"; " +
            "discuz_uid=987654; discuz_boardid=7; other_discuz_uid=42;</script>"
        val redacted = AppLog.redact(text)

        assertEquals(
            "<script>var discuz_uid = '<脱敏>'; discuz_uid=\"<脱敏>\"; " +
                "discuz_uid=<脱敏>; discuz_boardid=7; other_discuz_uid=42;</script>",
            redacted,
        )
    }

    @Test
    fun `MT论坛 HTML 先整体脱敏再截断不会泄露隐藏字段片段`() {
        val body = "A".repeat(1_300) +
            """<input value="csrf-secret-value" name="formhash">""" + "B".repeat(1_300)
        val summary = AppLog.summarizeBody(body)

        assertTrue(summary.contains("已省略"))
        assertFalse(summary.contains("csrf-secret"))
    }

    @Test
    fun `query 参数里的凭据被替换`() {
        val text = "https://api.xiaoheihe.cn/task/list_v2/?heybox_id=100000777&pkey=abcdef&hkey=xyz&nonce=n1"
        val redacted = AppLog.redact(text)

        assertFalse(redacted.contains("100000777"))
        assertFalse(redacted.contains("abcdef"))
        assertFalse(redacted.contains("xyz"))
        assertFalse(redacted.contains("n1"))
        assertTrue(redacted.contains("heybox_id="))
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `JSON 字段里的凭据被替换`() {
        val text = """{"pkey":"secretvalue","heybox_id":"100000777","status":"ok"}"""
        val redacted = AppLog.redact(text)

        assertFalse(redacted.contains("secretvalue"))
        assertFalse(redacted.contains("100000777"))
        assertTrue(redacted.contains("\"status\":\"ok\""))
    }

    @Test
    fun `userid 也是账号 id，一样要脱敏`() {
        // 小黑盒的 userid 与 heybox_id 是同一个值：接口返回里出现就必须脱敏
        val text = """{"userid":"100000777","account_detail":{"userid":"100000777"}}"""
        val redacted = AppLog.redact(text)

        assertFalse(redacted.contains("100000777"))
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `数字形态的 userid 也要脱敏`() {
        // /task/list_v2/ 返回的 userid 是纯数字，字符串规则盖不住
        val text = """{"user":{"userid":100000777,"battery":5},"status":"ok"}"""
        val redacted = AppLog.redact(text)

        assertFalse(redacted.contains("100000777"))
        assertTrue(redacted.contains("\"battery\":5"))
    }

    @Test
    fun `Cookie 头整体替换`() {
        val text = "Cookie: pkey=abcdef; x_xhh_tokenid=Btokenvalue; x_heybox_id=100000777"
        val redacted = AppLog.redact(text)

        assertFalse(redacted.contains("abcdef"))
        assertFalse(redacted.contains("Btokenvalue"))
        assertFalse(redacted.contains("13800138000"))
    }

    @Test
    fun `手机号被替换`() {
        val redacted = AppLog.redact("手机号 13800138000 已发送")
        assertFalse(redacted.contains("13800138000"))
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `设备标识与签名参数被替换`() {
        val text = "imei=abc-def-123&device_id=uuid-value&_time=1700000000&_rnd=rand"
        val redacted = AppLog.redact(text)

        assertFalse(redacted.contains("abc-def-123"))
        assertFalse(redacted.contains("uuid-value"))
        assertFalse(redacted.contains("1700000000"))
        assertFalse(redacted.contains("rand"))
    }

    @Test
    fun `无害内容保持原样`() {
        val text = """{"status":"ok","result":{"exp":90,"coin":300},"msg":""}"""
        assertEquals(text, AppLog.redact(text))
    }

    @Test
    fun `账号 id 只留尾号也足够定位问题`() {
        // 诊断里已经用「尾号」这种写法，日志沿用同一套习惯
        val redacted = AppLog.redact("账号 100000777 登录成功")
        assertTrue(redacted.contains("100000777"))
    }

    @Test
    fun `长响应体截断但保留头尾`() {
        val body = "A".repeat(5_000) + "标记尾巴"
        val summary = AppLog.summarizeBody(body)

        assertTrue(summary.length < body.length)
        assertTrue(summary.contains("已省略"))
        assertTrue(summary.contains("标记尾巴"))
    }

    @Test
    fun `其他平台的会话凭据也要脱敏`() {
        // 森空岛换凭据的响应带 cred；杉果刷新带 refreshToken；这些以前都按原样进日志
        val text = """{"cred":"cred-secret","token":"sign-secret","refreshToken":"refresh-secret","access_token":"access-secret","oauth_token":"oauth-secret"}"""
        val redacted = AppLog.redact(text)

        listOf("cred-secret", "sign-secret", "refresh-secret", "access-secret", "oauth-secret")
            .forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `天翼云盘换会话的响应一个凭据都不能漏`() {
        // sessionKey / sessionSecret / familySessionKey / familySessionSecret 是精确键名匹配，必须各列一次；loginName 多半是手机号或邮箱
        val text = """{"res_code":0,"accessToken":"access-secret","refreshToken":"refresh-secret",""" +
            """"familySessionKey":"fam-key-secret","familySessionSecret":"fam-secret-secret",""" +
            """"loginName":"user@example.com","sessionKey":"session-secret","sessionSecret":"secret-secret"}"""
        val redacted = AppLog.redact(text)

        listOf("access-secret", "refresh-secret", "fam-key-secret", "fam-secret-secret", "session-secret", "secret-secret")
            .forEach { assertFalse(it, redacted.contains(it)) }
        assertFalse(redacted.contains("user@example.com"))
        assertTrue(redacted.contains("\"res_code\":0"))
    }

    @Test
    fun `天翼云盘的回调地址和扫码票据也要脱敏`() {
        // 回调地址里带着一次性的登录票据；uuid / lt / paramId / reqId 是轮询用的票据
        val text = "redirectUrl=https://m.cloud.189.cn/cb?paras=TICKET-1&sign=SIGN-1 " +
            "uuid=UUID-1&encryuuid=ENCRY-1&lt=LT-1&paramId=PARAM-1&reqId=REQ-1"
        val redacted = AppLog.redact(text)

        listOf("TICKET-1", "UUID-1", "ENCRY-1", "LT-1", "PARAM-1", "REQ-1")
            .forEach { assertFalse(it, redacted.contains(it)) }
    }

    @Test
    fun `什么值得买的 sess 与账号 id 也要脱敏`() {
        val text = """{"sess":"sess-secret","smzdm_id":"123456789","data":{"base":{"user_smzdm_id":"123456789","display_name":"值友"}}}"""
        val redacted = AppLog.redact(text)

        assertFalse(redacted.contains("sess-secret"))
        assertFalse(redacted.contains("123456789"))
        assertTrue(redacted.contains("\"display_name\":\"值友\""))
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `数字形态的 smzdm_id 与 user_smzdm_id 也要脱敏`() {
        val text = """{"smzdm_id":123456789,"user_smzdm_id":987654321,"status":"ok"}"""
        val redacted = AppLog.redact(text)

        assertFalse(redacted.contains("123456789"))
        assertFalse(redacted.contains("987654321"))
        assertTrue(redacted.contains("\"status\":\"ok\""))
    }

    @Test
    fun `天翼云盘被拒时的英文说明照常保留`() {
        // 这些是排错要用的信息，不含凭据
        val text = """{"res_message":"error in login get unifyAccountInfo is null","res_code":"UserInvalidOpenToken","errorMsg":"cookieUserSession is null or invalid","errorCode":"InvalidSessionKey","status":-106}"""
        assertEquals(text, AppLog.redact(text))
    }

    @Test
    fun `截断点劈开凭据值时也不会漏出片段`() {
        // 旧实现先截断再脱敏：切点落在值中间，缺了收尾引号，正则匹配不上
        val body = "A".repeat(1_300) + """"token":"secret-token-123"""" + "B".repeat(1_300)
        val summary = AppLog.summarizeBody(body)

        assertTrue(summary.contains("已省略"))
        assertFalse(summary.contains("secret-token-123"))
    }

    @Test
    fun `B站设备 ID 也要脱敏`() {
        // 诊断包会原样发出来；buvid3/buvid4 是设备身份，finger/spi 的 b_3/b_4 也要盖住
        val text = """{"buvid3":"B3-secret","buvid4":"B4-secret","buvid_fp":"FP-secret","data":{"b_3":"B3-raw","b_4":"B4-raw"}}"""
        val redacted = AppLog.redact(text)

        listOf("B3-secret", "B4-secret", "FP-secret", "B3-raw", "B4-raw")
            .forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `vivo 社区的会话 Cookie 与 openId 也要脱敏`() {
        val text = """{"sessionId":"sid-secret","cookieId":"cid-secret","openId":"abcdef0123456789","refresh_token":"rt-secret","bbsName":"玩家昵称"}"""
        val redacted = AppLog.redact(text)

        listOf("sid-secret", "cid-secret", "abcdef0123456789", "rt-secret")
            .forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("\"bbsName\":\"玩家昵称\""))
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `vivo 社区登录回跳 URL 里的 openid 与 sessionId 查询参数被替换`() {
        val text = "https://bbs.vivo.com.cn/newbbs/?openid=abcdef0123456789&sessionId=sid-secret&refresh_token=rt-secret"
        val redacted = AppLog.redact(text)

        listOf("abcdef0123456789", "sid-secret", "rt-secret")
            .forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("openid="))
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `再漫画的登录 Cookie 与账号密码也要脱敏`() {
        val text = """{"lginfo":"lginfo-secret","addinfo":"addinfo-secret","passwd":"pwd-secret","username":"user-secret","token":"jwt-secret"}"""
        val redacted = AppLog.redact(text)

        listOf("lginfo-secret", "addinfo-secret", "pwd-secret", "user-secret", "jwt-secret")
            .forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `再漫画登录 query 里的 username 与 passwd 被替换`() {
        val text = "https://i.zaimanhua.com/lpi/v1/login/passwd?username=user-secret&passwd=pwd-secret"
        val redacted = AppLog.redact(text)

        listOf("user-secret", "pwd-secret").forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("username="))
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `起点读书的签名与登录 Cookie 也要脱敏`() {
        val text = """{"QDInfo":"qdinfo-secret","SDKSign":"sdksign-secret","ywkey":"ywkey-secret","ywguid":"517242860"}"""
        val redacted = AppLog.redact(text)

        listOf("qdinfo-secret", "sdksign-secret", "ywkey-secret", "517242860")
            .forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `起点读书登录 query 里的签名与 Cookie 被替换`() {
        val text = "https://h5.if.qidian.com/argus/api/v2/checkin/checkin?QDInfo=qdinfo-secret&SDKSign=sdksign-secret&ywkey=ywkey-secret&ywguid=517242860"
        val redacted = AppLog.redact(text)

        listOf("qdinfo-secret", "sdksign-secret", "ywkey-secret", "517242860")
            .forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `百度网盘的 BDUSS 与 STOKEN 也要脱敏`() {
        val text = """{"BDUSS":"bduss-secret","STOKEN":"stoken-secret"}"""
        val redacted = AppLog.redact(text)

        listOf("bduss-secret", "stoken-secret").forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `WorkBuddy 令牌与账号标识也要脱敏`() {
        val text =
            """{"accessToken":"wb-access-secret","refreshToken":"wb-refresh-secret","uid":"wb-uid-9","enterpriseId":"wb-ent-7","state":"wb-state-1"}"""
        val redacted = AppLog.redact(text)

        listOf("wb-access-secret", "wb-refresh-secret", "wb-uid-9", "wb-ent-7", "wb-state-1")
            .forEach { assertFalse(it, redacted.contains(it)) }
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `WorkBuddy 授权轮询 query 里的 state 被替换`() {
        val text = "https://www.codebuddy.cn/v2/plugin/auth/token?state=wb-state-1&platform=workbuddy"
        val redacted = AppLog.redact(text)

        assertFalse(redacted.contains("wb-state-1"))
        assertTrue(redacted.contains("platform=workbuddy"))
        assertTrue(redacted.contains("<脱敏>"))
    }

    @Test
    fun `短响应体原样保留但仍脱敏`() {
        val summary = AppLog.summarizeBody("""{"pkey":"secret","status":"ok"}""")
        assertFalse(summary.contains("secret"))
        assertTrue(summary.contains("status"))
    }
}
