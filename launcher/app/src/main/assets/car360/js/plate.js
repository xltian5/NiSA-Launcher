/* plate.js —— 车牌：一张牌面，按每一帧各自的四角坐标贴到车上。
   坐标在 config/plate-positions.json：每帧一项，前牌 { front }、后牌 { rear } 各给四个角
   [左上, 右上, 右下, 左下]（正对着牌面看时的顺序，x / y 是占帧图宽高的比例，0..1）；
   看不到牌的那一帧写 null —— 那一帧就不画牌，不拿固定位置硬盖。
   坐标用 tools/car360_annotator.html 在每一帧上拖四个角标出来。
   36 帧用的是同一张牌面（文字、底色、文字色一致），转车时牌跟着视角透视变化。

   Canvas 2D 没有透视变换：把牌面竖着切成 16 条，每一条用自己的仿射变换画上去，拼起来就是一个任意四边形。 */
(function () {
    'use strict';
    var C = window.Car360 = window.Car360 || {};

    var STRIPS = 16;           // 牌面竖着切几条
    var PLATE_BLUE = '#2a5fc0', PLATE_GREEN = '#2fa85a', PLATE_WHITE = '#ffffff';
    /** 排版按 264×84 算（和低模 Car3DView.plateBitmap 同一套数），位图开 2 倍大，放大看字不糊。 */
    var LW = 264, LH = 84, SS = 2;

    var plates = [];           // 每帧：null 或 [前牌四角 | null, 后牌四角 | null]（CSS 像素之外的原始比例）
    var plate = { text: '', bg: '', fg: '' };
    var tex = null, tg = null, dirty = true;

    function quad(v) {         // 校验一个四角坐标：四个点、每点两个 0..1 的数；不合规当没有
        if (!v || v.length !== 4) return null;
        var out = [];
        for (var i = 0; i < 4; i++) {
            var p = v[i];
            if (!p || p.length !== 2 || typeof p[0] !== 'number' || typeof p[1] !== 'number'
                    || !(p[0] >= 0 && p[0] <= 1 && p[1] >= 0 && p[1] <= 1)) return null;
            out.push([p[0], p[1]]);
        }
        return out;
    }

    /** 牌面位图（528×168）：白边 + 底色，左边省份一个字，右边地区字母和号码。牌面变了才重画。 */
    function texture() {
        if (!tex) { tex = document.createElement('canvas'); tg = tex.getContext('2d'); }
        if (!dirty) return tex;
        dirty = false;
        tex.width = LW * SS;
        tex.height = LH * SS;
        tg.setTransform(SS, 0, 0, SS, 0, 0);
        tg.clearRect(0, 0, LW, LH);
        var green = plate.text.length >= 8;                              // 满 8 位 = 新能源牌，默认绿底
        var back = plate.bg || (green ? PLATE_GREEN : PLATE_BLUE);
        var front = plate.fg || PLATE_WHITE;
        tg.fillStyle = front;
        tg.fillRect(0, 0, LW, LH);
        tg.fillStyle = back;
        tg.fillRect(3, 3, LW - 6, LH - 6);
        tg.textBaseline = 'alphabetic';
        tg.textAlign = 'left';
        tg.fillStyle = front;
        tg.font = 'bold 54px sans-serif';
        tg.fillText(plate.text.charAt(0), 14, 42 + 0.37 * 54);
        var rest = plate.text.substring(1);
        if (rest) {
            /* 号码先按 100 号字量宽，再等比缩到号码区（78..252）放得下为止（最多 60 号），在号码区里居中 */
            tg.font = 'bold 100px sans-serif';
            var at100 = tg.measureText(rest).width, size = Math.min(60, 174 * 100 / at100);
            tg.font = 'bold ' + size + 'px sans-serif';
            tg.fillText(rest, 78 + (174 - at100 * size / 100) / 2, 42 + 0.36 * size);
        }
        return tex;
    }

    /** 把牌面贴成一个四边形。p 是四个角在画面上的位置（CSS 像素）：[左上, 右上, 右下, 左下]。 */
    function warp(ctx, p, dpr) {
        var t = texture(), sw = t.width / STRIPS, th = t.height, over = 0.75;   // 每条向右多画一点，条与条之间不留缝
        var tl = p[0], tr = p[1], br = p[2], bl = p[3];
        var ux = (tr[0] - tl[0]) / STRIPS, uy = (tr[1] - tl[1]) / STRIPS;      // 上沿每一小条
        if (ux * ux + uy * uy < 0.0625) return;                                 // 牌面侧过来只剩一条线（整块窄于约 4 个 CSS 像素）：不画
        for (var s = 0; s < STRIPS; s++) {
            var u = s / STRIPS;
            var ax = tl[0] + (tr[0] - tl[0]) * u, ay = tl[1] + (tr[1] - tl[1]) * u;     // 这一条的上沿左端
            var bx = bl[0] + (br[0] - bl[0]) * u, by = bl[1] + (br[1] - bl[1]) * u;     // 这一条的下沿左端
            /* 仿射：x 轴 = 上沿方向（源图一个像素长），y 轴 = 从上沿左端到下沿左端 */
            ctx.setTransform(dpr * ux / sw, dpr * uy / sw, dpr * (bx - ax) / th, dpr * (by - ay) / th, dpr * ax, dpr * ay);
            ctx.drawImage(t, s * sw, 0, sw + over, th, 0, 0, sw + over, th);
        }
        ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    }

    C.Plate = {
        /** 读 config/plate-positions.json。done(缺的说明, 有牌的帧数)。 */
        load: function (url, n, done) {
            var x = new XMLHttpRequest();
            var fail = function (why) { plates = []; done(why, 0); };
            x.open('GET', url, true);
            x.onreadystatechange = function () {
                if (x.readyState !== 4) return;
                var data;
                if (!(x.status === 200 || (x.status === 0 && x.responseText.length > 0))) {
                    return fail('读不到车牌坐标 config/plate-positions.json（HTTP ' + x.status + '），不画车牌');
                }
                try { data = JSON.parse(x.responseText); } catch (e) { return fail('车牌坐标 config/plate-positions.json 不是合法的 JSON，不画车牌'); }
                var src = data && data.plates ? data.plates : [];
                plates = [];
                var count = 0;
                for (var i = 0; i < n; i++) {
                    var e = src[i];
                    plates[i] = e ? [quad(e.front), quad(e.rear)] : null;
                    if (plates[i] && (plates[i][0] || plates[i][1])) count++;
                }
                done(count ? '' : '车牌坐标 config/plate-positions.json 里没有任何一帧有车牌，不画车牌', count);
            };
            x.send(null);
        },

        /** { text, bg, fg }：bg / fg 是 "#rrggbb"，空串 = 出厂值（蓝牌，8 位新能源绿牌；白字）。空文字 = 不上牌。 */
        set: function (p) {
            plate = { text: p.text || '', bg: p.bg || '', fg: p.fg || '' };
            dirty = true;
        },

        /** 第 i 帧的车牌。r 是这一帧帧图在画面上的位置（CSS 像素）。 */
        draw: function (ctx, i, r, dpr) {
            var q = plates[i];
            if (!q || !plate.text) return;
            for (var k = 0; k < 2; k++) {
                var e = q[k];
                if (!e) continue;                       // 这一帧看不到这块牌：不画
                warp(ctx, [
                    [r.x + e[0][0] * r.w, r.y + e[0][1] * r.h], [r.x + e[1][0] * r.w, r.y + e[1][1] * r.h],
                    [r.x + e[2][0] * r.w, r.y + e[2][1] * r.h], [r.x + e[3][0] * r.w, r.y + e[3][1] * r.h]], dpr);
            }
        },

        count: function () {
            var c = 0;
            for (var i = 0; i < plates.length; i++) if (plates[i] && (plates[i][0] || plates[i][1])) c++;
            return c;
        },

        dispose: function () {
            plates = [];
            dirty = true;
            if (tex) { tex.width = tex.height = 0; }
            tex = tg = null;
        }
    };
})();
