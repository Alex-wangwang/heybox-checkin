# MT 论坛离线模拟夹具

全部内容都是本项目新写的最小模拟 HTML/XML，UID、昵称、Cookie 前缀、formhash 和累计数均是假值，没有真实账号或会话凭据。

接口路径、formhash、`lxreward` / `lxtdays` 字段参考 qd-today/templates 的 `MT管理器论坛.har`（快照 `9f92d16882ba5f8c9d097ab7983edfbc3df71a6f`）；匿名页面的 `discuz_uid = '0'` 和“您需要先登录才能继续本操作”于 2026-12-30 公开只读访问确认。

`desktop_signed.html` 按 2026-12-30 登录后的桌面页观察重建：`.lineB > .qdleft` 下为空的 `span.btn.btnvisted` 和 `.paiming > .font` 个人签到排名。图标使用论坛原拼写，排名、累计数等均为模拟值。该文件不含真实网页正文或账号数据。

`desktop_unsigned.html` 按 2026-12-31 登录后的桌面页观察重建：同一 `.lineB > .qdleft` 内，空的 `a#JD_sign.btn.J_chkitot` 指向站内每日签到，`.paiming > .font` 显示“您今天还没有签到”。此链接仅用于核对图形按钮身份，客户端不会直接跟随网页中的链接。账号和参数值均为模拟值。

`session_signed.html` 的文字按钮、`session_unsigned.html` 的待签控件、昵称结构和 `ajax_*.xml` 仅为模拟输入，不能据此声称真实签到已通过。`lxreward` 的当日/累计语义未经证实，测试要求客户端不把它计作当日积分；`lxtdays` 仅按模板的总天数使用。

测试验证的是保守状态机：只读识别身份，明确未签才提交一次，提交后重新读取页面确认；访客、挑战、未知页、HTTP/网络异常均不能误报完成。后续用户自行登录实测时若发现不同结构，应补充脱敏夹具再更新解析。

`MtForumClientTest.desktopDailyPage` 另外生成不带账号正文的桌面按钮契约输入：`.lineB .qdleft` 内的 `a/button.btn` 或 `.btnvisted`，包含文字拆分、内嵌标签、补签入口及兄弟统计区域；UID、昵称、Cookie、formhash 和统计仍全部是假值。这些用例检验明确按钮、隐藏/示例排除与冲突拒绝，不表示保存或获得了真实登录后的页面 HTML。
