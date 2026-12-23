package io.github.ybshayu.ns.ui.minim;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import io.github.ybshayu.ns.data.Prefs;
import io.github.ybshayu.ns.ui.Ui;

/**
 * 极简导航卡上的车模位（原来放俯视图、后来放低模的那块弹性空档）。
 *
 * <p>两层：
 * <ul>
 *   <li>底下一层是低模 {@link Car3DView}：36 帧车图还没加载完的那一两秒，以及页面起不来
 *       （ROM 缺 WebView 包、素材缺失）的时候，看到的就是它 —— 车位永远不会空着；</li>
 *   <li>上面一层是 36 帧看车 {@link Car360Web}（透明 WebView + Canvas）。页面报「就绪」
 *       才把低模藏起来，所以不会先闪一块空白。</li>
 * </ul>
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
    /** 按在车模上轻点 / 长按时要转给它的卡片；设置页的大预览没有。 */
    private View card;
    private Listener listener;
    private final Car3DView fallback;
    private final LinearLayout chips;
    /** 看车页起不来时在车位上写明原因（点一下重试）；正常不显示。 */
    private final TextView why;
    private Car360Web web;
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
        fallback = new Car3DView(c, prefs, null);
        addView(fallback, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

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

    /** 看车页不可用：在车位上写明原因（原样给到界面上，方便截图排查），低模照常显示。 */
    private void showWhy(String text) {
        why.setText("看车页不可用：" + text + "\n（点这里重试）");
        why.setVisibility(VISIBLE);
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
        if (web != null || dead || prefs.getCar3dOff() || !isShown()) return;
        try {
            web = new Car360Web(getContext(), prefs, card, this);
        } catch (Throwable t) {
            Log.w(TAG, "看车页建不起来，改用低模: " + t);
            dead = true;
            showWhy("建不起 WebView：" + t);
            return;
        }
        addView(web, indexOfChild(chips), new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    }

    void onWebReady(Car360Web w) {
        if (w != web) return;
        fallback.setVisibility(GONE);
        chips.setVisibility(VISIBLE);
        why.setVisibility(GONE);
    }

    /** 页面自己报了失败（帧图或清单缺失 / 损坏 / 加载超时）：这次运行里不再试，退回低模，原因写在车位上。 */
    void onWebFail(Car360Web w, String why) {
        if (w != web) return;
        Log.w(TAG, "36 帧看车不可用，退回低模：" + why);
        dead = true;
        dropWeb();
        showWhy(why);
    }

    private void dropWeb() {
        if (web == null) return;
        Car360Web w = web;
        web = null;                       // 先置空：释放过程里页面可能再回报一次
        w.release();
        chips.setVisibility(GONE);
        fallback.setVisibility(VISIBLE);
    }

    /** 用完了（设置页的编辑浮层关掉）：放掉 WebView，本视图只剩低模。 */
    public void destroy() {
        dead = true;
        dropWeb();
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
