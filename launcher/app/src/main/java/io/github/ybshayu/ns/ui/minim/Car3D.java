package io.github.ybshayu.ns.ui.minim;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * 车模的几何、投影和车牌规则 —— 纯 Java，不碰 android.*。
 * {@code tools/Car3DCheck.java} 在电脑上直接跑它出图自检，不需要 SDK 和设备。
 *
 * <p>坐标：x 指向车头，y 向上，z 指向车身右侧，单位约等于米。yaw 让车绕竖轴转
 * （0 = 车尾正对观察者），pitch 是视线俯角，只从上往下看，不钻到车底。
 *
 * <p>画法是正交投影 + 画家算法：面按「段 × 100 + 深度」从大到小排，一个一个画满，不做逐像素深度。
 * 段大的先画，段怎么分见 {@link #rank}。另外三条通则：
 * <ul>
 *   <li>背向观察者的车壳面当作车厢内壁，画成近黑。掠过车身看过去、或者从轮拱缝里看进去时，
 *       看到的是黑的车厢，不是卡片底色；</li>
 *   <li>一个轮子上的那几片按轮心排，片与片的先后由构造顺序定；</li>
 *   <li>灯和中网紧跟宿主面。</li>
 * </ul>
 * 车壳只有轮拱和车底两个开口，车厢里没有东西可看，所以背面统一是黑的。
 * 从侧裙下面看进去落在车底阴影上（{@link #shadowPixels()} 那张贴图，最先画）。
 * 车牌由 Car3DView 贴图、最后画。
 * Car3DCheck 拿逐像素 z-buffer 把整圈角度都对了一遍，哪里排错都会报出来。
 * ponytail: 画家算法；真出现错序再升级成逐像素 z-buffer。
 *
 * <p>v1.0.4 起极简导航卡上住的是 36 帧看车（{@link Car360Web}：36 张车图按拖动距离换帧，不用模型）。
 * 这套低模只在看车页起不来（素材缺失、WebView 不可用）的时候顶上 —— 加载期间不垫它，垫的是上次留下的快照
 * （见 {@link Car3DHost}）：先出一辆低模再跳成真车，像是出了错。
 * 车漆预设、"#rrggbb" 小工具、和看车页之间的两条约定（启动参数、JS 字符串字面量）两头共用，所以留在这里。
 */
public final class Car3D {

    public Car3D() {
    }

    /* ================= 角度 ================= */

    /** 俯角下限：再低就能从车底看见对侧车轮（画法上没有车底面）。 */
    public static final float PITCH_MIN = 14f;
    public static final float PITCH_MAX = 85f;
    /** 出厂角度：车尾略偏、从上方看下去，车牌看得见，又看得出是立体的。 */
    public static final float DEFAULT_YAW = 22f;
    public static final float DEFAULT_PITCH = 38f;

    /* ================= 参数表：车模的比例全在这一段，调外观只改这里 ================= */

    /** 车身下沿（保险杠底）/ 腰线（机舱盖、肩部）/ 车顶。 */
    private static final float Y0 = 0.40f, Y1 = 1.14f, Y2 = 1.76f;
    private static final float AXLE = 1.42f;         // 前后轴到车心的距离
    private static final float WHEEL_R = 0.38f;
    private static final float ARCH_R = 0.46f;       // 轮拱开口，比轮胎大一圈
    /** 胎面的内外两个面到中线的横向距离；外面和车身侧面齐平。 */
    private static final float TYRE_IN = 0.70f, TYRE_OUT = 0.945f;
    /** 车牌比真实比例大一些：主页卡片上车宽只有一百多像素，按真实比例就只剩一道白线。 */
    private static final float PLATE_W = 0.66f, PLATE_H = PLATE_W * 7f / 22f;

    /** 车身俯视轮廓（x, z），首尾相接；前后角各削一刀，看着不像纯方块。下标 0/1 是车尾两角。 */
    private static final float[][] PLAN = {
            {-2.30f, -0.72f}, {-2.30f, 0.72f}, {-2.14f, 0.95f}, {1.98f, 0.95f},
            {2.30f, 0.70f}, {2.30f, -0.70f}, {1.98f, -0.95f}, {-2.14f, -0.95f}};

    /* 面的材质 */
    private static final byte BODY = 1, GLASS = 2, TIRE = 3, HUB = 4, DARK = 5,
            HEAD = 6, TAIL = 7, PLATE_R = 8, PLATE_F = 9;
    /**
     * 面归哪一段画：0 = 车身（前后脸、侧面、机舱盖、后备厢盖、肩部）；1 / 3 = z 负侧 / 正侧的驾驶舱侧面
     * （玻璃、B 柱）；2 / 4 = z 负侧 / 正侧的后视镜；5 = 车轮；6 = 车顶和前后风挡。
     * 驾驶舱的面（1、3、6）单独归类，因为它们的背面也靠前：玻璃往里斜，从另一侧斜着看，玻璃的内侧
     * 悬在肩部上方、挡住肩部。车身面的背面则垫在最底下（从近侧轮拱看过去，远侧车身的内壁在车轮后面）。
     */
    private static final byte L_SHELL = 0, L_CABIN_N = 1, L_MIRROR_N = 2, L_CABIN_P = 3, L_MIRROR_P = 4,
            L_WHEEL = 5, L_TOP = 6;
    /** 法线定向和排序用的参考点下标：1..4 四个轮心，5 / 6 左右后视镜。 */
    private static final byte R_CAR = 0, R_MIRROR_N = 5, R_MIRROR_P = 6;
    private static final float[][] REF_PTS = {
            {0f, 0.70f, 0f},
            {-AXLE, WHEEL_R, -(TYRE_IN + TYRE_OUT) / 2}, {-AXLE, WHEEL_R, (TYRE_IN + TYRE_OUT) / 2},
            {AXLE, WHEEL_R, -(TYRE_IN + TYRE_OUT) / 2}, {AXLE, WHEEL_R, (TYRE_IN + TYRE_OUT) / 2},
            {0.73f, Y1 + 0.13f, -1.02f}, {0.73f, Y1 + 0.13f, 1.02f}};

    /* 固定颜色（车色由用户定，灯色分昼夜）。下标对材质。 */
    private static final int C_GLASS = 0xFF26313D, C_TIRE = 0xFF17191C, C_HUB = 0xFFC9D0D8, C_DARK = 0xFF1B2026;
    private static final int[] C_FIXED = {0, 0, C_GLASS, C_TIRE, C_HUB, C_DARK, 0, 0, 0, 0};
    private static final int C_HEAD_DAY = 0xFFDCE5EE, C_TAIL_DAY = 0xFF8C1D22,
            C_HEAD_NIGHT = 0xFFFFF3B0, C_TAIL_NIGHT = 0xFFFF453A;
    /** 车厢内壁（背向观察者的车壳面）的颜色。 */
    public static final int C_INTERIOR = 0xFF0D0F12;

    /** 车身俯视轮廓最长对角线（约 4.81）：纵向展开的上限，竖向留量按它算，一点不浪费。 */
    private static final float DIAG = 4.83f;
    /**
     * 横向取景留量（米）：视图宽的 94% 对应这么长。不取刚好够用的 DIAG，是为了让出厂角度下的车
     * 和原来那张俯视图差不多大（占视图宽的一半出头）；转到最宽（对角线正对人）时占八成出头。
     */
    private static final float VIEW = 5.5f;

    /* ================= 网格 ================= */

    private static final List<float[]> VS = new ArrayList<float[]>();
    private static final List<int[]> FS = new ArrayList<int[]>();
    private static final List<Byte> MS = new ArrayList<Byte>();
    private static final List<Byte> RS = new ArrayList<Byte>();
    private static final List<Byte> LS = new ArrayList<Byte>();
    private static final List<Integer> HS = new ArrayList<Integer>();   // 贴在哪个面上（-1 = 不是）

    private static final float[][] VT;      // 顶点 {x, y, z}
    private static final int[][] FACE;      // 每个面的顶点下标
    private static final byte[] MAT, LAY;
    private static final int[] HOST;
    private static final float[] NX, NY, NZ, CX, CY, CZ, TONE;
    /** 排序用的点：一般是面心；一个轮子上的那几片统一用轮心。 */
    private static final float[] SX, SY, SZ;
    private static final int V, F;

    static {
        build();
        VT = VS.toArray(new float[0][]);
        FACE = FS.toArray(new int[0][]);
        V = VT.length;
        F = FACE.length;
        MAT = new byte[F];
        LAY = new byte[F];
        HOST = new int[F];
        for (int i = 0; i < F; i++) {
            MAT[i] = MS.get(i);
            LAY[i] = LS.get(i);
            HOST[i] = HS.get(i);
        }

        /* 每个面预先算好朝外的单位法线、面心、明暗档。法线用 Newell 法（对任意平面多边形都稳），
         * 朝向按"面心离开参考点"定，所以构造时不用操心顶点是顺时针还是逆时针。 */
        NX = new float[F];
        NY = new float[F];
        NZ = new float[F];
        CX = new float[F];
        CY = new float[F];
        CZ = new float[F];
        TONE = new float[F];
        SX = new float[F];
        SY = new float[F];
        SZ = new float[F];
        for (int i = 0; i < F; i++) {
            int[] f = FACE[i];
            float nx = 0, ny = 0, nz = 0, cx = 0, cy = 0, cz = 0;
            for (int k = 0; k < f.length; k++) {
                float[] a = VT[f[k]];
                float[] b = VT[f[(k + 1) % f.length]];
                nx += (a[1] - b[1]) * (a[2] + b[2]);
                ny += (a[2] - b[2]) * (a[0] + b[0]);
                nz += (a[0] - b[0]) * (a[1] + b[1]);
                cx += a[0];
                cy += a[1];
                cz += a[2];
            }
            cx /= f.length;
            cy /= f.length;
            cz /= f.length;
            float[] r = REF_PTS[RS.get(i)];
            if (nx * (cx - r[0]) + ny * (cy - r[1]) + nz * (cz - r[2]) < 0f) {
                nx = -nx;
                ny = -ny;
                nz = -nz;
            }
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            NX[i] = nx / len;
            NY[i] = ny / len;
            NZ[i] = nz / len;
            CX[i] = cx;
            CY[i] = cy;
            CZ[i] = cz;
            /* 一个轮子上的胎面、胎侧、轮毂、轮心是叠在 z 轴上的，面心各不相同，按面心排会把轮毂排到胎侧
             * 前面去。改成整只轮子用轮心这一个点排，轮子内部谁先谁后由构造顺序定（排序是稳定的）。 */
            SX[i] = LAY[i] == L_WHEEL ? r[0] : cx;
            SY[i] = LAY[i] == L_WHEEL ? r[1] : cy;
            SZ[i] = LAY[i] == L_WHEEL ? r[2] : cz;
            /* 明暗跟着车身走（不跟视线走）：车顶最亮、前后脸次之、两个侧面最深，
             * 转车时每个面的色调保持不变，像一张干净的插画。 */
            TONE[i] = 0.60f + 0.22f * Math.abs(NX[i]) + 0.38f * Math.max(0f, NY[i])
                    + 0.08f * Math.abs(NZ[i]);
        }
    }

    private static int v(float x, float y, float z) {
        VS.add(new float[]{x, y, z});
        return VS.size() - 1;
    }

    /** pts 是平铺的 x,y,z 三元组。 */
    private static int face(int mat, int ref, int layer, float... pts) {
        int[] idx = new int[pts.length / 3];
        for (int i = 0; i < idx.length; i++) idx[i] = v(pts[i * 3], pts[i * 3 + 1], pts[i * 3 + 2]);
        FS.add(idx);
        MS.add((byte) mat);
        RS.add((byte) ref);
        LS.add((byte) layer);
        HS.add(-1);
        return FS.size() - 1;
    }

    /** 贴在车壳某个面外侧的小件（灯、中网）：画的时候紧跟在宿主面之后。 */
    private static void trim(int host, int mat, float... pts) {
        face(mat, R_CAR, L_SHELL, pts);
        HS.set(FS.size() - 1, host);
    }

    private static void build() {
        /* 车壳：俯视轮廓的 8 条边各立一个面（两条长边带轮拱开口）。
         * 下标 0 是车尾那块、4 是车头那块，灯和牌都贴在它们上面。 */
        int rearFace = -1, frontFace = -1;
        for (int e = 0; e < PLAN.length; e++) {
            if (e == 2) {
                side(1f);
            } else if (e == 6) {
                side(-1f);
            } else {
                float[] a = PLAN[e], b = PLAN[(e + 1) % PLAN.length];
                int f = face(BODY, R_CAR, L_SHELL,
                        a[0], Y0, a[1], b[0], Y0, b[1], b[0], Y1, b[1], a[0], Y1, a[1]);
                if (e == 0) rearFace = f;
                if (e == 4) frontFace = f;
            }
        }

        /* 驾驶舱：底边落在腰线上、比车身窄一点（留出肩部），顶边落在车顶沿上、再窄一点 */
        float cb = 0.84f, cr = 0.70f;          // 底部 / 车顶半宽
        float bx0 = -2.06f, bx1 = 0.92f;       // 底部后沿 / 前沿
        float rx0 = -1.90f, rx1 = 0.22f;       // 车顶后沿 / 前沿

        /* 腰线这一层的车身顶面拆成四块画：机舱盖、后备厢盖、两条肩部。整块只算一个面心的话它排在哪儿
         * 都不对 —— 从车头看，这个面心比驾驶舱靠前，会把车顶盖掉。驾驶舱正底下那一片从任何角度都看不见，不画。 */
        float hw = PLAN[2][1];
        face(BODY, R_CAR, L_SHELL, bx1, Y1, -hw, PLAN[3][0], Y1, -hw, PLAN[4][0], Y1, PLAN[5][1],
                PLAN[4][0], Y1, PLAN[4][1], PLAN[3][0], Y1, hw, bx1, Y1, hw);
        face(BODY, R_CAR, L_SHELL, PLAN[0][0], Y1, PLAN[0][1], bx0, Y1, -hw, bx0, Y1, hw,
                PLAN[0][0], Y1, PLAN[1][1]);
        for (float s : new float[]{-1f, 1f}) {
            face(BODY, R_CAR, L_SHELL, bx0, Y1, s * cb, bx1, Y1, s * cb, bx1, Y1, s * hw, bx0, Y1, s * hw);
        }

        face(BODY, R_CAR, L_TOP, rx0, Y2, -cr, rx1, Y2, -cr, rx1, Y2, cr, rx0, Y2, cr);
        face(GLASS, R_CAR, L_TOP, bx1, Y1, -cb, bx1, Y1, cb, rx1, Y2, cr, rx1, Y2, -cr);
        face(GLASS, R_CAR, L_TOP, bx0, Y1, -cb, bx0, Y1, cb, rx0, Y2, cr, rx0, Y2, -cr);
        for (float s : new float[]{-1f, 1f}) {
            byte side = s < 0 ? L_CABIN_N : L_CABIN_P;
            float zb = s * cb, zr = s * cr;
            /* 侧面三块：前门玻璃、B 柱、后门玻璃 */
            face(GLASS, R_CAR, side, -0.50f, Y1, zb, bx1, Y1, zb, rx1, Y2, zr, -0.56f, Y2, zr);
            face(BODY, R_CAR, side, -0.62f, Y1, zb, -0.50f, Y1, zb, -0.56f, Y2, zr, -0.66f, Y2, zr);
            face(GLASS, R_CAR, side, bx0, Y1, zb, -0.62f, Y1, zb, -0.66f, Y2, zr, rx0, Y2, zr);
        }

        /* 后视镜：A 柱脚外侧的小方盒，挂在车壳外面 */
        for (float s : new float[]{-1f, 1f}) {
            byte ref = s < 0 ? R_MIRROR_N : R_MIRROR_P;
            byte lay = s < 0 ? L_MIRROR_N : L_MIRROR_P;
            float zi = s * 0.92f, zo = s * 1.12f, ya = Y1 + 0.06f, yb = Y1 + 0.20f, xa = 0.60f, xb = 0.86f;
            face(BODY, ref, lay, xa, ya, zo, xa, yb, zo, xb, yb, zo, xb, ya, zo);   // 外侧
            face(BODY, ref, lay, xb, ya, zo, xb, yb, zo, xb, yb, zi, xb, ya, zi);   // 前面
            face(BODY, ref, lay, xa, ya, zi, xa, yb, zi, xa, yb, zo, xa, ya, zo);   // 后面
            face(BODY, ref, lay, xa, yb, zo, xa, yb, zi, xb, yb, zi, xb, yb, zo);   // 顶
            face(BODY, ref, lay, xa, ya, zi, xa, ya, zo, xb, ya, zo, xb, ya, zi);   // 底
            face(BODY, ref, lay, xa, ya, zi, xb, ya, zi, xb, yb, zi, xa, yb, zi);   // 内侧
        }

        /* 前脸与尾部的小件：贴在那块面外侧一点点。按面心排对它们不准 —— 远侧那盏灯的面心
         * 可以比整块尾门还靠后，所以让它们紧跟在宿主面之后画。 */
        float fx = PLAN[4][0] + 0.006f, rx = PLAN[0][0] - 0.006f;
        float p0 = 0.56f, p1 = p0 + PLATE_H, ph = PLATE_W / 2;
        for (float s : new float[]{-1f, 1f}) {
            trim(frontFace, HEAD, fx, 0.92f, s * 0.38f, fx, 0.92f, s * 0.66f,
                    fx, 1.08f, s * 0.66f, fx, 1.08f, s * 0.38f);
            trim(rearFace, TAIL, rx, 0.90f, s * 0.40f, rx, 0.90f, s * 0.68f,
                    rx, 1.08f, s * 0.68f, rx, 1.08f, s * 0.40f);
        }
        trim(frontFace, DARK, fx, 0.92f, -0.30f, fx, 0.92f, 0.30f, fx, 1.08f, 0.30f, fx, 1.08f, -0.30f);
        /* 车牌的四个角按"正对着它看时的 左上 / 右上 / 右下 / 左下"给，贴上去的字才不会镜像 */
        face(PLATE_F, R_CAR, L_SHELL, fx, p1, ph, fx, p1, -ph, fx, p0, -ph, fx, p0, ph);
        face(PLATE_R, R_CAR, L_SHELL, rx, p1, -ph, rx, p1, ph, rx, p0, ph, rx, p0, -ph);

        /* 四个轮子：12 段胎面 + 胎侧 + 轮毂 + 轮心。从轮胎和轮拱边之间的缝里看进去，落在车厢内壁上（黑的）。 */
        for (float ax : new float[]{-AXLE, AXLE}) {
            for (float s : new float[]{-1f, 1f}) {
                byte ref = (byte) ((ax < 0 ? 1 : 3) + (s < 0 ? 0 : 1));
                float zi = s * TYRE_IN, zo = s * TYRE_OUT;
                for (int i = 0; i < 12; i++) {
                    double ta = 2 * Math.PI * i / 12, tb = 2 * Math.PI * (i + 1) / 12;
                    float axa = ax + WHEEL_R * (float) Math.cos(ta), aya = WHEEL_R + WHEEL_R * (float) Math.sin(ta);
                    float axb = ax + WHEEL_R * (float) Math.cos(tb), ayb = WHEEL_R + WHEEL_R * (float) Math.sin(tb);
                    face(TIRE, ref, L_WHEEL, axa, aya, zi, axb, ayb, zi, axb, ayb, zo, axa, aya, zo);
                }
                cap(ax, zo, WHEEL_R, TIRE, ref);
                cap(ax, zo + s * 0.006f, 0.25f, HUB, ref);
                cap(ax, zo + s * 0.012f, 0.08f, DARK, ref);
            }
        }
    }

    /** 带前后两个轮拱开口的侧面：沿下沿从车尾走到车头（右侧反过来），绕过两个拱，再沿上沿走回来。 */
    private static void side(float s) {
        boolean fwd = s < 0;
        float z = s * PLAN[2][1];
        float x0 = fwd ? PLAN[7][0] : PLAN[3][0], x1 = fwd ? PLAN[3][0] : PLAN[7][0];
        float d = (float) Math.sqrt(ARCH_R * ARCH_R - (Y0 - WHEEL_R) * (Y0 - WHEEL_R));
        float a = (float) Math.atan2(Y0 - WHEEL_R, d);
        float[] pts = new float[3 * (4 + 2 * 9)];
        int n = 0;
        pts[n++] = x0;
        pts[n++] = Y0;
        pts[n++] = z;
        float[] axles = fwd ? new float[]{-AXLE, AXLE} : new float[]{AXLE, -AXLE};
        for (float ax : axles) {
            for (int k = 0; k <= 8; k++) {
                float t = fwd ? (float) Math.PI - a - ((float) Math.PI - 2 * a) * k / 8
                        : a + ((float) Math.PI - 2 * a) * k / 8;
                pts[n++] = ax + ARCH_R * (float) Math.cos(t);
                pts[n++] = WHEEL_R + ARCH_R * (float) Math.sin(t);
                pts[n++] = z;
            }
        }
        pts[n++] = x1;
        pts[n++] = Y0;
        pts[n++] = z;
        pts[n++] = x1;
        pts[n++] = Y1;
        pts[n++] = z;
        pts[n++] = x0;
        pts[n++] = Y1;
        pts[n++] = z;
        face(BODY, R_CAR, L_SHELL, pts);
    }

    /** 轮心在 (cx, WHEEL_R)、半径 r、法向 z 轴的 12 边形。 */
    private static void cap(float cx, float z, float r, int mat, int ref) {
        float[] pts = new float[12 * 3];
        for (int i = 0; i < 12; i++) {
            double t = 2 * Math.PI * i / 12;
            pts[i * 3] = cx + r * (float) Math.cos(t);
            pts[i * 3 + 1] = WHEEL_R + r * (float) Math.sin(t);
            pts[i * 3 + 2] = z;
        }
        face(mat, ref, L_WHEEL, pts);
    }

    /* ================= 车底阴影贴图：车身俯视轮廓里的软边黑影，跟着车转 ================= */

    /**
     * 只画轮廓里面的。俯角不低于 {@link #PITCH_MIN} 时，轮廓以外的地面都在侧裙 / 保险杠的遮挡线
     * 以下、也就是视图底边以下，看得见的"车底"全在轮廓里面。
     * 边上淡到透明，视图底边那儿就不会被切出一道硬边。
     * SHADOW_RAMP = 离轮廓边多远淡到透明；SHADOW_PX = 分辨率（像素每米，行对应 z、列对应 x）。
     */
    private static final float SHADOW_RAMP = 0.30f;
    private static final int SHADOW_PX = 24, SHADOW_ALPHA = 0x98;
    /** 贴图盖住的地面的半长半宽 = 车身的长宽。 */
    private static final float SHADOW_HX = 2.30f, SHADOW_HZ = 0.95f;
    private static final int SHADOW_W = (int) Math.ceil(SHADOW_HX * 2 * SHADOW_PX),
            SHADOW_H = (int) Math.ceil(SHADOW_HZ * 2 * SHADOW_PX);
    private static final int[] SHADOW = new int[SHADOW_W * SHADOW_H];
    /** 轮廓每条边朝外的单位法线 {nx, nz}，算像素离轮廓多远用。 */
    private static final float[][] PLAN_N = new float[PLAN.length][2];

    static {
        for (int e = 0; e < PLAN.length; e++) {
            float[] a = PLAN[e], b = PLAN[(e + 1) % PLAN.length];
            float dx = b[0] - a[0], dz = b[1] - a[1], len = (float) Math.sqrt(dx * dx + dz * dz);
            float nx = -dz / len, nz = dx / len;                      // 轮廓是顺时针的，这就是朝外的那侧
            if (nx * (a[0] + b[0]) + nz * (a[1] + b[1]) < 0f) {        // 保险：车心在轮廓里面
                nx = -nx;
                nz = -nz;
            }
            PLAN_N[e][0] = nx;
            PLAN_N[e][1] = nz;
        }
        for (int j = 0; j < SHADOW_H; j++) {
            for (int i = 0; i < SHADOW_W; i++) {
                float x = (i + 0.5f) / SHADOW_PX - SHADOW_HX, z = (j + 0.5f) / SHADOW_PX - SHADOW_HZ;
                /* 凸多边形的有符号距离 = 各边"到边的带符号距离"里的最大值（外面为正） */
                float dist = -Float.MAX_VALUE;
                for (int e = 0; e < PLAN.length; e++) {
                    float dd = PLAN_N[e][0] * (x - PLAN[e][0]) + PLAN_N[e][1] * (z - PLAN[e][1]);
                    if (dd > dist) dist = dd;
                }
                float t = -dist / SHADOW_RAMP;
                t = t < 0f ? 0f : t > 1f ? 1f : t * t * (3f - 2f * t);
                SHADOW[j * SHADOW_W + i] = ((int) (SHADOW_ALPHA * t + 0.5f) << 24);
            }
        }
    }

    public static int shadowWidth() {
        return SHADOW_W;
    }

    public static int shadowHeight() {
        return SHADOW_H;
    }

    /** 阴影贴图的像素（ARGB，行优先，行对应 z 从小到大、列对应 x 从小到大）。只读，别改。 */
    public static int[] shadowPixels() {
        return SHADOW;
    }

    /* ================= 车牌规则（纯函数，Car3DCheck 会验） ================= */

    private static final String PROVINCES = "京津冀晋蒙辽吉黑沪苏浙皖闽赣鲁豫鄂湘粤桂琼渝川贵云藏陕甘青宁新";
    /** 牌照上不用的字母 I、O。 */
    private static final String LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    /** 给车牌键盘用：31 个省份简称、24 个可用字母。 */
    public static String provinces() {
        return PROVINCES;
    }

    public static String letters() {
        return LETTERS;
    }
    public static final int PLATE_MAX = 8;
    public static final int PLATE_BLUE = 0xFF2A5FC0, PLATE_GREEN = 0xFF2FA85A, PLATE_WHITE = 0xFFFFFFFF;
    /** 出厂车色：深蓝 —— 车图里的车就是这个颜色，选它 = 画原图、不进改色流程。 */
    public static final int DEFAULT_BODY = 0xFF293860;

    /**
     * 车漆预设：深蓝（原车色）、珍珠白、亮黑、银灰、红、棕金属漆，另可在设置里自定义任意颜色。
     * 第一个必须等于 assets/car360/config/frames.json 的 paint（原车色）：tools/car360_assets.py scan 会报出原图车色，换素材时两处一起改。
     */
    public static final int[] PAINTS = {0xFF293860, 0xFFE9E7E0, 0xFF17191D, 0xFFAEB7C0, 0xFFA92327, 0xFF704930};
    public static final String[] PAINT_NAMES = {"深蓝", "珍珠白", "亮黑", "银灰", "红", "棕金属漆"};

    /** "#rrggbb"（小写）——看车页那边（Car360Web 里的 JS）只认这个写法。 */
    public static String hex(int argb) {
        return String.format("#%06x", argb & 0xFFFFFF);
    }

    /** "#rrggbb" / "rrggbb" 转成 ARGB；不是这六位十六进制就返回 def。 */
    public static int parseHex(String s, int def) {
        if (s == null) return def;
        if (s.length() == 7 && s.charAt(0) == '#') s = s.substring(1);
        if (s.length() != 6) return def;
        for (int i = 0; i < 6; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) return def;
        }
        return 0xFF000000 | Integer.parseInt(s, 16);
    }

    /* ================= 和看车页（assets/car360）之间的约定：Car360Web 调，Car3DCheck 验 ================= */

    /**
     * 看车页的启动参数（URL hash）。Car360Web 把它挂在地址上带进去，页面里的 storage.js 拆开：
     * c=车漆  p=车牌文字  pb / pf=牌面底色 / 文字色  n=1 夜间
     * f / z / x / y=停在第几帧（0 起）、缩放倍率、帧图拖到了哪儿（像素）
     * q=1 加载期间不画进度（车位上垫着上次的快照，见 Car3DHost）。
     * 牌面颜色传空串、hasView 为假 = 出厂值，这一项就不带，页面用自己的默认值。
     */
    public static String startHash(int body, String plate, String plateBg, String plateFg, boolean night,
                                   boolean hasView, float frame, float zoom, float panX, float panY, boolean quiet) {
        StringBuilder h = new StringBuilder("#c=").append(hex(body).substring(1)).append("&p=").append(encode(plate));
        if (plateBg.length() > 0) h.append("&pb=").append(plateBg.substring(1));
        if (plateFg.length() > 0) h.append("&pf=").append(plateFg.substring(1));
        if (night) h.append("&n=1");
        if (hasView) h.append("&f=").append(frame).append("&z=").append(zoom).append("&x=").append(panX).append("&y=").append(panY);
        if (quiet) h.append("&q=1");
        return h.toString();
    }

    /**
     * 上次的快照和现在存的视角是不是同一回事（Car3DHost 拿它决定要不要把快照垫在车位上）：
     * 两边都是 { 帧号, 缩放, 横向偏移, 纵向偏移 }。snap 是页面报的（double：缩放四位小数、偏移两位小数），
     * now 是 Prefs 里存下来的同一份（float），不能直接比相等，留一点容差。缺字段（NaN）永远对不上。
     */
    public static boolean sameView(double[] snap, float[] now) {
        return Math.abs(snap[0] - now[0]) <= 0.01 && Math.abs(snap[1] - now[1]) <= 0.001
                && Math.abs(snap[2] - now[2]) <= 0.011 && Math.abs(snap[3] - now[3]) <= 0.011;
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return "";               // 不会发生：UTF-8 是 Java 平台必备的字符集
        }
    }

    /**
     * 转成 JS 字符串字面量（也是合法的 JSON 字符串）。非 ASCII 一律写成 {@code \\uXXXX}：
     * Android 4.4 的 org.json 没有 JSONArray.quote，javascript: 地址里也不认裸中文。
     */
    public static String jsQuote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                b.append('\\').append(c);
            } else if (c < 0x20 || c > 0x7e) {
                b.append(String.format("\\u%04x", (int) c));
            } else {
                b.append(c);
            }
        }
        return b.append('"').toString();
    }

    /** 看车页 index.html 里启动参数的占位：head 里那一行的原文，一个字符都不能差（见 {@link #injectStart}）。 */
    public static final String START_MARK = "window.__CAR360_START__=\"\"";

    /**
     * 把启动参数装进看车页的 HTML：占位 {@link #START_MARK} 换成 {@code window.__CAR360_START__="#c=…"}。
     * 按占位的原文找位置，不按标签名找：标签名在文件开头的注释里也会出现，按它找会把脚本插进注释里，
     * 整行等于没写（v1.0.4 真机上保存的车牌 / 车色 / 视角因此没恢复过一次）。
     *
     * @param hash 启动参数，{@link #startHash} 的结果
     * @return 装好的 HTML；页面里找不到占位返回 null，调用方当看车页不可用
     */
    public static String injectStart(String html, String hash) {
        if (html == null) return null;
        int at = html.indexOf(START_MARK);
        if (at < 0) return null;
        return html.substring(0, at) + "window.__CAR360_START__=" + jsQuote(hash) + html.substring(at + START_MARK.length());
    }

    /** 车牌还是空的：键盘先选省份。 */
    public static boolean pickingProvince(String plate) {
        return plate == null || plate.length() == 0;
    }

    /** 按一个键。不合规返回 null，由调用方决定提示什么：第 1 位省份，第 2 位字母，之后字母或数字。 */
    public static String append(String plate, String key) {
        int len = plate.length();
        if (len >= PLATE_MAX || key == null || key.length() != 1) return null;
        char c = key.charAt(0);
        boolean ok = len == 0 ? PROVINCES.indexOf(c) >= 0
                : LETTERS.indexOf(c) >= 0 || (len >= 2 && c >= '0' && c <= '9');
        return ok ? plate + key : null;
    }

    public static String deleteLast(String plate) {
        return plate.length() <= 1 ? "" : plate.substring(0, plate.length() - 1);
    }

    /** 满 8 位按新能源画绿牌。 */
    public static boolean isNewEnergy(String plate) {
        return plate.length() >= PLATE_MAX;
    }

    /** 显示用：地区代码后面加间隔点，如 京A·12345。 */
    public static String display(String plate) {
        return plate.length() <= 2 ? plate : plate.substring(0, 2) + "·" + plate.substring(2);
    }

    public static float clampPitch(float pitch) {
        return pitch < PITCH_MIN ? PITCH_MIN : pitch > PITCH_MAX ? PITCH_MAX : pitch;
    }

    /* ================= 投影 ================= */

    /** 全部顶点的屏幕坐标和视线深度（越小越近），配 {@link #face} 给的下标取点。 */
    public final float[] px = new float[V], py = new float[V], pd = new float[V];
    /**
     * 这一帧要画的面：order[0..n) 是面下标，先画的在前，colors 是对应的填充色。不含阴影和车牌。
     * 颜色等于 {@link #C_INTERIOR} 的那些是车厢内壁。
     */
    public final int[] order = new int[F], colors = new int[F];
    public int n;
    /** 朝向观察者的那块车牌的面下标，没有则为 -1。 */
    public int plateR = -1, plateF = -1;
    /** 车身的屏幕包围盒，以及缩放（像素每米）。 */
    public float left, top, right, bottom, scale;
    /**
     * 把阴影贴图的像素坐标搬到屏幕上的仿射变换，按 android.graphics.Matrix.setValues 的顺序
     * （[a, c, tx, b, d, ty]，即 x' = a·x + b·y + tx，y' = c·x + d·y + ty）。
     * 贴图在"地面"上：先跟着 yaw 转，再按 sin 俯角压扁，最后缩放平移到车轮落地的位置。
     */
    public final float[] shadow = new float[6];

    private float ca, sa, cb, sb, ox, oy;
    private final int[] bucket = new int[F];
    private final float[] keys = new float[F];

    /**
     * 算一帧。w / h 是视图大小，body 是车身色（ARGB），night 为真时整体压暗、车灯点亮。
     * 调用完先按 {@link #shadow} 贴车底阴影，再按 order[0..n) 取面画多边形，最后贴车牌（plateR / plateF）。
     */
    public void render(float yawDeg, float pitchDeg, float w, float h, int body, boolean night) {
        float yaw = (float) Math.toRadians(yawDeg);
        float pitch = (float) Math.toRadians(clampPitch(pitchDeg));
        ca = (float) Math.cos(yaw);
        sa = (float) Math.sin(yaw);
        cb = (float) Math.cos(pitch);
        sb = (float) Math.sin(pitch);

        /* 模型 → 视线：先绕竖轴转 yaw，再按俯角抬头。视线坐标系里横轴 = 模型 z，纵轴向上，深度越远越大。 */
        float vmin = Float.MAX_VALUE;
        for (int i = 0; i < V; i++) {
            float[] p = VT[i];
            float vy = p[1] * cb + (p[0] * ca + p[2] * sa) * sb;
            if (vy < vmin) vmin = vy;
        }
        /* 横向按取景留量；纵向随俯角变 —— 越接近俯视，车在屏上拉得越长，按比例缩一点才不出框。
         * 主页卡片那块空档接近正方形，横向先到头，缩放就不随俯角变（转车时车不会忽大忽小）。 */
        scale = Math.min(w * 0.94f / VIEW, h * 0.96f / (DIAG * sb + Y2 * cb));
        ox = w / 2f;
        oy = h * 0.98f + vmin * scale;       // 最低点贴视图底缘
        left = Float.MAX_VALUE;
        top = Float.MAX_VALUE;
        right = -Float.MAX_VALUE;
        bottom = -Float.MAX_VALUE;
        for (int i = 0; i < V; i++) {
            float[] p = VT[i];
            float x1 = p[0] * ca + p[2] * sa;
            px[i] = ox + (p[2] * ca - p[0] * sa) * scale;
            py[i] = oy - (p[1] * cb + x1 * sb) * scale;
            pd[i] = x1 * cb - p[1] * sb;
            if (px[i] < left) left = px[i];
            if (px[i] > right) right = px[i];
            if (py[i] < top) top = py[i];
            if (py[i] > bottom) bottom = py[i];
        }
        /* 阴影贴图：像素 (i, j) → 地面 (x, z) = ((i − HX·PX) / PX, (j − HZ·PX) / PX) → 屏幕 */
        float k = scale / SHADOW_PX;
        float a = -sa * k, b = ca * k, c = -ca * sb * k, d = -sa * sb * k;
        shadow[0] = a;
        shadow[1] = c;
        shadow[2] = ox - SHADOW_HX * SHADOW_PX * a - SHADOW_HZ * SHADOW_PX * b;
        shadow[3] = b;
        shadow[4] = d;
        shadow[5] = oy - SHADOW_HX * SHADOW_PX * c - SHADOW_HZ * SHADOW_PX * d;

        /* 收集要画的面，按「段 × 100 + 深度」从大到小排成 order[0..n)。观察者在哪一侧看 sin(yaw) 的符号
         * （yaw=90° 时车左脸，也就是 z 负侧朝向观察者）。 */
        plateR = -1;
        plateF = -1;
        int nb = 0;
        for (int i = 0; i < F; i++) {
            /* 法线的视线深度分量 ≥ 0 = 背向观察者 */
            float facing = (NX[i] * ca + NZ[i] * sa) * cb - NY[i] * sb;
            int m = MAT[i];
            if (m == PLATE_R || m == PLATE_F) {
                /* 车侧过来时牌面在屏上只剩一条线，离正对不到 3° 就不贴了 */
                if (facing < -0.05f) {
                    if (m == PLATE_R) plateR = i;
                    else plateF = i;
                }
                continue;
            }
            byte lay = LAY[i];
            int host = HOST[i];
            if (facing >= 0f) {
                /* 背面 = 车厢内壁，画成近黑。车轮和后视镜是凸的，背面永远被自己挡着；灯在中网里侧，看不见。 */
                if (lay == L_WHEEL || lay == L_MIRROR_N || lay == L_MIRROR_P || host >= 0) continue;
                colors[i] = C_INTERIOR;
                keys[nb] = (lay == L_SHELL ? 2400f : lay == L_TOP ? 1500f : 1000f) + depth(i);
            } else {
                colors[i] = shade(i, body, night);
                keys[nb] = host >= 0 ? 1600f + depth(host) - 0.01f : rank(lay, sa) * 100f + depth(i);
            }
            bucket[nb++] = i;
        }
        farToNear(bucket, keys, nb);
        n = nb;
        System.arraycopy(bucket, 0, order, 0, nb);
    }

    /**
     * 朝向观察者的面归哪一段（数大的先画）：
     * <ol>
     *   <li>20 车轮 —— 嵌在车身上，垫在车身下面；</li>
     *   <li>16 车身 —— 接近凸多面体，按面心排就够；</li>
     *   <li>14 另一侧的驾驶舱侧面 —— 只在车头车尾方向上露出一条斜面，比车身高，压在肩部上面；</li>
     *   <li>12 另一侧的后视镜 —— 比那一侧的玻璃靠外，却会被车顶、风挡和这一侧的玻璃挡住；</li>
     *   <li>10 另一侧玻璃的内侧 —— 玻璃往里斜，从这一侧斜着看，它的内侧悬在肩部上方；</li>
     *   <li>9 车顶、前后风挡 —— 比那一侧玻璃的内侧高，同一条视线上高的在前面；</li>
     *   <li>8 这一侧的驾驶舱侧面；</li>
     *   <li>4 这一侧的后视镜 —— 挂在车壳外面，比哪块车壳都靠前。</li>
     * </ol>
     * 观察者在哪一侧看 sin(yaw) 的符号（yaw = 90° 时车左脸，也就是 z 负侧朝向观察者）。
     * 背面（黑的内壁）跟在各自那一类旁边：车身的垫在最底下（2400），风挡的内侧在另一侧玻璃之前（1500），
     * 驾驶舱侧面的内侧在这一侧玻璃之前（1000）。
     */
    private static int rank(byte lay, float sa) {
        if (lay == L_WHEEL) return 20;
        boolean minus = lay == L_CABIN_N || lay == L_MIRROR_N;
        boolean mine = minus ? sa >= 0f : sa < 0f;
        if (lay == L_MIRROR_N || lay == L_MIRROR_P) return mine ? 4 : 12;
        if (lay == L_TOP) return 9;
        return lay == L_SHELL ? 16 : mine ? 8 : 14;
    }

    /** 这一帧排序用的那个点的视线深度。 */
    private float depth(int i) {
        return (SX[i] * ca + SZ[i] * sa) * cb - SY[i] * sb;
    }

    /** 插入排序，键从大到小（远的先画），键相等的保持原来的先后。面只有一百来个，拖动时每帧排一次足够快。 */
    private static void farToNear(int[] idx, float[] key, int count) {
        for (int i = 1; i < count; i++) {
            int a = idx[i];
            float d = key[i];
            int j = i - 1;
            while (j >= 0 && key[j] < d) {
                idx[j + 1] = idx[j];
                key[j + 1] = key[j];
                j--;
            }
            idx[j + 1] = a;
            key[j + 1] = d;
        }
    }

    private static int shade(int i, int body, boolean night) {
        int m = MAT[i];
        int base;
        boolean lit = false;
        if (m == BODY) {
            base = body;
        } else if (m == HEAD) {
            base = night ? C_HEAD_NIGHT : C_HEAD_DAY;
            lit = night;
        } else if (m == TAIL) {
            base = night ? C_TAIL_NIGHT : C_TAIL_DAY;
            lit = night;
        } else {
            base = C_FIXED[m];
        }
        float k = night && !lit ? TONE[i] * 0.60f : TONE[i];
        return 0xFF000000 | (unit(base, 16, k) << 16) | (unit(base, 8, k) << 8) | unit(base, 0, k);
    }

    private static int unit(int color, int shift, float k) {
        int v = (int) (((color >> shift) & 255) * k + 0.5f);
        return v > 255 ? 255 : v;
    }

    /* ================= 给绘制方（Car3DView / Car3DCheck）的只读入口 ================= */

    /** 第 face 个面的顶点下标，配着 {@link #px} / {@link #py} 取屏幕坐标。 */
    public static int[] face(int face) {
        return FACE[face];
    }

    /** 第 i 个顶点的模型坐标 {x, y, z}。 */
    public static float[] vertex(int i) {
        return VT[i];
    }

    public static int faceCount() {
        return F;
    }

    public static int vertexCount() {
        return V;
    }

    /** 第 face 个面朝外的单位法线 {x, y, z}（模型坐标）。 */
    public static float[] normal(int face) {
        return new float[]{NX[face], NY[face], NZ[face]};
    }
}
