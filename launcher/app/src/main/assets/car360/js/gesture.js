/* gesture.js —— 手势：鼠标左键拖动 / 单指左右滑 = 转车，滚轮 / 双指捏合 = 缩放。
   这里只认手势、算出「横向挪了多少像素」「松手时多快」「两指间距变了几倍」，
   换成第几帧、缩放多少由 viewer.js 决定。
   触摸事件一律 preventDefault：页面不滚动，不触发系统的长按菜单。
   车机上手指是不是按在车上、轻点和长按，由原生层（Car360Web）先判，没按到车的事件根本到不了这里。 */
(function () {
    'use strict';
    var C = window.Car360 = window.Car360 || {};

    var SAMPLE_MS = 100;        // 松手速度只看最后这么久以内的轨迹
    var STALE_MS = 80;          // 最后一个轨迹点已经过去这么久（按住停了一下再松）就不算甩
    var WHEEL = 0.0015;         // 滚轮：缩放 = e^(deltaY × WHEEL)

    function velocity(s, now) {            // 像素 / 毫秒；右拖为正
        if (s.length < 2 || now - s[s.length - 1][0] > STALE_MS) return 0;
        var a = s[0], b = s[s.length - 1];
        return (b[1] - a[1]) / Math.max(1, b[0] - a[0]);
    }
    function track(s, t, x) {               // 记一个轨迹点，只留最近 SAMPLE_MS 的
        s.push([t, x]);
        while (s.length > 2 && t - s[0][0] > SAMPLE_MS) s.shift();
    }

    /**
     * el：接收手势的元素。h：回调 ——
     *   down()  开始一次拖动；rotate(dx) 横向挪了 dx 像素；release(v) 抬手，v 是水平速度（像素 / 毫秒）；
     *   zoom()  当前的缩放；zoomStart(cx, cy) 一次缩放开始，(cx, cy) 底下那一点是锚点（不给 = 等缩放时再取）；
     *   zoomAt(z, cx, cy) 缩放到 z，锚点落到 (cx, cy) 上 —— 两指中点挪到哪儿，原先在两指中间的那块车就跟到哪儿；
     *   zoomEnd() 这次缩放结束（滚轮是停手 250 毫秒算结束）；cancel() 这次手势作废（不甩）。
     */
    C.Gesture = function (el, h) {
        var mouse = null;       // 鼠标按着：{ x, s: 轨迹 }
        var finger = null;      // 单指：{ id, x, s: 轨迹 }
        var pinch = null;       // 双指：{ d0 起始间距, z0 起始缩放 }
        var wheelTimer = 0;
        var listeners = [];
        var now = function () { return new Date().getTime(); };
        var on = function (target, type, fn) { target.addEventListener(type, fn, false); listeners.push([target, type, fn]); };

        /* ---------- 鼠标（桌面浏览器；车机上接了鼠标也能用） ---------- */
        on(el, 'mousedown', function (e) {
            if (e.button !== 0 || mouse || finger || pinch) return;      // 只认左键
            mouse = { x: e.clientX, s: [[now(), e.clientX]] };
            h.down();
            e.preventDefault();
        });
        on(window, 'mousemove', function (e) {
            if (!mouse) return;
            var dx = e.clientX - mouse.x;
            mouse.x = e.clientX;
            track(mouse.s, now(), e.clientX);
            h.rotate(dx);
            e.preventDefault();
        });
        on(window, 'mouseup', function (e) {
            if (!mouse) return;
            var v = velocity(mouse.s, now());
            mouse = null;
            h.release(v);
        });
        on(window, 'mouseleave', function () {         // 鼠标移出窗口时松的，收不到 mouseup
            if (!mouse) return;
            mouse = null;
            h.cancel();
        });
        on(el, 'wheel', function (e) {                 // 滚轮：围着鼠标所在的位置缩放；停手 250 毫秒算这次缩放结束
            clearTimeout(wheelTimer);
            var dy = typeof e.deltaY === 'number' ? e.deltaY : -(e.wheelDelta || 0) / 40;
            var r = el.getBoundingClientRect();
            h.zoomStart();
            h.zoomAt(h.zoom() * Math.exp(-dy * WHEEL), e.clientX - r.left, e.clientY - r.top);
            wheelTimer = setTimeout(h.zoomEnd, 250);
            e.preventDefault();
        });

        /* ---------- 触摸 ---------- */
        function pt(t) {
            var r = el.getBoundingClientRect();
            return { x: t.clientX - r.left, y: t.clientY - r.top };
        }
        function startPinch(e) {
            var a = pt(e.touches[0]), b = pt(e.touches[1]);
            pinch = { d0: Math.max(1, Math.sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y))), z0: h.zoom() };
            finger = null;                             // 双指 = 缩放，先前那根手指的拖动到此为止
            h.zoomStart((a.x + b.x) / 2, (a.y + b.y) / 2);   // 按下时两指中点底下那一点是锚点
        }
        on(el, 'touchstart', function (e) {
            if (e.touches.length >= 2 && !pinch) startPinch(e);
            else if (e.touches.length === 1 && !finger && !pinch) {
                var p = pt(e.touches[0]);
                finger = { id: e.touches[0].identifier, x: p.x, s: [[now(), p.x]] };
                h.down();
            }
            e.preventDefault();
        });
        on(el, 'touchmove', function (e) {
            if (pinch && e.touches.length >= 2) {
                var a = pt(e.touches[0]), b = pt(e.touches[1]), d = Math.max(1, Math.sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y)));
                /* 缩放跟随两指中点：按下时中点底下那个点，始终跟到现在的中点底下 */
                h.zoomAt(pinch.z0 * d / pinch.d0, (a.x + b.x) / 2, (a.y + b.y) / 2);
            } else if (finger) {
                for (var i = 0; i < e.touches.length; i++) {
                    if (e.touches[i].identifier !== finger.id) continue;
                    var p = pt(e.touches[i]), dx = p.x - finger.x;
                    finger.x = p.x;
                    track(finger.s, now(), p.x);
                    h.rotate(dx);
                }
            }
            e.preventDefault();
        });
        function end(e) {
            if (pinch) {
                if (e.touches.length < 2) {            // 抬起了一根：缩放结束；剩下那根不再转车，等它也抬起
                    pinch = null;
                    finger = null;
                    h.zoomEnd();
                }
            } else if (finger && e.touches.length === 0) {
                var v = velocity(finger.s, now());
                finger = null;
                h.release(v);
            }
            e.preventDefault();
        }
        on(el, 'touchend', end);
        on(el, 'touchcancel', function (e) {           // 系统收走了这次触摸：不甩
            mouse = finger = pinch = null;
            h.cancel();
            e.preventDefault();
        });

        this.dispose = function () {                   // 页面销毁时摘掉监听，不然持着元素的闭包会让整页都回收不掉
            clearTimeout(wheelTimer);
            for (var i = 0; i < listeners.length; i++) listeners[i][0].removeEventListener(listeners[i][1], listeners[i][2], false);
            listeners = [];
        };
    };
})();
