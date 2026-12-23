/* storage.js —— 配置的进出。
   启动：原生层把上次的配置挂在地址 hash 上带进来（格式见 Car3D.startHash）：
       c=车色（rrggbb，不带 = 原图车色）  p=车牌文字  pb / pf=牌面底色 / 文字色  n=1 夜间
       f / z / x / y=停在第几帧、缩放多少、帧图拖到了哪儿（像素）
       q=1 加载期间不画进度（原生层在车位上垫着上次的快照，见 viewer.js 的 API.shot）
   之后：每次停下来（松手、惯性结束、缩放结束、复位）把 { frame, zoom, ox, oy, hit } 交回原生层落盘（SharedPreferences）。
   车漆、车牌、昼夜的修改走另一条路：原生层直接调 Car360.API.setColor / setPlate / setNight。
   没有 Java 桥（桌面浏览器里单独打开页面调试）时，帧号、缩放、偏移退回 localStorage。 */
(function () {
    'use strict';
    var C = window.Car360 = window.Car360 || {};
    var KEY = 'car360.view';

    function hex(v) {                     // 只认六位十六进制；别的一律当没给（空串 = 出厂值）
        return /^[0-9a-fA-F]{6}$/.test(v || '') ? '#' + v.toLowerCase() : '';
    }
    function dec(s) {                     // hash 里的中文车牌是 URL 编码的；写坏了当没给
        try { return decodeURIComponent(s); } catch (e) { return ''; }
    }
    function num(s) {                     // 一个数；没给 / 写坏了 = 0
        var v = s === undefined ? NaN : parseFloat(s);
        return isFinite(v) ? v : 0;
    }
    function local(k) {
        try { return localStorage.getItem(k); } catch (e) { return null; }    // 车机上的 WebView 关了 DOM storage
    }

    C.Storage = {
        read: function () {
            var q = {}, h = (location.hash || window.__CAR360_START__ || '').replace(/^#/, ''), parts = h ? h.split('&') : [];
            for (var i = 0; i < parts.length; i++) {
                var at = parts[i].indexOf('='), k = at < 0 ? parts[i] : parts[i].slice(0, at);
                q[dec(k)] = dec(at < 0 ? '' : parts[i].slice(at + 1));
            }
            var view = null;
            if (q.f !== undefined && q.z !== undefined) view = { frame: parseFloat(q.f), zoom: parseFloat(q.z), ox: num(q.x), oy: num(q.y) };
            else if (!window.AndroidCar) {           // 桌面浏览器、地址上没带：用上次自己存的
                try { view = JSON.parse(local(KEY) || 'null'); } catch (e) { view = null; }
            }
            return {
                color: hex(q.c),
                plate: { text: q.p === undefined ? '' : q.p, bg: hex(q.pb), fg: hex(q.pf) },
                night: q.n === '1',
                quiet: q.q === '1',
                view: view
            };
        },
        save: function (view) {
            var s = JSON.stringify(view);
            if (window.AndroidCar && window.AndroidCar.onView) { window.AndroidCar.onView(s); return 'native'; }
            try { localStorage.setItem(KEY, s); } catch (e) { }
            return 'local';
        }
    };
})();
