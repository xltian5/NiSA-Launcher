package io.github.ybshayu.ns.ui.minim;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import io.github.ybshayu.ns.data.Prefs;

/**
 * 车模的简化替身 —— 把 {@link Car3D} 算出来的那一帧画到屏幕上，按住拖动可以转。
 *
 * <p>v1.0.4 起极简导航卡上住的是 36 帧看车（{@link Car360Web}，透明 WebView），由 {@link Car3DHost} 管。
 * 这个低模垫在它底下：车图还没加载完的那一两秒、以及看车页起不来（素材缺失、WebView 不可用）的时候顶上。
 *
 * <p>布局约定没变：由 {@link MinimNavCard} 放进竖向布局流的弹性空档（weight=1），
 * 顶部卡 / 红绿灯 / 电子眼 / 车道行占多少它就让多少，车底贴着视图底缘（v2.9.1 用户要求的）。
 *
 * <p>触摸照 {@link MinimHome} 里 BrandControl 的写法，自己管按下、移动、抬起：
 * <ul>
 *   <li>按在车上拖：转车，松手把角度写进 Prefs；</li>
 *   <li>按在车上没拖就抬手：转给卡片的轻点（展开 / 收起）；</li>
 *   <li>按在车上不动到了长按：转给卡片的长按（拾起卡片；之后横拖换槽位由 MinimHome 接管）；</li>
 *   <li>没按到车：不接，卡片照旧处理。</li>
 * </ul>
 * 拖动期间 {@link #isDragging()} 为真，HomeActivity 的翻页手势靠它让路。
 *
 * <p>用软件图层画：这台车机的硬件加速画布上 shader、浮层都有已知的坑（见 MinimPaperView、GripPill）。
 * 只在角度、车色、车牌变了的时候重绘，空闲不占 CPU。
 */
public class Car3DView extends View {

    /** 拖一个设计像素转多少度：横拖转方位，竖拖转俯仰。 */
    private static final float YAW_PER_PX = 0.5f, PITCH_PER_PX = 0.35f;
    /**
     * 牌面位图的像素尺寸。主页卡片上牌只有四十几像素宽：位图做成屏上大小的两倍左右正合适，
     * 再大（比如按真实比例做 264 宽）贴上去要缩 6 倍，笔画会被采样得斑斑驳驳。
     */
    private static final int PLATE_W = 132, PLATE_H = 42;

    /** 此刻有没有一辆车正被拖着转（低模，或者叠在它上面的 36 帧看车 Car360Web）。 */
    private static boolean dragging;

    public static boolean isDragging() {
        return dragging;
    }

    /** 拖动标志的写入口：36 帧看车（Car360Web）和设置页的 RGB 滑杆拖动时也用它让翻页手势让路。 */
    public static void setDragging(boolean on) {
        dragging = on;
    }

    private final Prefs prefs;
    /** 按在车上轻点 / 长按时要转发的卡片；设置页的大预览传 null。 */
    private final View card;
    private final Car3D car = new Car3D();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final Matrix mtx = new Matrix();
    /** Matrix.setValues 的 9 个数。最后一位是透视项，必须是 1，所以不写成全 0 的新数组。 */
    private final float[] values = {0, 0, 0, 0, 0, 0, 0, 0, 1};
    private final int touchSlop;

    private float yaw, pitch;
    private int body;
    private String plate;
    private int plateBg, plateFg;
    /** 当前车牌的牌面位图；车牌变了就重画一张。 */
    private Bitmap plateBmp;

    private boolean tracking, moved, longFired;
    private float downX, downY, lastX, lastY;
    private final Runnable hold = new Runnable() {
        public void run() {
            if (tracking && !moved && isShown() && hasWindowFocus()) longFired = card.performLongClick();
        }
    };

    public Car3DView(Context c, Prefs prefs, View card) {
        super(c);
        this.prefs = prefs;
        this.card = card;
        setLayerType(LAYER_TYPE_SOFTWARE, null);
        paint.setStrokeJoin(Paint.Join.ROUND);      // 尖角上同色描边不出毛刺
        touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
        yaw = prefs.getCarYaw();
        pitch = Car3D.clampPitch(prefs.getCarPitch());
        body = prefs.getCarColor();
        plate = prefs.getCarPlate();
    }

    /** 换车色 / 换车牌（设置页的编辑浮层用）。 */
    public void setBody(int color) {
        if (color == body) return;
        body = color;
        invalidate();
    }

    public void setPlate(String p) {
        if (p == null) p = "";
        if (p.equals(plate)) return;
        plate = p;
        plateBmp = null;
        invalidate();
    }

    /** 牌面底色 / 文字色（ARGB），0 = 出厂值（蓝牌或新能源绿牌、白字）。 */
    public void setPlateColors(int bg, int fg) {
        if (bg == plateBg && fg == plateFg) return;
        plateBg = bg;
        plateFg = fg;
        plateBmp = null;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        if (w < 10 || h < 10) return;
        car.render(yaw, pitch, w, h, body, MinimSkin.night());

        /* 1. 车底阴影：预生成的软边贴图，跟着车转 */
        cv.drawBitmap(shadow(), matrix(car.shadow), paint);

        /* 2. 车：从远到近一块一块画。相邻的面之间抗锯齿会漏出细缝，描一圈同色边盖住 */
        for (int k = 0; k < car.n; k++) {
            int f = car.order[k];
            poly(f);
            paint.setColor(car.colors[f]);
            cv.drawPath(path, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.2f);
            cv.drawPath(path, paint);
            paint.setStyle(Paint.Style.FILL);
        }

        /* 3. 车牌最后贴。正交投影下牌照在屏上是平行四边形，三个角的仿射就够；
         *    牌面的四个角是按"正对着它看时的 左上 / 右上 / 右下 / 左下"给的，所以字不会镜像 */
        int rear = car.plateR, front = car.plateF;
        if (rear >= 0 || front >= 0) {
            paint.setColor(0xFFFFFFFF);     // 贴图会被画笔的 alpha 乘一遍，复位成不透明
            if (plateBmp == null) plateBmp = plateBitmap(plate, plateBg, plateFg);
            if (rear >= 0) cv.drawBitmap(plateBmp, matrix(affine(rear)), paint);
            if (front >= 0) cv.drawBitmap(plateBmp, matrix(affine(front)), paint);
        }
    }

    private void poly(int f) {
        int[] idx = Car3D.face(f);
        path.rewind();
        path.moveTo(car.px[idx[0]], car.py[idx[0]]);
        for (int k = 1; k < idx.length; k++) path.lineTo(car.px[idx[k]], car.py[idx[k]]);
        path.close();
    }

    /** 牌面位图（像素坐标）→ 屏幕：位图的 左上 / 右上 / 左下 三个点对到牌面的前三个角。 */
    private float[] affine(int plateFace) {
        int[] q = Car3D.face(plateFace);
        float[] m = new float[6];
        m[2] = car.px[q[0]];
        m[5] = car.py[q[0]];
        m[0] = (car.px[q[1]] - m[2]) / PLATE_W;
        m[1] = (car.py[q[1]] - m[5]) / PLATE_W;
        m[3] = (car.px[q[3]] - m[2]) / PLATE_H;
        m[4] = (car.py[q[3]] - m[5]) / PLATE_H;
        return m;
    }

    /** 把 [a, c, tx, b, d, ty] 装进 Matrix（和 Car3D.shadow、java.awt 的 AffineTransform 同一个顺序）。 */
    private Matrix matrix(float[] m) {
        System.arraycopy(m, 0, values, 0, 6);
        mtx.setValues(values);
        return mtx;
    }

    private static Bitmap shadow;

    /** 车底阴影贴图，所有车模共用一张。 */
    private static Bitmap shadow() {
        if (shadow == null) {
            shadow = Bitmap.createBitmap(Car3D.shadowPixels(), Car3D.shadowWidth(),
                    Car3D.shadowHeight(), Bitmap.Config.ARGB_8888);
            shadow.setDensity(Bitmap.DENSITY_NONE);
        }
        return shadow;
    }

    /**
     * 牌面：白边 + 底色（默认蓝底，满 8 位的新能源绿底），左边省份一个字，右边地区字母和号码。
     * bg / fg 是用户选的底色、文字色，0 = 用刚才那套出厂值。
     * 牌子小，字占满、不加分隔点；读清靠设置页里的大预览和那行大字。
     * 坐标一律按 264×84 排版，Canvas 一开头就缩到位图的实际尺寸。
     */
    private static Bitmap plateBitmap(String plate, int bg, int fg) {
        int back = bg != 0 ? bg : Car3D.isNewEnergy(plate) ? Car3D.PLATE_GREEN : Car3D.PLATE_BLUE;
        int front = fg != 0 ? fg : Car3D.PLATE_WHITE;
        Bitmap bmp = Bitmap.createBitmap(PLATE_W, PLATE_H, Bitmap.Config.ARGB_8888);
        bmp.setDensity(Bitmap.DENSITY_NONE);      // 位置全靠仿射变换定，不让系统按屏幕密度再缩一遍
        Canvas cv = new Canvas(bmp);
        cv.scale(PLATE_W / 264f, PLATE_W / 264f);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(front);
        cv.drawRect(0, 0, 264f, 84f, p);
        p.setColor(back);
        cv.drawRect(3, 3, 261, 81, p);
        if (plate.length() == 0) return bmp;

        p.setColor(front);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(54f);
        cv.drawText(plate.substring(0, 1), 14f, 42f + 0.37f * 54f, p);

        /* 号码先按 100 号字量宽度，再等比缩到号码区（78..252）放得下为止（最多 60 号），在号码区里居中 */
        String rest = plate.substring(1);
        if (rest.length() == 0) return bmp;
        p.setTextSize(100f);
        float at100 = p.measureText(rest);
        float size = Math.min(60f, 174f * 100f / at100);
        p.setTextSize(size);
        cv.drawText(rest, 78f + (174f - at100 * size / 100f) / 2f, 42f + 0.36f * size, p);
        return bmp;
    }

    /* ================= 触摸 ================= */

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                /* 没按到车：不接，交给卡片（轻点展开、长按拾起都照旧） */
                if (!onCar(e.getX(), e.getY())) return false;
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                moved = false;
                longFired = false;
                tracking = true;
                if (card != null) postDelayed(hold, ViewConfiguration.getLongPressTimeout());
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!tracking) return false;
                float dx = e.getX() - downX, dy = e.getY() - downY;
                /* 挪出触摸容差才算拖。长按已经触发了就不拖了 —— 接下来是卡片的换槽位手势 */
                if (!moved && !longFired && dx * dx + dy * dy > touchSlop * touchSlop) {
                    moved = true;
                    setDragging(true);
                    removeCallbacks(hold);
                    lastX = e.getX();
                    lastY = e.getY();
                }
                if (moved) {
                    yaw = (yaw + 360f + (e.getX() - lastX) * YAW_PER_PX) % 360f;
                    /* 往下拖 = 把车顶往自己这边拉 = 看得更低 */
                    pitch = Car3D.clampPitch(pitch - (e.getY() - lastY) * PITCH_PER_PX);
                    lastX = e.getX();
                    lastY = e.getY();
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (!tracking) return false;
                boolean turned = moved;
                end();
                if (turned) prefs.setCarAngle(yaw, pitch);
                else if (!longFired && card != null) card.performClick();
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (!tracking) return false;
                end();
                return true;
            default:
                return true;
        }
    }

    /** 按在车的包围盒里就算按到车（留 4 像素）。还没画过的时候整块都算。 */
    private boolean onCar(float x, float y) {
        return car.right < car.left
                || (x >= car.left - 4 && x <= car.right + 4 && y >= car.top - 4 && y <= car.bottom + 4);
    }

    private void end() {
        removeCallbacks(hold);
        tracking = false;
        setDragging(false);
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) end();
        else invalidate();      // 不可见期间软件图层可能被回收，回来重画一次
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
}
