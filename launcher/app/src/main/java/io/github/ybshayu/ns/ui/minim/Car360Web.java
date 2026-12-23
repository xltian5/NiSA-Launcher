package io.github.ybshayu.ns.ui.minim;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.webkit.JavascriptInterface;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import io.github.ybshayu.ns.data.Prefs;

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;

/**
 * 极简导航卡上的 36 帧看车：一块透明的 {@link WebView}，里面跑 {@code assets/car360}
 * （36 张车图按拖动距离换帧，Canvas 2D 画；按 Android 4.4.3 的 Chromium 33 写的 ES5，
 * 不用 WebGL、不用 Three.js、不用模型文件）。由 {@link Car3DHost} 管，
 * 它没就绪 / 不可用的时候底下垫着的低模 {@link Car3DView} 顶上。
 *
 * <p>这个类只管「怎么把页面装进来、两头怎么说话」；转车、缩放、车漆、车牌全在页面里：
 * <ul>
 *   <li><b>资源</b>：页面、脚本、帧图、车身遮罩都挂在虚拟地址 {@link #ORIGIN} 下，请求不出网，
 *       全部由 {@link #shouldInterceptRequest} 从 assets 里读。不用 {@code file:///android_asset/}
 *       是因为 KitKat 的 WebView 对 file:// 页面限制 JS 桥，默认也不许 file 之间发 XHR（页面要读 config/）。
 *       主文档不走拦截：index.html 由 Java 从 assets 读出来，把启动参数装进 {@code window.__CAR360_START__}
 *       （{@link Car3D#injectStart}）用 {@code loadDataWithBaseURL} 装进去 —— KitKat 的 WebView 对主文档请求不一定会调
 *       {@code shouldInterceptRequest}，子资源（脚本、样式、图片、XHR）一定会。</li>
 *   <li><b>Java → JS</b>：启动参数（车漆、车牌、昼夜、停在第几帧、缩放、偏移）挂在 URL hash 上，页面一加载就是对的；
 *       之后的变化走 {@code evaluateJavascript} 调 {@code Car360.API}。</li>
 *   <li><b>JS → Java</b>：{@code addJavascriptInterface} 暴露 {@code AndroidCar}，只有五个带
 *       {@link JavascriptInterface} 的方法（就绪 / 失败 / 警告 / 视角 / 快照），没有别的口子。
 *       回调跑在 WebView 自己的线程上，一律 {@link #post} 回主线程再动界面（快照除外：它不碰界面，就在那个线程上写文件）。</li>
 *   <li><b>触摸</b>：照 {@link Car3DView} 的写法在 {@link #dispatchTouchEvent} 里自己管
 *       按下 / 拖动 / 长按 / 抬起——转车缩放交给页面，轻点和长按转给宿主卡片，语义和低模时一样。</li>
 *   <li><b>生命周期</b>：{@link #pauseAll} / {@link #resumeAll} / {@link #destroyAll} 由 Activity 调；
 *       单个实例用完由宿主调 {@link #release()}。页面只有一块：设置页的大预览打开时把同一块借过去显示
 *       （{@link Car3DHost#adoptFrom}），不另加载一遍。页面静止时自己不渲染（见 viewer.js）。</li>
 * </ul>
 */
public class Car360Web extends WebView {

    private static final String TAG = "Car360";

    /**
     * 页面和素材的虚拟地址。appassets.androidplatform.net 是 Android 官方 WebViewAssetLoader 用的约定域名，
     * 这里只借这个名字：真正的内容由 {@link #shouldInterceptRequest} 从 {@code assets/car360/} 里读。
     */
    private static final String ORIGIN = "https://appassets.androidplatform.net/assets/car360/";
    private static final String ASSET_DIR = "car360/";
    /** 从开始加载到页面报「就绪」最多等这么久；超了就当它起不来，退回低模。搬家后等页面回应也是这个时限。 */
    private static final int READY_TIMEOUT_MS = 20000;
    /** 搬家之后等页面回应的时限：它早就加载好了，回一句视角而已（见 onAttachedToWindow）。 */
    private static final int MOVED_TIMEOUT_MS = 3000;

    /** 还活着的实例，给 Activity 的 onPause / onResume / onDestroy 用。 */
    private static final ArrayList<Car360Web> LIVE = new ArrayList<Car360Web>();

    /**
     * Activity 进后台：WebView 自己的暂停（页面转不可见，不再出帧）+ 页面的 pause（见 viewer.js）。
     * 暂停之前先叫页面留一张快照 —— 下次启动拿它垫在车位上（见 {@link Car3DHost}）。
     */
    public static void pauseAll() {
        for (int i = 0; i < LIVE.size(); i++) {
            Car360Web w = LIVE.get(i);
            w.js("shot");
            w.onPause();
            w.js("pause");
        }
    }

    public static void resumeAll() {
        for (int i = 0; i < LIVE.size(); i++) {
            Car360Web w = LIVE.get(i);
            w.onResume();
            w.js("resume");
        }
    }

    /** Activity 销毁时调。之后别再碰这些实例。 */
    public static void destroyAll() {
        for (Car360Web w : new ArrayList<Car360Web>(LIVE)) w.release();
    }

    private final Prefs prefs;
    /** 按在车上轻点 / 长按时要转发的卡片；设置页的大预览传 null。 */
    private View card;
    private final int touchSlop;

    private boolean tracking, moved, longFired;
    private float downX, downY;
    private boolean released;
    /** 车在画面上的包围盒 [x0, y0, x1, y1]（占视图宽高的比例），页面每报一次视角就更新一次；没报过 = null。 */
    private float[] hit;

    private final Runnable hold = new Runnable() {
        public void run() {
            if (tracking && !moved && isShown() && hasWindowFocus()) {
                longFired = card != null && card.performLongClick();
                if (longFired) cancelTouch();   // 接下来是卡片的换槽位手势，车不再跟着手指走
            }
        }
    };

    /** 搬过家了（见 onAttachedToWindow；和触摸那个 moved 不是一回事）：之后看门狗再超时就不是素材的问题，宿主会丢掉这块重新建。 */
    private boolean transplanted;

    boolean transplanted() {
        return transplanted;
    }

    private final Runnable watchdog = new Runnable() {
        public void run() {
            if (released) return;
            host.onWebFail(Car360Web.this, transplanted
                    ? "搬了家之后 " + MOVED_TIMEOUT_MS / 1000 + " 秒内页面没有回应"
                    : READY_TIMEOUT_MS / 1000 + " 秒内页面没有回应（没报就绪）");
        }
    };

    /** 页面那边能调的五个方法（名字和 index.html 里写的一致）。都在 WebView 的线程上回调。 */
    private final Object bridge = new Object() {
        @JavascriptInterface
        public void onReady() {
            post(new Runnable() {
                public void run() {
                    removeCallbacks(watchdog);
                    host.onWebReady(Car360Web.this);
                }
            });
        }

        @JavascriptInterface
        public void onFail(String why) {
            final String w = why == null ? "" : why;
            post(new Runnable() {
                public void run() {
                    host.onWebFail(Car360Web.this, w);
                }
            });
        }

        /** 素材可疑但页面还能用（车身遮罩缺几张、有两帧像同一张图）：页面已经在画面上给人看过一句，这里只进日志。 */
        @JavascriptInterface
        public void onWarn(String why) {
            Log.w(TAG, "素材有问题：" + why);
        }

        /** 车停下来（松手 / 惯性结束 / 缩放结束 / 复位）后的视角 {"frame":..,"zoom":..,"ox":..,"oy":..,"hit":[..]}：落盘，hit 记下来判断按没按到车。 */
        @JavascriptInterface
        public void onView(String json) {
            final String j = json == null ? "" : json;
            post(new Runnable() {
                public void run() {
                    removeCallbacks(watchdog);      // 页面还在说话：搬家后的看门狗撤掉
                    saveView(j);
                }
            });
        }

        /**
         * 页面留下的一张快照（原生层调 Car360.API.shot 之后）：meta 是当时的视角、车漆、车牌、昼夜（JSON），
         * png 是画面（data:image/png;base64,…，只有车）。不回主线程：由宿主直接写文件（见 {@link Car3DHost#onShot}）。
         */
        @JavascriptInterface
        public void onShot(String meta, String png) {
            host.onShot(meta, png);
        }
    };

    /** 现在显示它的宿主：主页卡片的车模位，或者借了过去的大预览（见 {@link #rebind}）。快照的回调在别的线程上，别读到换到一半的值。 */
    private volatile Car3DHost host;

    /** 车位上垫着上次的快照（{@link Car3DHost} 在本视图挂上窗口之前调）：页面加载期间不画进度（启动参数 q=1），
     *  车的位置先按快照里的包围盒算 —— 加载那几秒按在车上，轻点 / 长按照旧转给卡片，不会落到卡片上变成翻页。 */
    private boolean quiet;

    void overShot(float[] box) {
        quiet = true;
        if (box != null) hit = box;
    }

    /** 已经 release 了（见 {@link Car360Web#release}）：宿主销毁时别再把它往视图树里搬。 */
    boolean isReleased() {
        return released;
    }

    /**
     * 这块页面换了个宿主显示（主页卡片 ⇄ 设置页的大预览，见 {@link Car3DHost#lend}）：之后就绪 / 失败回报给新宿主，
     * 在车上轻点 / 长按也不再转给原来的卡片（大预览传 null）。页面本身不重新加载，只是视图搬了个家。
     */
    void rebind(Car3DHost newHost, View newCard) {
        end();
        card = newCard;
        host = newHost;
    }

    Car360Web(Context c, final Prefs prefs, final View card, final Car3DHost host) {
        super(c);
        LIVE.add(this);                 // 先登记：构造到一半要是抛了异常，destroyAll 也能把它收走
        this.prefs = prefs;
        this.card = card;
        this.host = host;
        touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();

        setBackgroundColor(0);                              // 透出卡片底色（含壁纸透明度）
        setVerticalScrollBarEnabled(false);
        setHorizontalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setFocusable(false);                                // 不抢方向盘按键 / 焦点
        setFocusableInTouchMode(false);
        setLongClickable(false);                            // 长按由下面的 hold 转给卡片，不走 WebView 自己的

        WebSettings s = getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSupportZoom(false);                            // 缩放是页面自己的双指手势
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);                                 // 不跟系统字体大小走
        s.setSavePassword(false);
        s.setSaveFormData(false);
        s.setGeolocationEnabled(false);
        s.setDatabaseEnabled(false);
        s.setDomStorageEnabled(false);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        /* 不动 layerType：保持默认。页面只画 2D，硬件加速开不开都行（manifest 里是开的）。 */

        addJavascriptInterface(bridge, "AndroidCar");

        /* 页面里的 console.* 进 logcat（tag Car360），真机上排查用。 */
        setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.d(TAG, "js: " + m.message() + "  (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }
        });

        setWebViewClient(new WebViewClient() {
            /** 页面里没有链接；万一有跳转（包括被改写到别的域名）一律拦下，这块 WebView 只认自己那一个虚拟地址。 */
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return !url.startsWith(ORIGIN);
            }

            /** 页面、脚本、帧图、遮罩都从这里出；其它 http(s) 地址给空响应 —— 这块 WebView 不出网。 */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, String url) {
                if (url.startsWith(ORIGIN)) return asset(url.substring(ORIGIN.length()));
                return url.startsWith("http")
                        ? new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]))
                        : null;
            }

            /** 主文档都加载不了（assets 里缺文件之类）：直接当看车页不可用。 */
            @Override
            public void onReceivedError(WebView v, int code, String desc, String failing) {
                host.onWebFail(Car360Web.this, "页面加载失败 " + code + " " + desc);
            }
        });
    }

    /** 挂上过一次了：之后再次挂上是搬了家（借给设置页的大预览 / 还回来，或昼夜切换换卡片，见 Car3DHost）。 */
    private boolean attached;

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (released) return;
        if (!attached) {
            /* 等挂上窗口再加载：WebView 没有窗口的时候不一定走 shouldInterceptRequest，
             * 页面既读不到 assets 里的东西，还会白跑一趟网络。 */
            load();
            postDelayed(watchdog, READY_TIMEOUT_MS);
        } else {
            /* 搬家后查一下页面还活着没有 —— WebView 脱离过窗口，老内核上画面不一定回得来（借给设置页的大预览、
             * 还回来、昼夜切换换卡片都要搬）：让它补一帧、再报一次视角（onView 会撤掉看门狗）；
             * 这么久没动静就当它没回来（transplanted），宿主丢掉这块重新建。 */
            js("resume");
            js("ping");
            postDelayed(watchdog, MOVED_TIMEOUT_MS);
            invalidate();
            transplanted = true;
        }
        attached = true;
    }

    /* ================= 资源 ================= */

    /** 启动参数挂在 URL hash 上（格式见 Car3D.startHash，页面里 storage.js 拆）。 */
    private String startHash(Prefs prefs) {
        return Car3D.startHash(prefs.getCarColor(), prefs.getCarPlate(),
                prefs.getCarPlateBg(), prefs.getCarPlateFg(), MinimSkin.night(), prefs.hasCarFrame(),
                prefs.getCarFrame(), prefs.getCarZoom(), prefs.getCarPanX(), prefs.getCarPanY(), quiet);
    }

    /**
     * 把页面装进来：index.html 从 assets 读成字符串，启动参数按占位换成 {@code window.__CAR360_START__}
     * （{@link Car3D#injectStart}），用 {@link #ORIGIN} 当 base URL 交给 {@code loadDataWithBaseURL} ——
     * 页面里的相对地址（css、js、images、config）都按这个 base URL 解析，再走 {@link #shouldInterceptRequest}。
     * 不直接 {@code loadUrl(ORIGIN + "index.html" + hash)}：KitKat 上主文档请求不保证经过拦截。
     */
    private void load() {
        String html;
        try {
            html = readAsset("index.html");
        } catch (IOException e) {
            html = null;
        }
        if (html == null) {
            Log.w(TAG, "assets 里读不到 " + ASSET_DIR + "index.html");
            host.onWebFail(this, "assets 里读不到 car360/index.html");
            return;
        }
        String page = Car3D.injectStart(html, startHash(prefs));
        if (page == null) {
            Log.w(TAG, "index.html 里没有启动参数的占位 " + Car3D.START_MARK);
            host.onWebFail(this, "car360/index.html 里没有启动参数的占位");
            return;
        }
        try {
            loadDataWithBaseURL(ORIGIN, page, "text/html", "utf-8", ORIGIN + "index.html");
        } catch (Throwable t) {
            Log.w(TAG, "loadDataWithBaseURL 失败: " + t);
            host.onWebFail(this, "看车页加载失败：" + t);
        }
    }

    /** 从 assets/car360/ 读一个文本文件（UTF-8）；读不到返回 null。 */
    private String readAsset(String path) throws IOException {
        java.io.InputStream in = null;
        try {
            in = getContext().getAssets().open(ASSET_DIR + path);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) { }
        }
    }

    /**
     * 把虚拟地址换成 assets/car360/ 里的文件。
     * 图片不能带编码：WebView 拿到编码会把流当文字按该编码重新读一遍，字节就坏了。
     */
    private WebResourceResponse asset(String path) {
        /* 只许读 car360/ 目录里的东西 */
        if (path.length() == 0 || path.startsWith("/") || path.contains("..")) return null;
        try {
            boolean text = path.endsWith(".html") || path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".json");
            return new WebResourceResponse(mime(path), text ? "utf-8" : null,
                    getContext().getAssets().open(ASSET_DIR + path));
        } catch (IOException e) {
            Log.w(TAG, "assets 里读不到 " + ASSET_DIR + path);
            return null;
        }
    }

    private static String mime(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".js")) return "text/javascript";
        if (path.endsWith(".css")) return "text/css";
        if (path.endsWith(".json")) return "application/json";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".jpg") || path.endsWith(".jpeg")) return "image/jpeg";
        if (path.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }

    /* ================= JS → Java ================= */

    /**
     * 页面报上来的视角 {"frame":..,"zoom":..,"ox":..,"oy":..,"hit":[..]}：停在第几帧、缩放多少、帧图拖到了哪儿落盘，
     * 下次进主页还是这个样子；hit 是车的屏幕包围盒（见 {@link #hit}）。帧号或缩放不合法（缺字段 / NaN）就不存。
     */
    private void saveView(String json) {
        try {
            JSONObject o = new JSONObject(json);
            double frame = o.optDouble("frame", Double.NaN);
            double zoom = o.optDouble("zoom", Double.NaN);
            if (!Double.isNaN(frame) && !Double.isNaN(zoom)) {
                prefs.setCarFrame((float) frame, (float) zoom, (float) o.optDouble("ox", 0), (float) o.optDouble("oy", 0));
            }
            float[] box = hitBox(o);
            if (box != null) hit = box;
        } catch (JSONException e) {
            Log.w(TAG, "视角数据看不懂，不存：" + json);
        }
    }

    /** hit = [x0, y0, x1, y1]，各是占这块视图宽 / 高的比例（0..1，左上角是原点）。不是四个 0..1 的数就当没有。 */
    static float[] hitBox(JSONObject o) {
        JSONArray a = o.optJSONArray("hit");
        if (a == null || a.length() != 4) return null;
        float[] b = new float[4];
        for (int i = 0; i < 4; i++) {
            b[i] = (float) a.optDouble(i, -1);
            if (b[i] < 0 || b[i] > 1) return null;
        }
        return b[0] <= b[2] && b[1] <= b[3] ? b : null;
    }

    /* ================= Java → JS ================= */

    void setColor(int argb) {
        js("setColor", Car3D.jsQuote(Car3D.hex(argb)));
    }

    /** 车牌。bg / fg 是 "#rrggbb"，空串 = 出厂值（蓝牌或新能源绿牌、白字）。 */
    void setPlate(String text, String bg, String fg) {
        js("setPlate", "{text:" + Car3D.jsQuote(text == null ? "" : text) + ",bg:" + Car3D.jsQuote(bg)
                + ",fg:" + Car3D.jsQuote(fg) + "}");
    }

    void setNight(boolean on) {
        js("setNight", on ? "true" : "false");
    }

    void resetView() {
        js("resetView");
    }

    /** 长按已经判给卡片了：让页面停掉这次手势（见 viewer.js 的 cancelTouch）。 */
    void cancelTouch() {
        js("cancelTouch");
    }

    /** 叫页面留一张快照（页面交来之后走 {@link Car3DHost#onShot}）。没就绪时页面什么都不交。 */
    void shot() {
        js("shot");
    }

    /** 调 Car360.API 上的一个方法。页面没加载完 / 已经释放时什么都不发生。 */
    private void js(String method, String... args) {
        if (released) return;
        StringBuilder e = new StringBuilder("(function(){var a=window.Car360&&Car360.API;if(a&&a.")
                .append(method).append(")a.").append(method).append('(');
        for (int i = 0; i < args.length; i++) {
            if (i > 0) e.append(',');
            e.append(args[i]);
        }
        e.append(")})()");
        String code = e.toString();
        if (Build.VERSION.SDK_INT >= 19) {
            evaluateJavascript(code, null);
        } else {
            loadUrl("javascript:" + code);
        }
    }

    /* ================= 触摸 ================= */

    /**
     * 和低模时一个语义：按住拖 = 转车 / 缩放（交给页面），没拖就抬手 = 卡片的轻点，
     * 按住不动到长按 = 卡片的长按；<b>没按到车就不接</b>，照旧交给卡片 ——
     * 按在车旁边的空白处，轻点展开、长按拾起、整页横滑翻主页都和以前一样。
     * 挪出触摸容差就置 {@link Car3DView#setDragging}，HomeActivity 的翻页手势靠它让路 —— 不然一拖车就翻主页。
     * 接下的事件照常转给 WebView 自己，页面里的触摸处理（gesture.js）才收得到。
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!onCar(e.getX(), e.getY())) return false;
                downX = e.getX();
                downY = e.getY();
                moved = false;
                longFired = false;
                tracking = true;
                if (card != null) postDelayed(hold, ViewConfiguration.getLongPressTimeout());
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                moved = true;                   // 双指 = 缩放，绝不是轻点
                cancelHold();
                Car3DView.setDragging(true);
                break;
            case MotionEvent.ACTION_MOVE:
                if (!tracking) break;
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (!moved && !longFired && dx * dx + dy * dy > touchSlop * touchSlop) {
                    moved = true;
                    cancelHold();
                    Car3DView.setDragging(true);
                }
                break;
            case MotionEvent.ACTION_UP:
                if (!tracking) break;
                boolean turned = moved;
                end();
                if (!turned && !longFired && card != null) card.performClick();
                break;
            case MotionEvent.ACTION_CANCEL:
                if (tracking) end();
                break;
            default:
                break;
        }
        super.dispatchTouchEvent(e);
        return true;
    }

    private void cancelHold() {
        removeCallbacks(hold);
    }

    /** 按在车的屏幕包围盒里就算按到车（留 4 像素，同 Car3DView）。页面还没报过包围盒 = 还没就绪，不接。 */
    private boolean onCar(float x, float y) {
        if (hit == null) return false;
        return x >= hit[0] * getWidth() - 4 && x <= hit[2] * getWidth() + 4
                && y >= hit[1] * getHeight() - 4 && y <= hit[3] * getHeight() + 4;
    }

    private void end() {
        cancelHold();
        tracking = false;
        Car3DView.setDragging(false);
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) end();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) end();
    }

    @Override
    protected void onDetachedFromWindow() {
        end();
        super.onDetachedFromWindow();
    }

    /* ================= 释放 ================= */

    /** 不再用这块 WebView 了：摘出视图树、摘掉 JS 桥、销毁。页面里的 canvas、帧图、遮罩先让页面自己放开，再随页面一起没（见 viewer.js 的 dispose）。幂等。 */
    void release() {
        if (released) return;
        end();
        js("dispose");                // 不等 beforeunload：先叫页面停掉动画、丢开帧图和遮罩
        released = true;
        removeCallbacks(watchdog);
        LIVE.remove(this);
        stopLoading();
        removeJavascriptInterface("AndroidCar");
        ViewParent p = getParent();
        if (p instanceof ViewGroup) ((ViewGroup) p).removeView(this);   // destroy() 必须在脱离视图树之后调
        destroy();
    }
}
