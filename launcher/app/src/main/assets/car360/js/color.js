/* color.js —— 逐帧车身遮罩 + 局部改色。
   遮罩在 images/masks/<帧图名>_mask.png（例如 frame_001_mask.png），一张帧图配一张，可以比帧图小。
   遮罩只有 alpha 有意义：255 = 这一点是车身漆面，0 = 不是。
   玻璃、轮胎、轮毂、灯、格栅、镀铬、车牌、背景在遮罩里都是 0 —— 改色时一个像素都不碰。
   遮罩由 tools/car360_assets.py（自动分割）和 tools/car360_annotator.html（手工修正）生成；缺任何一张就不改色。

   改色不是给整张图套滤镜（那样玻璃、轮胎、背景会跟着变）：只在遮罩盖住的地方逐像素换色，明暗沿用原图 ——
     亮度不超过原图车色亮度的点（暗面、阴影）：目标色乘 sqrt(亮度 / 原车色亮度) —— 原车是深蓝，一半以上的漆面
       在阴影里（亮度只有原车色的 1/4 ~ 1/2），按比例直线压暗的话选「珍珠白」车身会变成深灰；开平方把暗部提亮，
       既留着阴影的层次，浅色车漆（白、银灰）也读得出来；
     比原图车色亮的点（高光、反光）：亮出多少，就朝白色挪多少。
   换掉的只是色相和浓淡；原图的高光、阴影、金属颗粒的明暗起伏原样留着。 */
(function () {
    'use strict';
    var C = window.Car360 = window.Car360 || {};

    var masks = [];            // 每帧一张遮罩 Image（缺的那一格是空的）
    var scratch = null, g = null;   // 改色用的一块离屏 canvas，全程只建这一块
    var n = 0, got = 0, on = false, passes = 0;     // got：实际加载到的遮罩张数（不能看 masks.length —— 中间缺一张时长度照样是 36）
    var orig = '', target = '';
    var baseL = 1, shade = [], invHi = 1, tr = 0, tg = 0, tb = 0;       // shade[亮度]：暗部取目标色的几分之几

    function luma(r, g, b) { return (r * 77 + g * 150 + b * 29) >> 8; }     // 0..255
    function rgb(hex) { return [parseInt(hex.substr(1, 2), 16), parseInt(hex.substr(3, 2), 16), parseInt(hex.substr(5, 2), 16)]; }
    function stem(file) { return file.replace(/\.[^.]+$/, ''); }

    /** 两个 "#rrggbb" 每个通道差不到 8 级：当同一个颜色，不进改色流程。
        原车色（config/frames.json 的 paint）是从车图里估出来的，「深蓝」预设和它差一两级时，默认状态不该每帧白白改一次色。 */
    function same(a, b) {
        var x = rgb(a), y = rgb(b);
        return Math.abs(x[0] - y[0]) <= 8 && Math.abs(x[1] - y[1]) <= 8 && Math.abs(x[2] - y[2]) <= 8;
    }

    /** p：帧图这一块的像素（改它），q：遮罩同一块的像素。只动遮罩 alpha 不为 0 的点。 */
    function tint(p, q) {
        for (var j = 0, m = p.length; j < m; j += 4) {
            var a = q[j + 3];
            if (!a) continue;
            var l = luma(p[j], p[j + 1], p[j + 2]), r, g, b;
            if (l <= baseL) {
                var s = shade[l];
                r = tr * s; g = tg * s; b = tb * s;
            } else {
                var h = (l - baseL) * invHi;
                r = tr + (255 - tr) * h; g = tg + (255 - tg) * h; b = tb + (255 - tb) * h;
            }
            if (a === 255) {
                p[j] = r; p[j + 1] = g; p[j + 2] = b;
            } else {                               // 遮罩的边上：按遮罩的浓度过渡，轮廓不发硬
                var t = a / 255;
                p[j] += (r - p[j]) * t; p[j + 1] += (g - p[j + 1]) * t; p[j + 2] += (b - p[j + 2]) * t;
            }
        }
    }

    /** 把第 i 帧按位置 r 画好、遮罩盖住的地方换成目标色，结果放在离屏 canvas 上返回。 */
    function repaint(st, i, r) {
        passes++;
        if (!scratch) { scratch = document.createElement('canvas'); g = scratch.getContext('2d'); }
        var w = Math.round(st.w * st.dpr), h = Math.round(st.h * st.dpr);      // 和画面上的 canvas 一样大（设备像素）
        if (scratch.width !== w || scratch.height !== h) { scratch.width = w; scratch.height = h; }
        var dpr = st.dpr;
        g.setTransform(1, 0, 0, 1, 0, 0);
        g.clearRect(0, 0, scratch.width, scratch.height);
        g.drawImage(st.frames[i], r.x * dpr, r.y * dpr, r.w * dpr, r.h * dpr);
        /* 整数像素的读取范围，盖住整块 r */
        var x = Math.max(0, Math.floor(r.x * dpr)), y = Math.max(0, Math.floor(r.y * dpr));
        var x1 = Math.min(scratch.width, Math.ceil((r.x + r.w) * dpr)), y1 = Math.min(scratch.height, Math.ceil((r.y + r.h) * dpr));
        if (x1 <= x || y1 <= y) return scratch;
        var d = g.getImageData(x, y, x1 - x, y1 - y);
        g.clearRect(0, 0, scratch.width, scratch.height);
        g.drawImage(masks[i], r.x * dpr, r.y * dpr, r.w * dpr, r.h * dpr);
        tint(d.data, g.getImageData(x, y, x1 - x, y1 - y).data);
        g.clearRect(0, 0, scratch.width, scratch.height);
        g.putImageData(d, x, y);
        return scratch;
    }

    C.Color = {
        /** 预加载全部遮罩。done(缺的说明)：一张不缺才是空串。 */
        load: function (files, dir, done) {
            masks = [];
            n = files.length;
            got = 0;
            var left = n;
            function one() {
                left--;
                if (left > 0) return;
                on = false;
                done(got === n ? '' : '车身遮罩缺 ' + (n - got) + ' 张，改色不可用（images/masks/）');
            }
            if (!n) { one(); return; }
            for (var i = 0; i < n; i++) (function (i) {
                var img = new Image();
                img.onload = function () { masks[i] = img; got++; one(); };
                img.onerror = function () { one(); };
                img.src = dir + 'masks/' + encodeURIComponent(stem(files[i])) + '_mask.png';
            })(i);
        },

        /** original = 原图车色（config/frames.json 的 paint），color = 现在要显示的车色，都是 "#rrggbb"。相同 = 直接画原图。 */
        set: function (original, color) {
            orig = original;
            target = color;
            var o = rgb(original), t = rgb(color);
            baseL = Math.max(1, luma(o[0], o[1], o[2]));
            var l;
            for (l = 0; l < baseL; l++) shade[l] = Math.sqrt(l / baseL);
            for (; l <= 255; l++) shade[l] = 1;
            invHi = 1 / Math.max(1, 255 - baseL);
            tr = t[0]; tg = t[1]; tb = t[2];
            on = got > 0 && got === n && !same(original, color);
        },

        /** 把第 i 帧按位置 r（CSS 像素）画到 ctx 上：没改色就是一次 drawImage，改了色先在离屏 canvas 上换色。 */
        draw: function (ctx, st, i, r) {
            if (!on) { ctx.drawImage(st.frames[i], r.x, r.y, r.w, r.h); return; }
            var c = repaint(st, i, r);
            ctx.drawImage(c, 0, 0, c.width, c.height, 0, 0, st.w, st.h);
        },

        count: function () { return got; },
        active: function () { return on; },
        same: same,
        original: function () { return orig; },
        repaints: function () { return passes; },

        /** 页面销毁：丢掉遮罩，离屏 canvas 缩成 0（它的像素缓冲随之释放）。 */
        dispose: function () {
            masks = [];
            n = got = 0;
            on = false;
            if (scratch) { scratch.width = scratch.height = 0; }
            scratch = g = null;
        }
    };
})();
