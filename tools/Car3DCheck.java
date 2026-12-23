import io.github.ybshayu.ns.ui.minim.Car3D;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.imageio.ImageIO;

/**
 * 车模自检：不需要 Android SDK，也不需要设备，只要 JDK 11+。
 *
 * <pre>
 * javac -encoding UTF-8 -d _scratch/car3d launcher/app/src/main/java/io/github/ybshayu/ns/ui/minim/Car3D.java
 * java -Dfile.encoding=UTF-8 -cp _scratch/car3d tools/Car3DCheck.java [_scratch/car3d/sheet.png]
 * java -Dfile.encoding=UTF-8 -cp _scratch/car3d tools/Car3DCheck.java debug yaw pitch out.png      # 某个角度哪里画错了
 * </pre>
 * （-Dfile.encoding=UTF-8：中文 Windows 上 JDK 17 的默认编码是 GBK，不加的话源码里的中文会被读坏。）
 *
 * 断言六件事，任何一条不过就以非 0 退出：
 * <ol>
 *   <li>网格：下标都在范围内，每个面至少 3 个顶点、法线都是单位长；</li>
 *   <li>取景：整圈转下来（俯角取值范围内）车身都不出框，最低点始终贴着视图底缘；</li>
 *   <li>朝向：车尾正对时只有后牌可见，车头正对时只有前牌可见，正侧面时都看不见；
 *       正对时牌面的四个角在屏幕上还是 左上 / 右上 / 右下 / 左下 —— 贴上去的字才不会镜像；</li>
 *   <li>车牌规则：省份 → 字母 → 字母数字，最多 8 位，逐位退格；</li>
 *   <li>遮挡：每个角度把所有面扫成像素取最近，和画家算法的结果逐像素比 —— 该露出来的面没被盖住，
 *       看进车厢的像素画上去的都是黑的内壁。</li>
 * </ol>
 * 外带车漆预设和 36 帧看车页之间那几条约定：启动参数 hash（Car3D.startHash）、默认原车色（见 bridge），
 * 以及启动参数装进真实 index.html 的位置（Car3D.injectStart，见 inject）。
 * 另外渲染一张多角度拼图（sheet.png）给人工核对观感 —— 好不好看这部分断言不了。
 * 拼图最下面一块是主页卡片那块空档的原尺寸（396×370 设计像素），车在卡片上有多大按那块看。
 */
public class Car3DCheck {

    private static final Car3D CAR = new Car3D();
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("debug")) {
            debug(args);
            return;
        }
        System.out.println("网格：" + Car3D.faceCount() + " 个面，" + Car3D.vertexCount() + " 个顶点");
        mesh();
        fit();
        facing();
        plateRules();
        bridge();
        inject();
        rasterChecks();
        String out = args.length > 0 ? args[0] : "_scratch/car3d/sheet.png";
        sheet(out);
        System.out.println("拼图：" + out);
        System.out.println(failed == 0 ? "PASS" : "FAIL：" + failed + " 项没过");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void check(boolean ok, String what) {
        if (!ok) failed++;
        System.out.println((ok ? "  ok    " : "  FAIL  ") + what);
    }

    private static void mesh() {
        int bad = 0;
        for (int f = 0; f < Car3D.faceCount(); f++) {
            int[] idx = Car3D.face(f);
            if (idx.length < 3) bad++;
            for (int i : idx) if (i < 0 || i >= Car3D.vertexCount()) bad++;
            float[] n = Car3D.normal(f);
            if (Math.abs(Math.sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]) - 1.0) > 1e-3) bad++;
        }
        check(bad == 0, "下标与法线都正常（异常 " + bad + " 处）");
        int[] sh = Car3D.shadowPixels();
        check((sh[(Car3D.shadowHeight() / 2) * Car3D.shadowWidth() + Car3D.shadowWidth() / 2] >>> 24) >= 0x90
                && sh[0] == 0, "车底阴影：车心下面最浓、贴图四角全透明");
    }

    private static void fit() {
        /* 主页卡片收起 / 展开、设置页大预览、各种窄高矮胖 */
        int[][] sizes = {{396, 370}, {396, 140}, {396, 60}, {594, 555}, {640, 450}, {300, 260}};
        int outside = 0, floating = 0, empty = 0, total = 0;
        float wide = 0, tall = 0;
        String where = "";
        for (int[] size : sizes) {
            for (int yaw = 0; yaw < 360; yaw += 5) {
                for (float pitch = Car3D.PITCH_MIN; pitch <= Car3D.PITCH_MAX + 0.5f; pitch += 5f) {
                    CAR.render(yaw, pitch, size[0], size[1], Car3D.DEFAULT_BODY, false);
                    total++;
                    if (CAR.left < 0 || CAR.top < 0 || CAR.right > size[0] || CAR.bottom > size[1]) outside++;
                    if (CAR.bottom < size[1] * 0.9f) floating++;
                    if (CAR.n < 8) empty++;
                    float w = (CAR.right - CAR.left) / CAR.scale, h = (CAR.bottom - CAR.top) / CAR.scale;
                    if (w > wide) {
                        wide = w;
                        where = "yaw " + yaw + " pitch " + (int) pitch;
                    }
                    /* 实际纵向展开 ÷ render() 给纵向留的预算，超过 1 就会在窄高视图里出框 */
                    float use = h / (float) (Math.sin(Math.toRadians(pitch)) * 4.83f
                            + 1.76f * Math.cos(Math.toRadians(pitch)));
                    if (use > tall) tall = use;
                }
            }
        }
        check(outside == 0, "扫 " + total + " 个角度（6 种视图大小），车身不出框（出框 " + outside + " 次）");
        check(floating == 0, "最低点始终贴着视图底缘（悬空 " + floating + " 次）");
        check(empty == 0, "每帧至少画出 8 个面（过少 " + empty + " 次）");
        check(tall < 1f, "纵向展开没超过留量（最多用到 " + String.format("%.1f", tall * 100) + "%）");
        System.out.println("  横向最大展开 / 缩放 = " + String.format("%.3f", wide) + "（" + where + "），横向留量 5.5、纵向留量 4.83");
    }

    private static void facing() {
        CAR.render(0f, 38f, 396, 370, Car3D.DEFAULT_BODY, false);
        check(CAR.plateR >= 0 && CAR.plateF < 0 && upright(CAR.plateR),
                "车尾正对时只有后牌可见，牌面四个角就是屏幕上的 左上 / 右上 / 右下 / 左下（贴上去的字不镜像、不倒置）");
        CAR.render(180f, 38f, 396, 370, Car3D.DEFAULT_BODY, false);
        check(CAR.plateF >= 0 && CAR.plateR < 0 && upright(CAR.plateF), "车头正对时只有前牌可见，四个角也是这个次序");
        CAR.render(90f, 38f, 396, 370, Car3D.DEFAULT_BODY, false);
        check(CAR.plateR < 0 && CAR.plateF < 0, "正侧面时两块牌都看不见");
    }

    private static boolean upright(int plate) {
        int[] q = Car3D.face(plate);
        return CAR.px[q[0]] < CAR.px[q[1]] && CAR.py[q[0]] < CAR.py[q[2]] && CAR.py[q[0]] < CAR.py[q[3]];
    }

    private static void plateRules() {
        boolean ok = "京".equals(Car3D.append("", "京"));
        ok &= Car3D.append("", "A") == null && Car3D.append("", "粤X") == null;
        ok &= "京A".equals(Car3D.append("京", "A")) && Car3D.append("京", "5") == null
                && Car3D.append("京", "O") == null;
        ok &= "京A1".equals(Car3D.append("京A", "1")) && "京AB".equals(Car3D.append("京A", "B"))
                && Car3D.append("京A", "·") == null;
        ok &= "京A12345".equals(Car3D.append("京A1234", "5")) && Car3D.append("京A12345", "6") != null;
        ok &= Car3D.append("京A123456", "7") == null && Car3D.isNewEnergy("京A123456")
                && !Car3D.isNewEnergy("京A12345");
        ok &= "京A12345".equals(Car3D.deleteLast("京A123456")) && "".equals(Car3D.deleteLast("京"))
                && "".equals(Car3D.deleteLast(""));
        ok &= Car3D.pickingProvince("") && !Car3D.pickingProvince("京")
                && "京A·12345".equals(Car3D.display("京A12345"));
        check(ok, "车牌规则：省份 → 字母 → 字母数字，最多 8 位，逐位退格");
    }

    /** 和看车页（assets/car360）之间的约定（36 帧看车在主页上，这套低模只是它的替身）：
     *  Car360Web 拼给页面的启动参数、送进 JS 的字符串字面量。页面对同一条启动参数的解析由 tools/check_car360.js 第 8 节验。 */
    private static void bridge() {
        String h = Car3D.startHash(0xFFA92327, "粤B123456", "#ffd400", "#17191d", true, true, 12f, 1.5f, 24.5f, -8f, true);
        check("#c=a92327&p=%E7%B2%A4B123456&pb=ffd400&pf=17191d&n=1&f=12.0&z=1.5&x=24.5&y=-8.0&q=1".equals(h), "启动参数全字段：车漆 / 车牌（URL 编码）/ 牌面颜色 / 夜间 / 停在第几帧、缩放、偏移 / 垫着快照时不画进度  " + h);
        check("#c=293860&p=".equals(Car3D.startHash(Car3D.DEFAULT_BODY, "", "", "", false, false, 0f, 1f, 0f, 0f, false)),
                "出厂设置：不带牌面颜色和视角，页面用自己的默认值");
        check("\"\\u4e2dA\\\"\\\\n\"".equals(Car3D.jsQuote("中A\"\\n")), "JS 字符串字面量：非 ASCII 写成 \\uXXXX，引号和反斜杠转义  " + Car3D.jsQuote("中A\"\\n"));
        check(Car3D.parseHex("#Abc123", 0) == 0xFFABC123 && Car3D.parseHex("abc123", 0) == 0xFFABC123
                        && Car3D.parseHex("#fff", -1) == -1 && Car3D.parseHex("#bc123", -1) == -1 && Car3D.parseHex(null, -1) == -1
                        && Car3D.parseHex("#000000", -1) == 0xFF000000,
                "\"#rrggbb\" 解析：大小写都认、必须六位，纯黑也算合法颜色");
        boolean six = Car3D.PAINTS.length == Car3D.PAINT_NAMES.length && Car3D.PAINTS[0] == Car3D.DEFAULT_BODY;
        for (int c : Car3D.PAINTS) six &= Car3D.hex(c).equals(Car3D.hex(Car3D.parseHex(Car3D.hex(c), 0)));
        check(six, "车漆预设和名称一一对应，第一个是出厂色，hex / parseHex 来回一致");
        /* 上次的快照 vs Prefs 里的视角：页面报的是 double（缩放四位小数、偏移两位小数），Prefs 存成 float 再读出来 */
        double[] snap = {34, 1.5833, -119.97, 0.01};
        float[] now = {(float) snap[0], (float) snap[1], (float) snap[2], (float) snap[3]};
        check(Car3D.sameView(snap, now), "快照记下的视角和 Prefs 里存下来的同一份（double -> float）对得上");
        check(!Car3D.sameView(snap, new float[]{35, 1.5833f, -119.97f, 0.01f}) && !Car3D.sameView(snap, new float[]{34, 1.5933f, -119.97f, 0.01f})
                        && !Car3D.sameView(snap, new float[]{34, 1.5833f, -120.5f, 0.01f}) && !Car3D.sameView(snap, new float[]{34, 1.5833f, -119.97f, 0.04f})
                        && !Car3D.sameView(new double[]{34, 1.5833, Double.NaN, 0}, now),
                "差一帧、缩放差百分之一、偏移差半个像素、缺字段：都当对不上（垫错了，页面换上车会跳）");
    }

    /** 启动参数装进真实的 index.html（Car360Web.load 的做法）：占位换成参数，落在注释之外、页面其它脚本之前。
     *  v1.0.4 真机上出过一次：按标签名找位置，结果插进了文件开头那段注释里，保存的车牌 / 车色 / 视角全没恢复。 */
    private static void inject() throws Exception {
        String file = "launcher/app/src/main/assets/car360/index.html";
        String html = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(file)), "UTF-8");
        String hash = Car3D.startHash(0xFFA92327, "粤B123456", "#ffd400", "#17191d", true, true, 12f, 1.5f, 24.5f, -8f, true);
        String page = Car3D.injectStart(html, hash);
        String line = "window.__CAR360_START__=" + Car3D.jsQuote(hash);
        int at = page == null ? -1 : page.indexOf(line);
        String before = at < 0 ? "" : page.substring(0, at);
        int open = count(before, "<!--"), close = count(before, "-->");
        int head = page == null ? -1 : page.indexOf("</head>"), first = page == null ? -1 : page.indexOf("<script src=");
        check(page != null && at >= 0 && open == close, "启动参数落在 index.html 的注释之外（" + file + "，按占位的原文找位置，"
                + (at < 0 ? "没找到" : "它前面 " + open + " 段注释都已结束") + "）");
        check(at >= 0 && at < head && head < first, "启动参数在 head 里、页面其它脚本之前（storage.js 启动时要读它）");
        check(page != null && page.indexOf(Car3D.START_MARK) < 0
                        && page.length() == html.length() - Car3D.START_MARK.length() + line.length(),
                "占位换成参数，页面其余部分一字不动  " + line);
        check(Car3D.injectStart("<!doctype html><html><head></head></html>", "#c=293860&p=") == null,
                "页面里没有占位：返回 null，调用方当看车页不可用");
    }

    private static int count(String s, String part) {
        int n = 0;
        for (int at = s.indexOf(part); at >= 0; at = s.indexOf(part, at + part.length())) n++;
        return n;
    }

    /* ---------- 光栅检查：把每个面老老实实扫成像素，和画家算法的结果逐像素比 ---------- */

    /** 检查用的画布：主页导航卡上那块空档的原始大小（设计像素）。 */
    private static final int RW = 396, RH = 370, NPIX = RW * RH;
    private static final float[] RX = new float[64], RY = new float[64], RD = new float[64];
    private static final float[] XX = new float[64], DD = new float[64];
    /** zw / zd：每个像素上离观察者最近的面和它的深度；pw / pd：画家算法最后画上去的面和它的深度。 */
    private static final int[] zw = new int[NPIX], pw = new int[NPIX];
    private static final float[] zd = new float[NPIX], pd = new float[NPIX];
    /** 哪些面这一帧会画（朝向观察者的面、车厢内壁、看得见的那块牌）。 */
    private static final boolean[] drawn = new boolean[Car3D.faceCount()];
    private static int hit;

    private interface Span {
        /** 像素 p 的中心落在了多边形里，d 是这个像素中心的视线深度。 */
        void at(int p, float d);
    }

    private static final Span NEAREST = (p, d) -> {
        if (zw[p] < 0 || d < zd[p]) {
            zw[p] = hit;
            zd[p] = d;
        }
    };
    private static final Span LAST = (p, d) -> {
        pw[p] = hit;
        pd[p] = d;
    };

    /**
     * 扫描线光栅化：像素中心落在多边形里才算，左右都是半开区间 —— 拼在一起的两个面
     * 不会同时盖住一个像素，也不会漏掉接缝上的像素。
     */
    private static void raster(int count, Span span) {
        float top = Float.MAX_VALUE, bottom = -Float.MAX_VALUE;
        for (int k = 0; k < count; k++) {
            if (RY[k] < top) top = RY[k];
            if (RY[k] > bottom) bottom = RY[k];
        }
        for (int row = Math.max(0, (int) top - 1); row <= Math.min(RH - 1, (int) bottom + 1); row++) {
            float yc = row + 0.5f;
            int m = 0;
            for (int k = 0; k < count; k++) {
                int a = k, b = (k + 1) % count;
                if ((RY[a] <= yc) == (RY[b] <= yc)) continue;
                float t = (yc - RY[a]) / (RY[b] - RY[a]);
                float x = RX[a] + t * (RX[b] - RX[a]);
                float d = RD[a] + t * (RD[b] - RD[a]);
                int j = m++;
                while (j > 0 && XX[j - 1] > x) {           // 交点按 x 排序，两两成对（奇偶规则）
                    XX[j] = XX[j - 1];
                    DD[j] = DD[j - 1];
                    j--;
                }
                XX[j] = x;
                DD[j] = d;
            }
            for (int i = 0; i + 1 < m; i += 2) {
                float xa = XX[i], xb = XX[i + 1], da = DD[i], db = DD[i + 1];
                int x0 = Math.max(0, (int) Math.ceil(xa - 0.5f));
                int x1 = Math.min(RW, (int) Math.ceil(xb - 0.5f));
                for (int x = x0; x < x1; x++) {
                    span.at(row * RW + x, xb > xa ? da + (db - da) * (x + 0.5f - xa) / (xb - xa) : da);
                }
            }
        }
    }

    private static void rasterFace(int f, Span span) {
        int[] idx = Car3D.face(f);
        for (int k = 0; k < idx.length; k++) {
            RX[k] = CAR.px[idx[k]];
            RY[k] = CAR.py[idx[k]];
            RD[k] = CAR.pd[idx[k]];
        }
        raster(idx.length, span);
    }

    /** 算一个角度，填 zw / pw：zw 是"真值"（不分正反面、每个像素取最近的面），pw 是画家算法画出来的。 */
    private static void probe(int yaw, float pitch) {
        int faces = Car3D.faceCount();
        CAR.render(yaw, pitch, RW, RH, Car3D.DEFAULT_BODY, false);
        Arrays.fill(zw, -1);
        Arrays.fill(pw, -1);
        Arrays.fill(drawn, false);
        for (int k = 0; k < CAR.n; k++) drawn[CAR.order[k]] = true;
        if (CAR.plateR >= 0) drawn[CAR.plateR] = true;
        if (CAR.plateF >= 0) drawn[CAR.plateF] = true;

        for (int f = 0; f < faces; f++) {
            if (!drawn[f]) continue;                  // 只剩差一点正对、没贴的那块牌
            hit = f;
            rasterFace(f, NEAREST);
        }
        for (int k = 0; k < CAR.n; k++) {
            hit = CAR.order[k];
            rasterFace(hit, LAST);
        }
        for (int f : new int[]{CAR.plateR, CAR.plateF}) {
            if (f >= 0) {
                hit = f;
                rasterFace(f, LAST);
            }
        }
    }

    /** 这个像素的毛病：0 没有；1 排错（最近的面该露出来，却被别的盖住了）；2 看穿（视线进了车厢，画上去的却不是黑的内壁）。 */
    private static int fault(int p) {
        int w = zw[p], q = pw[p];
        if (w < 0 || w == q) return 0;
        boolean nearestDark = CAR.colors[w] == Car3D.C_INTERIOR;
        boolean paintedDark = q < 0 || CAR.colors[q] == Car3D.C_INTERIOR;
        /* 接缝上的像素：两块面在那儿的深度几乎一样，浮点误差归谁都对，不算 */
        boolean seam = q >= 0 && Math.abs(zd[p] - pd[p]) <= 1e-3f;
        if (nearestDark) return paintedDark || seam ? 0 : 2;
        return seam ? 0 : 1;
    }

    private static void rasterChecks() {
        int frames = 0, orderBad = 0, throughBad = 0;
        String whereOrder = "", whereThrough = "";
        for (int yaw = 0; yaw < 360; yaw += 1) {
            for (float pitch = Car3D.PITCH_MIN; pitch <= Car3D.PITCH_MAX; pitch += 1f) {
                probe(yaw, pitch);
                frames++;
                int o = 0, t = 0;
                for (int p = 0; p < NPIX; p++) {
                    int k = fault(p);
                    if (k == 1) o++;
                    else if (k == 2) t++;
                }
                orderBad += o;
                throughBad += t;
                if (whereOrder.isEmpty() && o > 0) whereOrder = "yaw " + yaw + " pitch " + (int) pitch;
                if (whereThrough.isEmpty() && t > 0) whereThrough = "yaw " + yaw + " pitch " + (int) pitch;
            }
        }
        check(orderBad == 0, "扫 " + frames + " 个角度，离观察者最近的面最后都画在最上面（排错 " + orderBad
                + " 个像素" + (whereOrder.isEmpty() ? "" : "，首次出现在 " + whereOrder) + "）");
        check(throughBad == 0, "看进车厢的像素画上去的都是黑的内壁，不露卡片底色、不露出别的面（看穿 "
                + throughBad + " 个像素" + (whereThrough.isEmpty() ? "" : "，首次出现在 " + whereThrough) + "）");
    }

    /** debug yaw pitch out.png：把这个角度画出来，排错的像素标红、看穿的标品红，并列出是哪两块面。 */
    private static void debug(String[] a) throws Exception {
        probe(Integer.parseInt(a[1]), Float.parseFloat(a[2]));
        int[] img = new int[NPIX];
        Arrays.fill(img, 0xFFFFFF);
        Map<String, Integer> tally = new TreeMap<String, Integer>();
        for (int p = 0; p < NPIX; p++) {
            int k = fault(p);
            if (pw[p] >= 0) img[p] = CAR.colors[pw[p]];
            if (k == 1) img[p] = 0xFFE02020;
            else if (k == 2) img[p] = 0xFFE020E0;
            if (k == 0) continue;
            String key = (k == 1 ? "排错  最近的 " : "看穿  最近的 ") + name(zw[p]) + "   画上去的 "
                    + (pw[p] < 0 ? "无" : name(pw[p]));
            Integer n = tally.get(key);
            tally.put(key, n == null ? 1 : n + 1);
        }
        BufferedImage out = new BufferedImage(RW, RH, BufferedImage.TYPE_INT_RGB);
        out.setRGB(0, 0, RW, RH, img, 0, RW);
        ImageIO.write(out, "png", new File(a[3]));

        List<Map.Entry<String, Integer>> rows = new ArrayList<Map.Entry<String, Integer>>(tally.entrySet());
        rows.sort((x, y) -> y.getValue() - x.getValue());
        for (Map.Entry<String, Integer> e : rows) System.out.println(String.format("%6d  %s", e.getValue(), e.getKey()));
        System.out.println("图：" + a[3]);
    }

    private static String name(int f) {
        int[] idx = Car3D.face(f);
        float x = 0, y = 0, z = 0;
        for (int i : idx) {
            float[] v = Car3D.vertex(i);
            x += v[0];
            y += v[1];
            z += v[2];
        }
        float[] n = Car3D.normal(f);
        return String.format("#%d 面心(%.2f,%.2f,%.2f) 法线(%.2f,%.2f,%.2f)", f, x / idx.length, y / idx.length,
                z / idx.length, n[0], n[1], n[2]);
    }

    /* ---------- 拼图 ---------- */

    private static final int CW = 300, CH = 292, LABEL = 22;

    /** 每格：yaw、pitch、是否夜间（0 / 1）、车身色。前三行是昼间三个俯角各转一圈的抽样，末行是夜间 + 换色 + 绿牌。 */
    private static final float D = Car3D.DEFAULT_BODY;
    private static final float[][] CELLS = {
            {Car3D.DEFAULT_YAW, Car3D.DEFAULT_PITCH, 0, D}, {0f, 38f, 0, D}, {60f, 38f, 0, D},
            {90f, 38f, 0, D}, {150f, 38f, 0, D}, {180f, 38f, 0, D},
            {Car3D.DEFAULT_YAW, 20f, 0, D}, {0f, 20f, 0, D}, {60f, 20f, 0, D},
            {90f, 20f, 0, D}, {150f, 20f, 0, D}, {180f, 20f, 0, D},
            {Car3D.DEFAULT_YAW, 65f, 0, D}, {0f, 65f, 0, D}, {60f, 65f, 0, D},
            {90f, 65f, 0, D}, {150f, 65f, 0, D}, {180f, 65f, 0, D},
            {Car3D.DEFAULT_YAW, 38f, 1, D}, {60f, 38f, 1, D}, {150f, 38f, 1, D},
            {180f, 38f, 1, D}, {315f, 30f, 0, 0xFF2E6BF0}, {140f, 50f, 0, 0xFFC62828}};
    private static final String[] PLATES = new String[24];

    static {
        Arrays.fill(PLATES, "京A12345");
        PLATES[23] = "沪AD12345";
    }

    private static void sheet(String out) throws Exception {
        /* 最下面留一块给主页卡片那块空档的原尺寸图（396×370）：上面的格子为了排版缩过，车在卡片上有多大按那块看 */
        BufferedImage img = new BufferedImage(CW * 6, CH * 4 + 370, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        for (int i = 0; i < CELLS.length; i++) {
            float[] c = CELLS[i];
            boolean night = c[2] == 1f;
            int x = (i % 6) * CW, y = (i / 6) * CH;
            /* 格子底色仿极简卡；格子是主页导航卡上那块空档的宽高比（约 396×370），这里等比缩到格子里 */
            Graphics2D cell = painter(img.getSubimage(x, y, CW - 4, CH - 4), night);
            cell.translate(4, LABEL);
            cell.setClip(new Rectangle2D.Float(0, 0, CW - 8, CH - LABEL - 4));
            draw(cell, c[0], c[1], CW - 8, CH - LABEL - 4, (int) c[3], PLATES[i], night);
            cell.dispose();
            g.setColor(night ? Color.WHITE : new Color(0xFF232D3B));
            g.drawString("yaw " + (int) c[0] + "  pitch " + (int) c[1]
                    + (night ? "  夜" : "") + (i == 0 ? "  出厂角度" : "")
                    + (c[3] != D ? "  换色" : "") + (i == 23 ? "  绿牌" : ""), x + 8, y + 16);
        }
        Graphics2D real = painter(img.getSubimage(0, CH * 4, 396, 370), false);
        draw(real, Car3D.DEFAULT_YAW, Car3D.DEFAULT_PITCH, 396, 370, (int) D, PLATES[0], false);
        real.dispose();
        g.setColor(new Color(0xFF232D3B));
        g.drawString("出厂角度，主页卡片上那块空档的原尺寸（396×370）", 8, CH * 4 + 16);
        g.dispose();
        File file = new File(out);
        File dir = file.getAbsoluteFile().getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        ImageIO.write(img, "png", file);
    }

    /** 一块画布：抗锯齿、双线性，铺上极简卡的底色（昼 雾蓝→雾白，夜 深灰蓝）。 */
    private static Graphics2D painter(BufferedImage img, boolean night) {
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setPaint(new java.awt.GradientPaint(0, 0, new Color(night ? 0xFF2A3C59 : 0xFFD2DDEF),
                0, img.getHeight(), new Color(night ? 0xFF283245 : 0xFFF4F6F8)));
        g.fillRect(0, 0, img.getWidth(), img.getHeight());
        return g;
    }

    private static final BasicStroke STROKE = new BasicStroke(1.2f);
    private static final BufferedImage SHADOW_IMG = sprite();

    private static BufferedImage sprite() {
        BufferedImage img = new BufferedImage(Car3D.shadowWidth(), Car3D.shadowHeight(),
                BufferedImage.TYPE_INT_ARGB);
        img.setRGB(0, 0, img.getWidth(), img.getHeight(), Car3D.shadowPixels(), 0, img.getWidth());
        return img;
    }

    private static void draw(Graphics2D g, float yaw, float pitch, float w, float h, int body,
                             String plate, boolean night) {
        CAR.render(yaw, pitch, w, h, body, night);
        /* 阴影：和车机上同一张贴图、同一个变换 */
        g.drawImage(SHADOW_IMG, new AffineTransform(CAR.shadow[0], CAR.shadow[1], CAR.shadow[3],
                CAR.shadow[4], CAR.shadow[2], CAR.shadow[5]), null);
        for (int k = 0; k < CAR.n; k++) {
            int f = CAR.order[k];
            Path2D.Float p = poly(f);
            /* 相邻的面之间抗锯齿会漏出细缝，描一圈同色边盖住 */
            g.setColor(new Color(CAR.colors[f], true));
            g.fill(p);
            g.setStroke(STROKE);
            g.draw(p);
        }
        if (CAR.plateR >= 0) plate(g, CAR.plateR, plate);
        if (CAR.plateF >= 0) plate(g, CAR.plateF, plate);
    }

    private static Path2D.Float poly(int f) {
        int[] idx = Car3D.face(f);
        Path2D.Float p = new Path2D.Float();
        for (int k = 0; k < idx.length; k++) {
            if (k == 0) p.moveTo(CAR.px[idx[k]], CAR.py[idx[k]]);
            else p.lineTo(CAR.px[idx[k]], CAR.py[idx[k]]);
        }
        p.closePath();
        return p;
    }

    /** 车牌：正交投影下牌照在屏上是平行四边形，三点的仿射就够。牌面位图和版式照搬 Car3DView.plateBitmap。 */
    private static void plate(Graphics2D g, int f, String text) {
        int[] q = Car3D.face(f);            // 左上 / 右上 / 右下 / 左下
        BufferedImage bmp = new BufferedImage(132, 42, BufferedImage.TYPE_INT_RGB);
        Graphics2D b = bmp.createGraphics();
        b.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        b.scale(0.5, 0.5);                  // 下面按 264×84 排版
        b.setColor(Color.WHITE);
        b.fillRect(0, 0, 264, 84);
        b.setColor(new Color(Car3D.isNewEnergy(text) ? Car3D.PLATE_GREEN : Car3D.PLATE_BLUE));
        b.fillRect(3, 3, 258, 78);
        if (text.length() > 0) {
            /* 省份在左；号码先按 100 号字量宽，再缩到号码区（78..252）放得下为止，最多 60 号 */
            b.setColor(Color.WHITE);
            Font font = new Font(Font.SANS_SERIF, Font.BOLD, 54);
            b.setFont(font);
            b.drawString(text.substring(0, 1), 14f, 42f + 0.37f * 54f);
            if (text.length() > 1) {
                String rest = text.substring(1);
                float at100 = b.getFontMetrics(font.deriveFont(100f)).stringWidth(rest);
                float size = Math.min(60f, 174f * 100f / at100);
                Font fitted = font.deriveFont(size);
                b.setFont(fitted);
                b.drawString(rest, 78f + (174f - b.getFontMetrics(fitted).stringWidth(rest)) / 2f, 42f + 0.36f * size);
            }
        }
        b.dispose();
        double tx = CAR.px[q[0]], ty = CAR.py[q[0]];
        AffineTransform at = new AffineTransform((CAR.px[q[1]] - tx) / 132, (CAR.py[q[1]] - ty) / 132,
                (CAR.px[q[3]] - tx) / 42, (CAR.py[q[3]] - ty) / 42, tx, ty);
        g.setClip(poly(f));
        g.drawImage(bmp, at, null);
        g.setClip(null);
    }
}
