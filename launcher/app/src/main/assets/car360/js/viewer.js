/* viewer.js —— 36 帧看车的主体：加载帧图，算当前该显示第几帧，画到 canvas 上。
   手势在 gesture.js，改色在 color.js，车牌在 plate.js，配置的进出在 storage.js。
   按 Android 4.4.3 的 WebView（Chromium 33）写：只用 ES5，不用它没有的 API。

   帧号：pos 是连续的（拖动按距离累加，不取整），画面上显示第 round(pos) 帧 ——
   所以「拖动一个像素切一帧」不会发生：挪够一帧的距离（画面宽度 ÷ 灵敏度）才换一帧，
   而且一帧画面内事件再来多少次，也只在下一个 requestAnimationFrame 里画一次。
   frameIndex = ((frameIndex % 36) + 36) % 36：第 36 帧之后自然接第 1 帧，倒着拖也一样。

   渲染只在有变化的时候做：没有拖动、惯性、复位动画的时候，requestAnimationFrame 循环整个是停的。 */
(function () {
    'use strict';
    var C = window.Car360 = window.Car360 || {};

    var ZOOM_MAX = 3;          // 缩放范围 1 ~ 3；1 = 帧图刚好放进车位（下限），再大看不清
    var MAX_DPR = 1.5;         // canvas 像素比上限：车机上 devicePixelRatio = 1；桌面高分屏上不至于画一张巨大的 canvas
    var SENSITIVITY = 18;      // 灵敏度：拖过一个画面宽度转多少帧（18 = 半圈）。config/frames.json 的 sensitivity 可以改
    var FLICK_MAX = 0.035;     // 惯性的起始速度上限（帧 / 毫秒）：速度每 150 毫秒减半，所以甩得再快也只多转七八帧
    var FLICK_MIN = 0.004;     // 松手速度低于这个值（帧 / 毫秒，不到一帧）就不给惯性
    var HALF_LIFE = 150;       // 惯性：速度每过这么多毫秒减半
    var STOP = 0.004;          // 惯性：速度降到这个值（帧 / 毫秒）就停，再对齐到整数帧
    var RESET_MS = 260;        // 复位动画时长
    var NIGHT_ALPHA = 0.8;     // 夜间整辆车压暗一点（透出深色的卡片底）
    var NOTICE_MS = 6000;      // 警告文字停留的时间
    var FAIL_MS = 2500;        // 加载失败的说明先给人看这么久，再告诉原生层退回低模（不然说明一闪就没了）
    var DEFAULT_PAINT = '#293860';

    var S = {
        n: 36, files: [], spin: 1, start: 0, sens: SENSITIVITY, paint: DEFAULT_PAINT,
        frames: [], iw: 0, ih: 0, bounds: [0, 0, 1, 1],
        pos: 0, zoom: 1, ox: 0, oy: 0,
        vel: 0, target: null, anim: null, drag: false, init: null,
        color: '', plate: { text: '', bg: '', fg: '' }, night: false,
        quiet: false,          // 加载期间不画进度：原生层在车位上垫着上次的快照（见 API.shot）
        ready: false, failed: false, paused: false, disposed: false,
        loaded: 0, hint: true,
        notice: '', noticeUntil: 0, noticeTimer: 0, failTimer: 0,
        raf: 0, lastT: 0, draws: 0, w: 0, h: 0, dpr: 1
    };
    var canvas = null, ctx = null, cb = null, gesture = null, sig = null;
    var preset = false;       // 清单里带了车的包围盒（bounds）：帧图到齐之后不用再逐帧读像素现算

    /* ================= 小工具 ================= */

    function idx(i) { return ((i % S.n) + S.n) % S.n; }           // 帧号永远落在 0..35，负数和超过 36 的都绕回来
    function wrap(p) { return p - Math.floor(p / S.n) * S.n; }      // 连续的帧位置绕回 0..36
    function index() { return idx(Math.round(S.pos)); }            // 画面上显示的是第几帧
    function clamp(v, lo, hi) { return v < lo ? lo : v > hi ? hi : v; }
    function c01(v) { return clamp(v, 0, 1); }
    function round(v, d) { var k = Math.pow(10, d); return Math.round(v * k) / k; }
    function hexOk(v) { return /^#?[0-9a-fA-F]{6}$/.test(v || ''); }

    /** 文件名的自然排序：frame_2 排在 frame_10 前面（数字按数值比，其余按字母比）。 */
    function natural(a, b) {
        var re = /(\d+)|\D+/g, ta = a.toLowerCase().match(re), tb = b.toLowerCase().match(re), i, na, nb, d;
        if (!ta || !tb) return a < b ? -1 : a > b ? 1 : 0;
        for (i = 0; i < ta.length && i < tb.length; i++) {
            na = /^\d/.test(ta[i]);
            nb = /^\d/.test(tb[i]);
            if (na && nb) {
                d = parseFloat(ta[i]) - parseFloat(tb[i]);
                if (d) return d < 0 ? -1 : 1;
            } else if (na !== nb) return na ? -1 : 1;
            else if (ta[i] !== tb[i]) return ta[i] < tb[i] ? -1 : 1;
        }
        return ta.length - tb.length;
    }

    /** 读同目录下的一个文本文件。done(ok, text)：不成功时 text 是原因。
        拦截出来的资源在老 WebView 上 XHR 的 status 可能是 0 而不是 200：有正文也算成功。 */
    function get(url, done) {
        var x = new XMLHttpRequest();
        x.open('GET', url, true);
        x.onreadystatechange = function () {
            if (x.readyState !== 4) return;
            var ok = x.status === 200 || (x.status === 0 && x.responseText.length > 0);
            done(ok, ok ? x.responseText : 'HTTP ' + x.status);
        };
        x.send(null);
    }

    /* ================= 画面上的位置 ================= */

    /** 当前帧图在画面上的位置和大小（CSS 像素）：等比缩放到刚好放进画面（contain，不裁切），居中，再乘缩放、加偏移。 */
    function rect() {
        if (!S.iw || !S.ih) return { x: 0, y: 0, w: 0, h: 0 };
        var s = Math.min(S.w / S.iw, S.h / S.ih) * S.zoom, w = S.iw * s, h = S.ih * s;
        return { x: (S.w - w) / 2 + S.ox, y: (S.h - h) / 2 + S.oy, w: w, h: h };
    }

    /** 偏移的限位：帧图永远盖满整个画面 —— 车不会被拖到展示区域外面。缩放回到 1 时偏移只能是 0，车居中。 */
    function clampPan() {
        if (!S.iw) return;
        var s = Math.min(S.w / S.iw, S.h / S.ih) * S.zoom;
        S.ox = clamp(S.ox, -Math.max(0, (S.iw * s - S.w) / 2), Math.max(0, (S.iw * s - S.w) / 2));
        S.oy = clamp(S.oy, -Math.max(0, (S.ih * s - S.h) / 2), Math.max(0, (S.ih * s - S.h) / 2));
    }

    var anchor = null;         // 这一次缩放的锚点：开始缩放时 (cx, cy) 底下那一点在帧图上的位置（0..1）

    /** 按下时 (cx, cy) 底下那一点在帧图上的位置（0..1）—— 这次缩放的锚点。不给就等缩放时再取（滚轮：鼠标底下那一点）。 */
    function anchorAt(cx, cy) {
        var r = rect();
        return [(cx - r.x) / r.w, (cy - r.y) / r.h];
    }

    /** 缩放到 z，锚点落到 (cx, cy) 上。 */
    function zoomAt(z, cx, cy) {
        var r = rect();
        z = clamp(z, 1, ZOOM_MAX);
        if (!anchor) anchor = anchorAt(cx, cy);
        var k = z / S.zoom;
        S.zoom = z;
        S.ox = cx - anchor[0] * r.w * k + r.w * k / 2 - S.w / 2;
        S.oy = cy - anchor[1] * r.h * k + r.h * k / 2 - S.h / 2;
        clampPan();
    }

    /** 拖多少像素换一帧：画面宽度 ÷ 灵敏度。 */
    function pxPerFrame() { return S.w / S.sens; }

    /** 车在画面上的包围盒 [x0, y0, x1, y1]（占画面宽高的比例，0..1）。Java 只在按进这个框时才把触摸交给页面。 */
    function hitBox() {
        var r = rect(), b = S.bounds;
        return [c01((r.x + r.w * b[0]) / S.w), c01((r.y + r.h * b[1]) / S.h), c01((r.x + r.w * b[2]) / S.w), c01((r.y + r.h * b[3]) / S.h)];
    }

    /** 回报给原生层的包围盒（占画面宽高的比例，四位小数）。 */
    function reportedHit() {
        var h = hitBox(), i;
        for (i = 0; i < 4; i++) h[i] = round(h[i], 4);
        return h;
    }

    /* ================= 动起来 ================= */

    function stopMotion() {
        S.vel = 0;
        S.target = null;
        S.anim = null;
    }

    /** 停下来了：停在第几帧、缩放多少、帧图拖到了哪儿，回报给原生层落盘（下次启动照这个样子恢复）。 */
    function settle() {
        if (!S.ready) return;
        C.Storage.save({ frame: index(), zoom: round(S.zoom, 4), ox: round(S.ox, 2), oy: round(S.oy, 2), hit: reportedHit() });
    }

    function requestRender() {
        if (!S.raf && !S.paused && !S.disposed && ctx) S.raf = requestAnimationFrame(tick);
    }

    function tick(t) {
        S.raf = 0;
        var dt = S.lastT ? Math.min(64, t - S.lastT) : 16, a = S.anim, d;
        S.lastT = t;
        if (a) {                                            // 复位：260 毫秒缓动过去
            if (!a.t0) a.t0 = t;
            var k = Math.min(1, (t - a.t0) / a.dur), e = 1 - Math.pow(1 - k, 3);
            S.pos = a.from.pos + (a.to.pos - a.from.pos) * e;
            S.zoom = a.from.zoom + (a.to.zoom - a.from.zoom) * e;
            S.ox = a.from.ox + (a.to.ox - a.from.ox) * e;
            S.oy = a.from.oy + (a.to.oy - a.from.oy) * e;
            if (k >= 1) { S.pos = wrap(S.pos); S.anim = null; settle(); }
        } else if (S.vel) {                                 // 惯性：按速度继续转，速度随时间减半
            S.pos = wrap(S.pos + S.vel * dt);
            S.vel *= Math.pow(0.5, dt / HALF_LIFE);
            if (Math.abs(S.vel) < STOP) { S.vel = 0; S.target = Math.round(S.pos); }
        } else if (S.target !== null) {                     // 停下时对齐到整数帧
            d = S.target - S.pos;
            S.pos += d * Math.min(1, dt / 45);
            if (Math.abs(d) < 0.01) { S.pos = wrap(S.target); S.target = null; settle(); }
        }
        paint();
        if (S.anim || S.vel || S.target !== null) S.raf = requestAnimationFrame(tick);
        else S.lastT = 0;
    }

    /** 松手。v 是松手瞬间的水平速度（像素 / 毫秒）：够快就顺着甩一段，不然就地对齐。 */
    function fling(v) {
        var f = S.spin * v / pxPerFrame();
        if (!isFinite(f) || Math.abs(f) < FLICK_MIN) return rest();
        S.vel = clamp(f, -FLICK_MAX, FLICK_MAX);
        requestRender();
    }

    function rest() {
        S.target = Math.round(S.pos);
        if (Math.abs(S.target - S.pos) < 0.01) { S.pos = wrap(S.target); S.target = null; settle(); }
        else requestRender();
    }

    /** 出厂角度：从当前位置（连续的 pos，可能带小数）走最近的那条路转到默认帧，落到整数帧上。 */
    function homePos() { return S.pos + (S.start - S.pos + S.n * 1.5) % S.n - S.n / 2; }

    function animate(to) {
        if (!S.ready) return;
        stopMotion();
        S.anim = { t0: 0, dur: RESET_MS, from: { pos: S.pos, zoom: S.zoom, ox: S.ox, oy: S.oy }, to: to };
        requestRender();
    }

    /* gesture.js 的回调 */
    var H = {
        down: function () { if (!S.ready || S.paused) return; stopMotion(); S.drag = true; },
        rotate: function (dx) {
            if (!S.drag) return;
            S.pos = wrap(S.pos + S.spin * dx / pxPerFrame());      // spin：1 = 右拖下一帧，-1 = 右拖上一帧（看帧图的拍摄顺序）
            requestRender();
        },
        release: function (v) {
            if (!S.drag) return;
            S.drag = false;
            S.hint = false;                                         // 拖过一次就不再显示提示
            fling(v);
        },
        zoom: function () { return S.zoom; },
        zoomStart: function (cx, cy) {                  // 一次缩放开始；(cx, cy) = 按下时两指的中点
            if (!S.ready) return;
            stopMotion();
            S.drag = false;
            anchor = cx === undefined ? null : anchorAt(cx, cy);
        },
        zoomAt: function (z, cx, cy) {
            if (!S.ready) return;
            zoomAt(z, cx, cy);
            requestRender();
        },
        zoomEnd: function () { rest(); },
        cancel: function () { S.drag = false; stopMotion(); rest(); }
    };

    /* ================= 画 ================= */

    /** 画一帧。plain = 只画车，不画底部那行提示 / 进度（存快照用：提示文字不进快照）。 */
    function paint(plain) {
        S.draws++;
        ctx.setTransform(S.dpr, 0, 0, S.dpr, 0, 0);
        ctx.clearRect(0, 0, S.w, S.h);
        if (S.ready) {
            var i = index(), r = rect();
            ctx.globalAlpha = S.night ? NIGHT_ALPHA : 1;
            C.Color.draw(ctx, S, i, r);
            C.Plate.draw(ctx, i, r, S.dpr);
            ctx.globalAlpha = 1;
        }
        if (!plain) overlay();
    }

    /** 画面底部居中一行小字，底下垫一块半透明的底（车压在字上也看得清）。一行放不下就截断。 */
    function label(text, y) {
        ctx.font = '12px sans-serif';
        ctx.textAlign = 'center';
        ctx.textBaseline = 'alphabetic';
        var max = S.w - 24, cut = text.length;
        while (cut > 1 && ctx.measureText(text.substring(0, cut) + '…').width > max) cut--;
        if (cut < text.length) text = text.substring(0, cut) + '…';
        var w = ctx.measureText(text).width;
        ctx.fillStyle = S.night ? 'rgba(0, 0, 0, 0.4)' : 'rgba(255, 255, 255, 0.6)';
        ctx.fillRect(Math.max(0, S.w / 2 - w / 2 - 8), y - 13, Math.min(S.w, w + 16), 18);
        ctx.fillStyle = S.night ? 'rgba(255, 255, 255, 0.82)' : 'rgba(20, 28, 44, 0.72)';
        ctx.fillText(text, S.w / 2, y);
    }

    function overlay() {
        if (!S.ready && !S.failed && !S.quiet) {     // 加载进度：底部一条细线 + 数字（车位上垫着快照时不画）
            var p = S.files.length ? S.loaded / S.files.length : 0;
            ctx.fillStyle = 'rgba(127, 127, 127, 0.35)';
            ctx.fillRect(S.w * 0.2, S.h - 5, S.w * 0.6, 2);
            ctx.fillStyle = S.night ? 'rgba(255, 255, 255, 0.85)' : 'rgba(20, 28, 44, 0.7)';
            ctx.fillRect(S.w * 0.2, S.h - 5, S.w * 0.6 * p, 2);
            label('车图加载中 ' + S.loaded + '/' + S.files.length, S.h - 12);
        }
        if (S.ready && S.hint) label('左右拖动 看车', S.h - 12);
        if (S.notice) {
            if (new Date().getTime() < S.noticeUntil) label(S.notice, S.h - 12);
            else S.notice = '';
        }
    }

    /** 画面上给人看一句说明（警告、加载失败的原因），同时进 console（车机上是 logcat）和原生层。 */
    function notice(text, ms) {
        S.notice = text;
        S.noticeUntil = new Date().getTime() + ms;
        clearTimeout(S.noticeTimer);
        S.noticeTimer = setTimeout(requestRender, ms);
        requestRender();
    }

    /** 一次有多条时，画面上只显示第一条和「等 N 条」—— 车位只有一行字的地方；全文进 logcat 和原生层。 */
    function warn(text) {
        var at = text.indexOf('；');
        console.warn('[Car360] ' + text);
        notice(at < 0 ? text : text.substring(0, at) + ' 等 ' + text.split('；').length + ' 条', NOTICE_MS);
        if (cb.warn) cb.warn(text);
    }

    function fail(text) {
        S.failed = true;
        stopMotion();
        console.error('[Car360] ' + text);
        notice(text, FAIL_MS + 3500);                // 原生层退回低模后这块 WebView 就没了，所以原生那边只看日志
        S.failTimer = setTimeout(function () { if (!S.disposed && cb.fail) cb.fail(text); }, FAIL_MS);
    }

    /* ================= 加载 ================= */

    function load() {
        get('config/frames.json', function (ok, text) {
            var cfg = null;
            if (ok) { try { cfg = JSON.parse(text); } catch (e) { cfg = null; } }
            if (!cfg) return fail(ok ? 'config/frames.json 不是合法的 JSON' : '读不到 config/frames.json（' + text + '）');
            S.spin = cfg.spin === -1 ? -1 : 1;
            S.start = isFinite(cfg.start) ? idx(Math.round(+cfg.start)) : 0;
            S.sens = isFinite(cfg.sensitivity) && cfg.sensitivity > 0 ? +cfg.sensitivity : SENSITIVITY;
            S.paint = hexOk(cfg.paint) ? '#' + String(cfg.paint).replace('#', '').toLowerCase() : DEFAULT_PAINT;
            S.files = (cfg.files || []).slice().sort(natural);
            S.pos = S.init ? wrap(S.init.frame) : S.start;
            S.zoom = S.init ? clamp(S.init.zoom, 1, ZOOM_MAX) : 1;
            S.ox = S.init && isFinite(S.init.ox) ? S.init.ox : 0;      // 放大后拖到了哪儿（限位等帧图尺寸知道了再做）
            S.oy = S.init && isFinite(S.init.oy) ? S.init.oy : 0;
            /* 清单里带了车的包围盒（素材工具 scan 写的 bounds）：直接用。没带才在帧图到齐之后现算（analyze） */
            var b = cfg.bounds;
            if (b && b.length === 4 && b[0] >= 0 && b[1] >= 0 && b[2] <= 1 && b[3] <= 1 && b[0] < b[2] && b[1] < b[3]) {
                S.bounds = b;
                preset = true;
            }
            if (S.files.length !== S.n) {
                return fail('车图数量不对：应有 ' + S.n + ' 张，清单里只有 ' + S.files.length + ' 张');
            }
            var bad = [], left = S.files.length, i;
            function one() {                         // 每张图加载完（或失败）来一次；全部到齐再往下走
                S.loaded++;
                requestRender();
                if (S.failed || --left > 0) return;
                if (bad.length) return fail('车图加载不了（缺失或损坏）' + bad.length + ' 张：' + bad.slice(0, 3).join('、') + (bad.length > 3 ? ' 等' : ''));
                afterFrames();
            }
            for (i = 0; i < S.files.length; i++) (function (i) {     // 预加载：36 张一起要，每张只建一个 Image
                var img = new Image();
                img.onload = function () {
                    if (img.naturalWidth && img.naturalHeight) {
                        S.frames[i] = img;
                        if (!S.iw) { S.iw = img.naturalWidth; S.ih = img.naturalHeight; }   // 以第一张的尺寸为准，36 张应当一样大
                    } else bad.push(S.files[i]);
                    one();
                };
                img.onerror = function () { bad.push(S.files[i]); one(); };
                img.src = 'images/' + encodeURIComponent(S.files[i]);
            })(i);
        });
    }

    /**
     * 每帧缩到 256 像素宽读一遍像素，得到两样东西：
     *   指纹（16×16 个格子各自的平均亮度）—— 查重复：相邻两帧像到「比它们各自和另一边邻居的差别还小得多」的程度；
     *                               查方向连不连续：相邻两帧的变化忽然比别处大很多（含最后一帧接第一帧）。
     *   车在帧图里的位置 —— 36 帧里不透明像素的并集（0..1）。帧图不透明（白底 JPG）时就是整张图。
     * 不按原尺寸读：那是 36 次整图的 getImageData，车机上要卡好几秒才放开手势。缩图取格子平均，画法带来的零点几的差别不影响判断。
     * 只是粗查（发现可疑就警告）；真要判断准不准，看 tools/car360_assets.py scan 出来的拼图 ——
     * 正式素材 scan 过了、清单里带了 bounds，页面就不走这一步（36 次解码读像素在车机上要好几秒）。
     */
    function analyze() {
        var n = S.n, grid = 16, sigs = [], warns = [], d = [], x0 = 1e9, y0 = 1e9, x1 = -1, y1 = -1, i, j, x, y, o, a, c, s, p, q;
        var aw = Math.min(S.iw, 256), ah = Math.max(1, Math.round(S.ih * aw / S.iw));
        if (!sig) sig = document.createElement('canvas');
        if (sig.width !== aw || sig.height !== ah) { sig.width = aw; sig.height = ah; }
        var g = sig.getContext('2d');
        for (i = 0; i < n; i++) {
            g.clearRect(0, 0, aw, ah);
            g.drawImage(S.frames[i], 0, 0, aw, ah);
            p = g.getImageData(0, 0, aw, ah).data;
            s = [];
            for (j = 0; j < grid * grid; j++) s.push(0);
            q = [];
            for (y = 0; y < ah; y++) for (x = 0; x < aw; x++) {
                o = (y * aw + x) * 4;
                c = Math.min(grid - 1, (y * grid / ah) | 0) * grid + Math.min(grid - 1, (x * grid / aw) | 0);
                s[c] += (p[o] * 77 + p[o + 1] * 150 + p[o + 2] * 29) >> 8;      // 透明点是 0，算进去等于把格子冲淡一点，无妨
                q[c] = (q[c] || 0) + 1;
                if (p[o + 3] > 16) {
                    if (x < x0) x0 = x;
                    if (x > x1) x1 = x;
                    if (y < y0) y0 = y;
                    if (y > y1) y1 = y;
                }
            }
            for (j = 0; j < s.length; j++) s[j] /= q[j] || 1;
            sigs.push(s);
        }
        /* 缩图上的一格误差换算回帧图，再向外放两格：宁可框大一圈，也别按在车的最边上却没反应 */
        var kx = S.iw / aw, ky = S.ih / ah;
        S.bounds = x1 < 0 ? [0, 0, 1, 1] : [Math.max(0, x0 * kx - 2 * kx) / S.iw, Math.max(0, y0 * ky - 2 * ky) / S.ih, Math.min(S.iw, (x1 + 1) * kx + 2 * kx) / S.iw, Math.min(S.ih, (y1 + 1) * ky + 2 * ky) / S.ih];
        var dist = function (a, b) { var t = 0; for (var u = 0; u < a.length; u++) t += Math.abs(a[u] - b[u]); return t / a.length; };
        for (i = 0; i < n; i++) d.push(dist(sigs[i], sigs[(i + 1) % n]));            // d[i]：第 i 帧到下一帧的差
        var sorted = d.slice().sort(function (a, b) { return a - b; }), med = sorted[n >> 1];
        if (med < 0.02) return ['36 帧几乎没有变化，像是同一张图重复了 ' + n + ' 次'];
        /* 重复：相邻两帧几乎一样，而它们各自和另一边的邻居差得明显 —— 多半是同一张图用了两次。
           只比相邻的：从左右两个对称的方向拍过去，车本来就几乎一样，隔着几帧相比会误报。 */
        for (i = 0; i < n; i++) if (d[i] * 5 < d[(i + n - 1) % n] && d[i] * 5 < d[(i + 1) % n]) {
            warns.push('第 ' + (i + 1) + ' 帧和第 ' + ((i + 1) % n + 1) + ' 帧几乎是同一张图');
        }
        for (i = 0; i < n; i++) if (d[i] > 8 && d[i] > med * 3) warns.push('第 ' + (i + 1) + ' 帧到第 ' + (i === n - 1 ? 1 : i + 2) + ' 帧的变化太大，车辆方向可能不连续');
        return warns;
    }

    function afterFrames() {
        var warns = preset ? [] : analyze(), left = 2;
        C.Color.load(S.files, 'images/', function (w) { if (w) warns.push(w); step(); });
        C.Plate.load('config/plate-positions.json', S.n, function (w) { if (w) warns.push(w); step(); });
        function step() {                             // 遮罩和车牌坐标都读完了才放开手势：加载完成后再启用完整旋转
            if (--left > 0) return;
            S.ready = true;
            clampPan();
            applyColor();
            requestRender();
            settle();
            if (cb.ready) cb.ready();
            if (warns.length) warn(warns.join('；'));
        }
    }

    function applyColor() { C.Color.set(S.paint, S.color || S.paint); }

    function resize() {
        if (!canvas) return;
        var w = canvas.clientWidth, h = canvas.clientHeight, dpr = Math.min(window.devicePixelRatio || 1, MAX_DPR);
        if (!w || !h || (w === S.w && h === S.h && dpr === S.dpr)) return;
        S.w = w;
        S.h = h;
        S.dpr = dpr;
        canvas.width = Math.round(w * dpr);
        canvas.height = Math.round(h * dpr);
        clampPan();
        requestRender();
        settle();        // 车位大小变了，车的包围盒（占车位的比例）跟着变：重新报一次，原生层靠它判断按没按到车
    }

    /* ================= 给原生层（和桌面调试）用的入口 ================= */

    function boot(el, callbacks) {
        cb = callbacks || {};
        canvas = el;
        ctx = canvas.getContext('2d');
        var init = C.Storage.read();
        S.color = init.color;
        S.plate = init.plate;
        S.night = init.night;
        S.init = init.view && isFinite(init.view.frame) && isFinite(init.view.zoom) ? init.view : null;
        S.quiet = !!init.quiet;
        C.Plate.set(S.plate);
        gesture = new C.Gesture(canvas, H);
        window.addEventListener('resize', resize, false);
        document.addEventListener('visibilitychange', onVisible, false);
        resize();
        requestRender();
        load();
    }

    function hidden() { return document.hidden !== undefined ? document.hidden : document.webkitHidden; }

    /** 页面藏起来（进后台、被别的东西盖住）就停：惯性、动画、渲染循环都停；回来再接着画。 */
    function onVisible() {
        if (hidden()) api.pause();
        else api.resume();
    }

    var api = {
        boot: boot,

        /** 车身颜色 "#rrggbb"（不带 # 也认）。和原图车色相同 = 画原图。非法的返回 false、保持原样。 */
        setColor: function (color) {
            if (!hexOk(color)) return false;
            S.color = '#' + String(color).replace('#', '').toLowerCase();
            applyColor();
            /* 遮罩不全：页面画的还是原图。说一声，不然点了颜色没变化，像是坏了 */
            if (!C.Color.active() && !C.Color.same(S.color, C.Color.original())) notice('车身遮罩不全，改色暂不可用', NOTICE_MS);
            requestRender();
            return true;
        },

        /** { text, bg, fg }：牌面文字、底色、文字色（"#rrggbb"，空 = 出厂值：蓝牌 / 8 位新能源绿牌，白字）。空文字 = 不画牌。 */
        setPlate: function (p) {
            p = p || {};
            S.plate = { text: String(p.text == null ? '' : p.text).slice(0, 8), bg: hexOk(p.bg) ? '#' + String(p.bg).replace('#', '').toLowerCase() : '', fg: hexOk(p.fg) ? '#' + String(p.fg).replace('#', '').toLowerCase() : '' };
            C.Plate.set(S.plate);
            requestRender();
            return true;
        },

        setNight: function (on) { S.night = !!on; requestRender(); },

        /** 一键复位：角度和缩放都回出厂值。后两个只复位其中一样。 */
        resetView: function () { animate({ pos: homePos(), zoom: 1, ox: 0, oy: 0 }); },
        resetAngle: function () { animate({ pos: homePos(), zoom: S.zoom, ox: S.ox, oy: S.oy }); },
        resetZoom: function () { animate({ pos: S.pos, zoom: 1, ox: 0, oy: 0 }); },

        pause: function () {
            S.paused = true;
            S.drag = false;
            stopMotion();
            if (S.raf) cancelAnimationFrame(S.raf);
            S.raf = 0;
            S.lastT = 0;
        },

        resume: function () {
            S.paused = false;
            S.lastT = 0;
            resize();
            requestRender();
        },

        /** 原生层叫页面再报一次帧号和包围盒：WebView 搬了家（昼夜切换）之后靠它确认页面还活着。 */
        ping: function () { if (S.ready) settle(); },

        /** 原生层把这次触摸判给了别的手势（长按拾起卡片）：页面停掉这次拖动。 */
        cancelTouch: function () { H.cancel(); },

        /**
         * 把画面现在的样子交给原生层存着（Car360Web.onShot）：原生层下次启动先拿它垫在车位上，这一页加载完再原样换上 ——
         * 页面冷启动要好几秒，不垫的话那几秒车位上不是低模就是「加载中」。
         * 交两样：一张 PNG（data URL，只有车，没有底部的提示文字）和当时的视角、车漆、车牌、昼夜；
         * 原生层下次启动拿这些和当时的设置对一遍，对得上才垫。原生层在页面就绪之后叫：页面还亮着的时候留一张，
         * 每次进后台之前再留一张。页面正转着（手指按着、惯性里）就停在正显示的这一帧上，视角照这个报 ——
         * 快照和原生层存下来的视角（onView）必须是同一回事，不然下次启动对不上，这张白存。
         * 还没就绪 / 已经不用了返回 false。
         */
        shot: function () {
            if (!S.ready || S.disposed || !canvas) return false;
            if (S.drag || S.vel || S.target !== null) { S.drag = false; stopMotion(); S.pos = index(); }
            settle();
            paint(true);                                    // 只画车，不画底部的提示
            var url;
            try { url = canvas.toDataURL('image/png'); } catch (e) { url = ''; }
            paint();                                        // 提示补回去：原生层是趁页面还亮着的时候叫的，画面不能停在没有提示的样子
            if (!url || !cb.shot) return false;
            cb.shot(JSON.stringify({
                frame: index(), zoom: round(S.zoom, 4), ox: round(S.ox, 2), oy: round(S.oy, 2), hit: reportedHit(),
                color: S.color || S.paint, plate: S.plate, night: S.night
            }), url);
            return true;
        },

        /** 现在的全部状态（JSON 字符串），给自检脚本和真机排查用。 */
        state: function () {
            var r = rect(), h = hitBox();
            return JSON.stringify({
                ready: S.ready, failed: S.failed, paused: S.paused,
                frame: index(), pos: round(S.pos, 3), frames: S.frames.length, loaded: S.loaded, files: S.files, image: [S.iw, S.ih],
                spin: S.spin, start: S.start, sens: S.sens,
                zoom: round(S.zoom, 4), ox: round(S.ox, 2), oy: round(S.oy, 2),
                moving: !!(S.vel || S.anim || S.target !== null), raf: !!S.raf,
                rect: [round(r.x, 2), round(r.y, 2), round(r.w, 2), round(r.h, 2)],
                hit: [round(h[0], 4), round(h[1], 4), round(h[2], 4), round(h[3], 4)],
                color: S.color || S.paint, original: C.Color.original(), painting: C.Color.active(),
                bounds: [round(S.bounds[0], 5), round(S.bounds[1], 5), round(S.bounds[2], 5), round(S.bounds[3], 5)], preset: preset,
                masks: C.Color.count(), repaints: C.Color.repaints(), plates: C.Plate.count(),
                plate: S.plate, night: S.night, quiet: S.quiet, draws: S.draws, notice: S.notice,
                size: [S.w, S.h, canvas ? canvas.width : 0, canvas ? canvas.height : 0]
            });
        },

        /** 不再用这个页面了：停掉一切，丢掉帧图和遮罩，把 canvas 缩成 0（像素缓冲随之释放），摘掉监听。之后调别的入口都不起作用。 */
        dispose: function () {
            if (S.disposed) return;
            S.disposed = true;
            api.pause();
            clearTimeout(S.noticeTimer);
            clearTimeout(S.failTimer);
            window.removeEventListener('resize', resize, false);
            document.removeEventListener('visibilitychange', onVisible, false);
            if (gesture) gesture.dispose();
            gesture = null;
            S.frames = [];
            S.files = [];
            C.Color.dispose();
            C.Plate.dispose();
            if (sig) { sig.width = sig.height = 0; }
            sig = null;
            if (canvas) {
                canvas.width = canvas.height = 0;
                if (canvas.parentNode) canvas.parentNode.removeChild(canvas);
            }
            canvas = ctx = null;
        }
    };
    C.API = api;
})();
