// 只读取盒签当前显示的个人积分页；不返回网页正文、表单、链接或会话数据。
(function () {
    'use strict';
    if (location.origin !== 'https://www.javbus.com' || location.pathname !== '/forum/home.php') return null;
    const params = new URLSearchParams(location.search);
    function matches(key, value) {
        return params.getAll(key).length === 1 && params.get(key) === value;
    }
    if (!matches('mod', 'spacecp') || !matches('ac', 'credit') || !matches('op', 'base')) return null;
    if (document.readyState === 'loading' || !document.body) return null;
    if (/just a moment|attention required|age verification javbus|安全驗證|安全验证|人機驗證|人机验证/i.test(document.title)) {
        return {status: 'verification'};
    }
    if (/^(登錄|登入|登录)\s*-/.test(document.title) || document.querySelector('form[id^="loginform_"] input[type=password]')) {
        return {status: 'guest'};
    }

    // Discuz 的当前用户变量由已加载的页面初始化。资料页、排行榜或帖子中的 UID 不参与识别。
    const current = window.discuz_uid;
    const uid = typeof current === 'string' || typeof current === 'number' ? String(current) : '';
    const profile = document.querySelector('#um strong.vwmy a, #toptb strong.vwmy a');
    let profileUid = '';
    if (profile && profile.origin === location.origin) {
        const match = profile.pathname.match(/^\/forum\/space-uid-([0-9]+)\.html$/);
        const args = new URLSearchParams(profile.search);
        if (match) profileUid = match[1];
        else if (profile.pathname === '/forum/home.php' && args.get('mod') === 'space') {
            profileUid = args.get('uid') || '';
        }
    }
    const logout = Array.from(document.querySelectorAll('#um a, #toptb a')).some(function (link) {
        if (link.origin !== location.origin || link.pathname !== '/forum/member.php') return false;
        const args = new URLSearchParams(link.search);
        return args.get('mod') === 'logging' && args.get('action') === 'logout';
    });
    const rows = [];
    function visible(node) {
        return !node.closest('nav,header,footer,aside,blockquote,code,pre,template,noscript,.menu,.help,.example,.hidden,[hidden],[aria-hidden=true i]') &&
            node.getClientRects().length > 0 && getComputedStyle(node).visibility === 'visible';
    }
    // 标签和数字可能包在同一个 span 内，只跳过标签本身及兑换链接。
    function valueOf(item, label) {
        return Array.from(item.childNodes).map(function (node) {
            if (node.nodeType === 3) return node.textContent;
            if (node.nodeType !== 1 || node === label || node.matches('a.xi2,ul,ol,script,style') || !visible(node)) return '';
            return valueOf(node, label);
        }).join('');
    }
    // 自定义模板可省略 creditl，仅接受个人主栏同一列表中的金钱和里程，不能跨列表拼接。
    for (const list of document.querySelectorAll('ul.creditl, #ct .mn ul')) {
        if (!visible(list) || list.closest('li')) continue;
        const group = [];
        for (const item of list.children) {
            if (!item.matches('li') || !visible(item)) continue;
            const label = item.querySelector('em');
            if (!label || label.closest('li') !== item || !visible(label)) continue;
            const key = label.innerText.trim();
            if (!/^(里程|金錢|金钱)\s*[:：]?$/.test(key)) continue;
            const value = valueOf(item, label).trim();
            if (rows.length + group.length >= 16) return {status:'profile', uid, profileUid, logout, rows:[]};
            group.push([key, value.length <= 64 ? value : '']);
        }
        if (list.classList.contains('creditl') ||
            (group.some(row => row[0].startsWith('里程')) && group.some(row => row[0].startsWith('金')))) {
            rows.push(...group);
        }
    }
    return {status:'profile', uid, profileUid, logout, rows,
        name: profile && profileUid ? profile.textContent.trim().slice(0, 64) : ''};
})()
