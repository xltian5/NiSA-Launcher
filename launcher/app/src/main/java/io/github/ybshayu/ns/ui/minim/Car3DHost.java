package io.github.ybshayu.ns.ui.minim;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import io.github.ybshayu.ns.data.Prefs;
import io.github.ybshayu.ns.ui.Ui;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * 极简导航卡上的车模位（原来放俯视图、后来放低模的那块弹性空档）。
 *
 * <p>三层，从下往上：
 * <ul>
 *   <li>低模 {@link Car3DView}：只在看车页起不来（ROM 缺 WebView 包、素材缺失）的时候出来。加载期间不垫它 ——
 *       先出一辆低模、几秒后跳成真车，像是出了错；</li>
 *   <li>上次的快照 {@link Shot}：看车页冷启动要好几秒，这期间车位上垫着上次离开时页面留下的那一张（设置、视角、
 *       车位大小都对得上才垫）。第一次装上、还没有快照时车位空着，只留页面上那行加载进度；</li>
 *   <li>36 帧看车 {@link Car360Web}（透明 WebView + Canvas）。页面报「就绪」之后画的头一帧和快照一模一样，
 *       过一小会儿才把快照撤掉，换的过程中看不出变化。</li>
 * </ul>
 *
 * <p>快照从哪来：页面就绪之后、以及每次 Activity 进后台之前（{@link Car360Web#pauseAll}），叫页面把现在的样子
 * 交过来（{@link #onShot}）存进 files/。它和 Prefs 里存的视角是一回事的两个样子：Prefs 管页面怎么起，快照管页面起来之前显示什么。
 *
 * <p>设置页「车模」浮层里的大预览也是本视图，那里的车是借来的：打开浮层时把主页卡片那块已经加载好的
 * 看车页拿过来显示（{@link #adoptFrom} → {@link #lend}），关掉时还回去（{@link #takeBack}）——
 * 同一辆车自始至终只有一块页面，浮层一打开就是真车，不用再加载一遍 36 帧（车机上要好几秒）。
 * 主页的页面没就绪 / 不可用时，浮层自己加载（期间只有页面上那行加载进度）。
 *
 * <p>看车页第一次跟着卡片显示出来时才建（{@link #ensureWeb}，由 {@link #show} 和挂上窗口触发）：
 * 用户要是从不进极简页，就不用为一个看不见的车模占内存。昼夜切换时 MinimHome 会重建三张卡，
 * 但把本视图整个搬到新卡上（{@link #setCard}），WebView 不重建，帧图不用重新加载。
 *
 * <p>车漆、车牌、昼夜的变化都从 {@link Prefs} 来：本视图挂着设置变化监听，设置页的编辑浮层
 * 只管写 Prefs，这里和浮层里的预览各自跟着变，不用一层层往下传。
 *
 * <p>左下角两枚小芯片：「复位」把角度和缩放一起放回出厂值，「车色」打开设置里的车模编辑浮层（车漆、车牌）。
 */
public class Car3DHost extends FrameLayout {

    private static final String TAG = "Car3D";

    public interface Listener {
        /** 点了「车色」芯片：打开车模编辑浮层。 */
        void onOpenCarEditor();
    }

    private final Prefs prefs;
    /** 按在车模上轻点 / 长按时要转给它的卡片；设置页的大预览没有。快照的回调在 WebView 的线程上，别读到换到一半的值。 */
    private volatile View card;
    private Listener listener;
    private final Car3DView fallback;
    /** 上次留下的快照（见类注释）：看车页加载期间垫在车位上，低模之上、看车页之下。 */
    private final ImageView shot;
    /** 垫着的那张快照里车的包围盒（占车位宽高的比例）：加载期间按没按到车先按它算。 */
    private float[] shotBox;
    /** 车位排过一次版了（上次的快照能不能用，要等车位的大小定了才知道）。 */
    private boolean laid;
    /** 快照存在这里（files/car360-shot.*）。 */
    private final File dir;
    /** 页面就绪一会儿之后留一张快照（下次启动垫车位用）。 */
    private final Runnable snap = new Runnable() {
        public void run() {
            if (web != null && ready) web.shot();
        }
    };
    /** 页面自己画出来了之后把垫着的快照撤掉（缓一会儿撤：等它的头一帧真上了屏，中间不露空）。 */
    private final Runnable hideShot = new Runnable() {
        public void run() {
            dropShot();
        }
    };
    private final LinearLayout chips;
    /** 看车页起不来时在车位上写明原因（点一下重试）；正常不显示。 */
    private final TextView why;
    private Car360Web web;
    /** 手里这块看车页报过就绪（借来的一接手就算）。 */
    private boolean ready;
    /** 借给别处显示的看车页（{@link #lend}）：还回来之前这里车位空着（浮层盖在上面），也不建新的。 */
    private Car360Web lent;
    /** 手里这块看车页是从哪借来的（{@link #adoptFrom}）：自己加载的 = null。 */
    private Car3DHost lender;
    /** 不再建 WebView 了：建不起来 / 看车页报过失败 / 已经 destroy。 */
    private boolean dead;

    private final Runnable ensure = new Runnable() {
        public void run() {
            ensureWeb();
        }
    };

    private final SharedPreferences.OnSharedPreferenceChangeListener onPref =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
                    if (!prefs.isCarPref(key)) return;
                    applyPrefs();
                    ensureWeb();
                }
            };

    public Car3DHost(Context c, Prefs prefs) {
        super(c);
        this.prefs = prefs;
        dir = c.getFilesDir();
        fallback = new Car3DView(c, prefs, null);
        fallback.setVisibility(GONE);    // 低模只在看车页起不来的时候出来；加载期间垫的是上次的快照（没有就空着）
        addView(fallback, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        shot = new ImageView(c);
        shot.setScaleType(ImageView.ScaleType.FIT_XY);
        shot.setVisibility(GONE);
        addView(shot, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        chips = Ui.row(c);
        chips.addView(chip("复位", new OnClickListener() {
            public void onClick(View v) {
                if (web != null) web.resetView();
            }
        }));
        chips.addView(chip("车色", new OnClickListener() {
            public void onClick(View v) {
                if (listener != null) listener.onOpenCarEditor();
            }
        }), Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 8, 0, 0, 0));
        addView(chips, Ui.flpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START, 12, 0, 0, 8));
        chips.setVisibility(GONE);       // 看车页就绪才出来
        /* 「车色」只对主页卡片有意义（打开设置里的车模浮层）；设置页的大预览没有要打开的东西，不给这枚芯片 */
        chips.getChildAt(1).setVisibility(GONE);

        why = Ui.text(c, "", 11, 0xFFB00020, false);
        why.setMaxLines(4);
        why.setPadding(10, 6, 10, 6);
        why.setBackgroundColor(0xCCFFFFFF);
        why.setVisibility(GONE);
        why.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {      // 点一下重试：调试开关顺手关掉，WebView 重新建
                prefs.setCar3dOff(false);
                dead = false;
                why.setVisibility(GONE);
                ensureWeb();
            }
        });
        addView(why, Ui.flpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START, 8, 8, 8, 0));
    }

    /** 看车页不可用：在车位上写明原因（原样给到界面上，方便截图排查），低模顶上。上次的快照也不留了：下次启动别再拿它垫一下又跳成低模。 */
    private void showWhy(String text) {
        why.setText("看车页不可用：" + text + "\n（点这里重试）");
        why.setVisibility(VISIBLE);
        fallback.setVisibility(VISIBLE);
        dropShot();
        Shot.clear(dir);
    }

    private TextView chip(String label, OnClickListener l) {
        TextView t = Ui.text(getContext(), label, 12, MinimSkin.tx(), false);
        t.setPadding(12, 5, 12, 5);
        t.setOnClickListener(l);
        return t;
    }

    /**
     * 换宿主卡片。昼夜切换时 MinimHome 会重建三张卡（见 {@code MinimHome.rebuild}），
     * 车模位整个搬过去 —— 顺便按新的昼夜重刷芯片的配色、把夜间模式推给看车页。
     */
    void setCard(View newCard, Listener l) {
        card = newCard;
        listener = l;
        chips.getChildAt(1).setVisibility(l != null ? VISIBLE : GONE);
        int n = chips.getChildCount();
        for (int i = 0; i < n; i++) {
            TextView t = (TextView) chips.getChildAt(i);
            t.setTextColor(MinimSkin.tx());
            t.setBackground(Ui.glass(12f, MinimSkin.chipFill(false), MinimSkin.panelBrd()));
        }
        applyPrefs();
    }

    /** 按当前的 Prefs 把车漆 / 车牌 / 昼夜刷到两层车模上。 */
    private void applyPrefs() {
        int body = prefs.getCarColor();
        String plate = prefs.getCarPlate(), bg = prefs.getCarPlateBg(), fg = prefs.getCarPlateFg();
        fallback.setBody(body);
        fallback.setPlate(plate);
        fallback.setPlateColors(Car3D.parseHex(bg, 0), Car3D.parseHex(fg, 0));
        if (prefs.getCar3dOff()) {
            dropWeb();                    // 真机调试开关：关掉 36 帧看车，只看低模
            showWhy("调试开关 car3dOff 开着");
        } else if (web != null) {
            web.setColor(body);
            web.setPlate(plate, bg, fg);
            web.setNight(MinimSkin.night());
        }
    }

    /** 车位头一回跟着卡片显示出来时建看车页。建不起来（ROM 缺 WebView 包之类）就记一笔，之后只用低模。 */
    private void ensureWeb() {
        if (web != null || lent != null || dead || prefs.getCar3dOff() || !isShown()) return;
        try {
            web = new Car360Web(getContext(), prefs, card, this);
        } catch (Throwable t) {
            Log.w(TAG, "看车页建不起来，改用低模: " + t);
            dead = true;
            showWhy("建不起 WebView：" + t);
            return;
        }
        if (shot.getVisibility() == VISIBLE) web.overShot(shotBox);     // 车位上垫着快照：页面别画加载进度，车的位置先按快照算
        addView(web, indexOfChild(chips), new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    }

    void onWebReady(Car360Web w) {
        if (w != web) return;
        ready = true;
        fallback.setVisibility(GONE);
        chips.setVisibility(VISIBLE);
        why.setVisibility(GONE);
        applyPrefs();       // 页面起来了：把 Prefs 里的车漆 / 车牌 / 昼夜再推一遍，启动参数没带对也和设置一致
        if (shot.getVisibility() == VISIBLE) postDelayed(hideShot, 300);
        removeCallbacks(snap);
        postDelayed(snap, 800);          // 头一帧出来之后留一张快照：下次启动一进来就是真车
    }

    /**
     * 页面自己报了失败（帧图或清单缺失 / 损坏 / 加载超时）：这次运行里不再试，退回低模，原因写在车位上。
     * 例外是搬家之后没回应（{@link Car360Web#transplanted}）：页面早就加载好了，是搬这一下没回来，不是素材的问题 ——
     * 丢掉这块重新建，不用人点。
     */
    void onWebFail(Car360Web w, String why) {
        if (w != web) return;
        Log.w(TAG, "36 帧看车不可用，退回低模：" + why);
        dead = !w.transplanted();
        dropWeb();
        if (dead) showWhy(why);
        else {                              // 重新加载期间照旧不垫低模，只留页面上那行加载进度
            fallback.setVisibility(GONE);
            post(ensure);
        }
    }

    private void dropWeb() {
        partWeb(true);
    }

    /** 和手里的看车页分手：销毁它（失败 / 调试开关），或者还给借出方（浮层关掉）。分手后低模先顶上，调的人再决定留不留它。 */
    private void partWeb(boolean release) {
        if (web == null) return;
        Car360Web w = web;
        web = null;                       // 先置空：释放过程里页面可能再回报一次
        ready = false;
        boolean giveBack = !release && lender != null && !w.isReleased();
        if (giveBack) removeView(w);
        else w.release();                 // release 自己会把它从视图树里摘掉
        if (lender != null) {             // 借来的：告诉借出方（没得还 = 它没了，那边重新建一块）
            lender.takeBack(giveBack ? w : null);
            lender = null;
        }
        chips.setVisibility(GONE);
        fallback.setVisibility(VISIBLE);
    }

    /** 用完了（设置页的编辑浮层关掉）：自己的看车页放掉、借来的还回去，本视图只剩低模。 */
    public void destroy() {
        dead = true;
        removeCallbacks(snap);
        partWeb(false);
        dropShot();
    }

    /* ---------- 看车页借进借出（主页卡片 ⇄ 设置页的大预览） ---------- */

    /**
     * 把已经就绪的看车页借给设置页的大预览（{@link #adoptFrom} 那边来拿）：从本视图里摘出去交给它，
     * 这期间这里车位空着（不垫低模：浮层一开一合的时候会露出来）。没就绪 / 不可用 / 已经借出去了：返回 null，那边只好自己加载。
     */
    Car360Web lend() {
        if (web == null || !ready) return null;
        lent = web;
        web = null;
        ready = false;
        removeView(lent);
        chips.setVisibility(GONE);
        fallback.setVisibility(GONE);
        return lent;
    }

    /**
     * 借出去的页面回来了：接着显示（角度、车漆、车牌就是用户在浮层里留下的）。
     * w == null 是它在那边没了（失败、销毁）：这里重新建一块。
     */
    void takeBack(Car360Web w) {
        lent = null;
        if (w == null) {
            fallback.setVisibility(GONE);     // 重新加载期间照旧不垫低模，只留页面上那行加载进度
            post(ensure);
            return;
        }
        web = w;
        ready = true;
        w.rebind(this, card);
        addView(w, indexOfChild(chips), new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        fallback.setVisibility(GONE);
        chips.setVisibility(VISIBLE);
        applyPrefs();
    }

    /**
     * 浮层打开、本视图还没挂上窗口的时候调：from（主页卡片的车模位）的看车页已经就绪的话，
     * 把那一页借来直接显示。之后它归这里管：{@link #destroy} 时还回去，失败了自己销毁、那边重新建。
     * 借不到（主页的页面没就绪 / 不可用）就什么都不做，这里照常自己加载。
     * 这里不往页面里推设置：它刚才在主页上跟着同一份 Prefs，本来就是对的（这会儿它还没挂上窗口，别叫它干活）。
     */
    public void adoptFrom(Car3DHost from) {
        Car360Web w = from == null ? null : from.lend();
        if (w == null) return;
        web = w;
        ready = true;
        lender = from;
        w.rebind(this, null);           // 大预览没有卡片可转：在车上轻点 / 长按不再转给主页卡片
        addView(w, indexOfChild(chips), new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        fallback.setVisibility(GONE);
        chips.setVisibility(VISIBLE);
    }

    /* ---------- 上次的快照：看车页加载期间垫在车位上 ---------- */

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (laid) return;
        laid = true;                    // 第一次排版：车位多大多高定了，上次的快照对得上才垫
        Shot s = Shot.load(dir);
        if (s == null || !s.matches(prefs, MinimSkin.night(), r - l, b - t)) return;
        shot.setImageBitmap(s.bmp);
        shot.setVisibility(VISIBLE);
        shotBox = Car360Web.hitBox(s.meta);
    }

    /** 快照撤了（页面自己画出来了 / 看车页起不来 / 本视图用完了）。 */
    private void dropShot() {
        removeCallbacks(hideShot);
        if (shot.getVisibility() == GONE) return;
        shot.setVisibility(GONE);
        shot.setImageDrawable(null);
    }

    /**
     * 页面留下的一张快照（{@link Car360Web} 的 onShot，在 WebView 的线程上回调，不是主线程）：写进 files/，
     * 下次启动垫在车位上（见 {@link Shot}）。只有主页卡片的车模位存：设置页的大预览是另一个大小，借过去的页面
     * 交来的快照存了也对不上。
     */
    void onShot(String meta, String png) {
        if (card != null) Shot.save(dir, meta, png);
    }

    /**
     * 上次离开时页面留下的那一张：{@code files/car360-shot.png}（画面，只有车，一个像素对车位一个像素）+ {@code car360-shot.json}
     * （当时的视角、车漆、车牌、昼夜，见 viewer.js 的 API.shot）。
     * 下次启动先拿它垫在车位上；垫之前把那份状态和现在的设置对一遍（{@link #matches}），
     * 有一项对不上就不用 —— 页面是按 Prefs 起的，快照要是旧的样子，换上的那一刻车会跳一下，不如空着等。
     */
    private static final class Shot {
        private static final String PNG = "car360-shot.png", META = "car360-shot.json";

        final Bitmap bmp;
        final JSONObject meta;

        private Shot(Bitmap bmp, JSONObject meta) {
            this.bmp = bmp;
            this.meta = meta;
        }

        /** 和现在的设置、视角一模一样，像素还正好和车位一样多（垫上去 1:1，页面接手时不跳）才能垫。 */
        boolean matches(Prefs prefs, boolean night, int w, int h) {
            JSONObject plate = meta.optJSONObject("plate");
            if (plate == null || bmp.getWidth() != w || bmp.getHeight() != h) return false;
            return meta.optBoolean("night") == night
                    && Car3D.hex(prefs.getCarColor()).equals(meta.optString("color"))
                    && prefs.getCarPlate().equals(plate.optString("text"))
                    && prefs.getCarPlateBg().equals(plate.optString("bg")) && prefs.getCarPlateFg().equals(plate.optString("fg"))
                    && Car3D.sameView(new double[]{meta.optDouble("frame", -1), meta.optDouble("zoom", -1),
                            meta.optDouble("ox", Double.NaN), meta.optDouble("oy", Double.NaN)},
                            new float[]{prefs.getCarFrame(), prefs.getCarZoom(), prefs.getCarPanX(), prefs.getCarPanY()});
        }

        /** 读上次的快照；没有、读不了、写坏了都返回 null。 */
        static Shot load(File dir) {
            File png = new File(dir, PNG), js = new File(dir, META);
            if (!png.isFile() || !js.isFile()) return null;
            try {
                JSONObject meta = new JSONObject(read(js));
                Bitmap bmp = BitmapFactory.decodeFile(png.getPath());
                return bmp == null ? null : new Shot(bmp, meta);
            } catch (Exception e) {
                return null;
            }
        }

        /** 存快照。图先写临时文件再改名：写到一半被打断，不会留下一张旧图配一份新状态。 */
        static void save(File dir, String meta, String png) {
            int at = png == null ? -1 : png.indexOf(',');
            if (meta == null || at < 0) return;
            try {
                File tmp = new File(dir, PNG + ".tmp");
                write(tmp, Base64.decode(png.substring(at + 1), Base64.DEFAULT));
                if (tmp.renameTo(new File(dir, PNG))) write(new File(dir, META), meta.getBytes("UTF-8"));
            } catch (Exception e) {
                Log.w(TAG, "看车页的快照没存上：" + e);
            }
        }

        static void clear(File dir) {
            new File(dir, PNG).delete();
            new File(dir, META).delete();
        }

        private static void write(File to, byte[] bytes) throws IOException {
            FileOutputStream out = new FileOutputStream(to);
            try {
                out.write(bytes);
            } finally {
                out.close();
            }
        }

        private static String read(File from) throws IOException {
            FileInputStream in = new FileInputStream(from);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return new String(out.toByteArray(), "UTF-8");
            } finally {
                in.close();
            }
        }
    }

    /* ---------- 何时建 WebView ---------- */

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        prefs.listen(onPref);
        post(ensure);                     // 等这一帧画完再建：建 WebView 要加载 so，会卡一下
    }

    @Override
    protected void onDetachedFromWindow() {
        prefs.unlisten(onPref);
        super.onDetachedFromWindow();
    }

    /**
     * 所在的页显示出来了（{@code MinimHome.onShown} → 这里）：该建看车页的话现在建。
     * 主页之间是拿 INVISIBLE 藏页面的，不走 onVisibilityChanged —— 那个回调只在视图自己和它下级的
     * 可见性变化时才靠得住，上级页面由不可见变可见时不一定会通知到这里。
     */
    void show() {
        post(ensure);
    }
}
