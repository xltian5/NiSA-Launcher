package io.github.ybshayu.ns.ui.page;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import io.github.ybshayu.ns.data.DataHub;
import io.github.ybshayu.ns.data.Health;
import io.github.ybshayu.ns.data.Prefs;
import io.github.ybshayu.ns.data.WeatherCities;
import io.github.ybshayu.ns.diag.FlightLog;
import io.github.ybshayu.ns.ui.Palette;
import io.github.ybshayu.ns.ui.Ui;
import io.github.ybshayu.ns.ui.minim.Car3D;
import io.github.ybshayu.ns.ui.minim.Car3DHost;
import io.github.ybshayu.ns.ui.minim.Car3DView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 设置页（规范 §9）。
 *
 * 左栏：桌面开关 / 车模 / 天气 / 飞行日志 / 原车系统设置入口。
 * 右栏：颜色自定义——10 个槽位 × 27 色板，默认全 0 即规范原样。
 */
public class SettingsPage extends Page {

    public interface Listener {
        void onOpenPage(int which);

        /** v2.4.4：导航信息显示开关变了，主页要立即生效。 */
        void onNavInfoChanged();
        /** v1.0.2 第 6 项：主页锁定开关变了，Activity 立即生效。 */
        void onHomeLockChanged();
        void onColorsChanged();
        void onWeatherCity(int adcode, String name);
        void onWeatherRefresh();
        void toast(String msg);
    }

    /* 槽位 0：导航压暗；1：卡片页导航信息；2：信息页导航信息；3：锁定当前主页（v1.0.2） */
    private final View[] switches = new View[4];
    /** v1.0.2 第 6 项：「锁定当前主页」行的副文字（实时显示当前主页样式）。 */
    private TextView lockDesc;

    /* ---------- 色板（index 0 = 默认，用 v5 原色） ---------- */
    private static final int[] SWATCHES = {
            0x00000000,
            0xFFFFFFFF, 0xFFF2F6FC, 0xFFD5DBE3, 0xFF9AA5B1, 0xFF5D6B7C, 0xFF17202C,
            0xFFFF5257, 0xFFC62828, 0xFFFF9F43, 0xFFFFB020, 0xFFFFD54D,
            0xFF2ECF74, 0xFF1FA05C, 0xFF4DD0C4, 0xFFA7F3D0,
            0xFF4FC3F7, 0xFF9FD8FF, 0xFF2E6BF0, 0xFF5B7CFF, 0xFFB39DDB, 0xFFD9C8FF, 0xFF7A3FF0,
            0xFFF48FB1, 0xFFFF6B9D, 0xFFB47700, 0xFFF5E6C8,
    };
    private static final String[] SWATCH_NAMES = {
            "默认",
            "白", "浅白", "银灰", "灰", "深灰", "墨黑",
            "红", "深红", "橙", "琥珀", "黄",
            "绿", "深绿", "青", "薄荷",
            "天蓝", "淡蓝", "蓝", "靛蓝", "紫", "淡紫", "深紫",
            "粉", "玫红", "棕", "米",
    };

    /**
     * v2.5.8：5 组 → 3 组。删掉「页面文字」「首页文字」两组 ——
     * 顶栏与导航区大字现在由壁纸亮度自动切深浅（v2.5.1），手调色只会被覆盖，
     * 留着就是让用户白调一顿。保留的三组与壁纸亮度无关。
     */
    private static final int[][] SECTIONS = {
            {Palette.SLOT_CARD_DAY, Palette.SLOT_CARD_NIGHT},
            {Palette.SLOT_LANE_DAY, Palette.SLOT_LANE_NIGHT},
            {Palette.SLOT_LANE_ADV_DAY, Palette.SLOT_LANE_ADV_NIGHT},
    };
    private static final String[] SECTION_NAMES = {
            "卡片底色", "普通车道箭头", "推荐车道箭头",
    };
    private static final String[] SECTION_HINTS = {
            "底部三张卡与 Dock", "车道条里普通箭头", "导航时推荐的那条车道",
    };

    private static final int SW_SIZE = 40;
    private static final int SW_COLS = 6;

    private final View[][] dotGrid = new View[SECTIONS.length][2];
    private final TextView[][] curLabel = new TextView[SECTIONS.length][2];

    private Prefs prefs;
    private Listener listener;
    /** v2.0.2：设置页“关于/更新记录”浮层。 */
    private View changelogOverlay;

    /* v2.1.5：系统自检面板。每 2 秒刷一次，但只在页面可见时才真的更新。 */
    private TextView[] healthBinder;
    private TextView healthAmap, healthWeather, healthNet, healthGps, healthLog;
    private final Runnable healthRefresh = new Runnable() {
        public void run() {
            if (isShown()) refreshHealth();
            postDelayed(this, 2000);
        }
    };

    public SettingsPage(Context c) {
        super(c, "设置", "桌面设置 · 系统设置走原车应用");

        LinearLayout wrap = Ui.row(c);
        body.addView(wrap, Ui.lp(LayoutParams.MATCH_PARENT, 0, 1f));

        /* ================= 左栏 ================= */
        ScrollView ls = new ScrollView(c);
        ls.setVerticalScrollBarEnabled(false);
        ls.setOverScrollMode(OVER_SCROLL_NEVER);
        LinearLayout left = Ui.col(c);
        /* v2.5.2：底部留呼吸位，否则最后一行（天气）滚到底仍贴着 Dock。 */
        left.setPadding(0, 0, 0, 18);
        ls.addView(left, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        wrap.addView(ls, Ui.lpm(0, LayoutParams.MATCH_PARENT, 1f, 0, 0, 8, 0));

        /* 桌面开关 */
        FrameLayout p1 = panel(c);
        LinearLayout c1 = Ui.col(c);
        p1.addView(c1, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        left.addView(p1, Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        c1.addView(panelTitle(c, "桌面"));
        /* v2.5.2：删掉「红绿灯倒计时」与「昼夜自动切换」两个空壳开关 ——
         * 前者的 apply() 是 `case 0: break`，后者同样空实现，点了只会弹「已保存」。
         * 红绿灯本来就跟着广播走；昼夜自动由车灯/时段驱动，且壁纸页已有「自动/白天/夜间」
         * 三档（优先级最高），再放一个开关就是两处控制同一件事。 */
        c1.addView(rowToggle(c, 0, "导航时压暗壁纸", "导航中降低壁纸亮度"),
                Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        c1.addView(rowToggle(c, 1, "卡片页显示导航信息", "导航条 · 红绿灯 · 车道 · 路况 · 电子眼"),
                Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        c1.addView(rowToggle(c, 2, "信息页显示导航信息", "同上，只影响信息页"),
                Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        /* v1.0.2 第 6 项：锁定当前主页。开启后左右滑动不再切换主页；
         * 副文字实时显示当前主页样式，用户仍可从设置里的入口主动更换。 */
        c1.addView(lockRow(c), Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        c1.addView(carRow(c), Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        c1.addView(link(c, "场景助手", "上车欢迎 · 下班回家…", 1));
        c1.addView(link(c, "壁纸", "昼夜双槽 · U 盘导入", 2));
        c1.addView(weatherRow(c));

        /* 飞行日志 */
        FrameLayout p2 = panel(c);
        LinearLayout c2 = Ui.col(c);
        p2.addView(c2, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        left.addView(p2, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 14, 0, 0));

        c2.addView(panelTitle(c, "飞行日志"));
        final FlightLog fl = FlightLog.get(c.getApplicationContext());
        final TextView logBtn = Ui.text(c, "", 14, Palette.TX, true);
        logBtn.setBackground(Ui.chip());
        logBtn.setPadding(18, 11, 18, 11);
        logBtn.setGravity(Gravity.CENTER);
        logBtn.setText(logLabel(fl));
        logBtn.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                boolean en = !fl.isLogEnabled();
                fl.setLogEnabled(en);
                logBtn.setText(logLabel(fl));
                if (listener != null) {
                    listener.toast(en ? "日志已开启（恢复 U 盘镜像）" : "日志已关闭（停写 + 停镜像）");
                }
            }
        });
        c2.addView(logBtn, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));

        /* v2.8.1：音源自检入口已移除。
         * 它的任务（验证 IRadioManager.next() 能否真切台）已于 2026-11-09 18:22
         * 实车完成，6/6 成功、0 失败，卡片三键确认可用。
         * 代码里的 DataHub.diagRadioNext() 保留着 —— 以后要复测，在这里加回一行按钮即可，
         * 不必重新写判定逻辑。日常不显示，免得设置页多一个只有排查时才用的入口。 */

        LinearLayout logRow = Ui.row(c);
        logRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView clean = Ui.text(c, "立即清理全部日志", 13, Palette.TX, false);
        clean.setBackground(Ui.glass(12f, 0x0FFFFFFF, 0x28FFFFFF));
        clean.setPadding(14, 8, 14, 8);
        clean.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                fl.cleanNow();
                if (listener != null) listener.toast("车机与 U 盘日志已清理");
            }
        });
        logRow.addView(clean);
        TextView logHint = Ui.text(c, "默认关闭，排查问题时再打开", 11, Palette.TX, false);
        logHint.setAlpha(0.45f);
        logRow.addView(logHint, Ui.lpm(0, LayoutParams.WRAP_CONTENT, 1f, 14, 0, 0, 0));
        c2.addView(logRow, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));

        TextView logPath = Ui.text(c, "日志位置：U 盘 / nisalog / log-<日期>.txt（14 天自动清理）",
                11, Palette.TX, false);
        logPath.setAlpha(0.4f);
        logPath.setLineSpacing(0, 1.5f);
        c2.addView(logPath, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));

        /* ---------- v2.1.5：系统自检 ----------
         * 车机上没有 adb、没有 logcat，哪个功能坏了只能靠猜。这一屏把桌面依赖的
         * 6 个车机服务 + 高德 + 天气 + 网络 + 定位 + 日志一次列清，
         * 打叉的那一行就是断掉的那条链路。 */
        FrameLayout pHealth = panel(c);
        LinearLayout cH = Ui.col(c);
        pHealth.addView(cH, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        left.addView(pHealth, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 14, 0, 0));

        cH.addView(panelTitle(c, "系统自检"));
        healthBinder = new TextView[Health.BINDERS.length];
        for (int i = 0; i < Health.BINDERS.length; i++) {
            healthBinder[i] = healthRow(c, cH, Health.BINDERS[i].label);
        }
        healthAmap = healthRow(c, cH, "高德导航");
        healthWeather = healthRow(c, cH, "天气");
        healthNet = healthRow(c, cH, "网络");
        healthGps = healthRow(c, cH, "定位");
        healthLog = healthRow(c, cH, "飞行日志");

        TextView healthHint = Ui.text(c, "每 30 秒自动巡检，服务重启后会自动重连",
                11, Palette.TX2, false);
        healthHint.setAlpha(0.45f);
        cH.addView(healthHint, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
                0, 0, 10, 0, 0));

        refreshHealth();
        postDelayed(healthRefresh, 2000);

        /* 原车系统设置 */
        FrameLayout p3 = panel(c);
        LinearLayout c3 = Ui.col(c);
        p3.addView(c3, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        left.addView(p3, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 14, 0, 0));

        c3.addView(panelTitle(c, "系统设置（原车）"));
        c3.addView(sys(c, "WLAN / 热点", "Wi-Fi 列表 · TCU 热点", Settings.ACTION_WIFI_SETTINGS));
        c3.addView(sys(c, "蓝牙", "配对 · 连接/断开", Settings.ACTION_BLUETOOTH_SETTINGS));
        c3.addView(sys(c, "显示", "亮度 · 自动背光 · 壁纸", Settings.ACTION_DISPLAY_SETTINGS));
        c3.addView(sys(c, "声音", "5 种音量 · 随速音量", Settings.ACTION_SOUND_SETTINGS));
        c3.addView(sys(c, "时间", "GPS 自动对时", Settings.ACTION_DATE_SETTINGS));
        c3.addView(sys(c, "行车视频", "需免责确认", null));

        /* 关于 / 更新记录（v2.0.2）：版本号 + APK 内置 CHANGELOG */
        FrameLayout p4 = panel(c);
        LinearLayout c4 = Ui.col(c);
        p4.addView(c4, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        left.addView(p4, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 14, 0, 0));

        c4.addView(panelTitle(c, "关于"));
        c4.addView(prow(c, "版本", "v" + appVersionName() + " (" + appVersionCode() + ")",
                Palette.TX), Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        TextView history = Ui.text(c, "查看更新记录", 14, Palette.TX, true);
        history.setBackground(Ui.chip());
        history.setPadding(18, 11, 18, 11);
        history.setGravity(Gravity.CENTER);
        history.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                showChangelog();
            }
        });
        c4.addView(history, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        TextView historyHint = Ui.text(c, "更新记录已打包在 APK 内，离线可看",
                11, Palette.TX, false);
        historyHint.setAlpha(0.45f);
        c4.addView(historyHint, Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        /* ================= 右栏：颜色自定义 ================= */
        ScrollView rs = new ScrollView(c);
        rs.setVerticalScrollBarEnabled(false);
        rs.setOverScrollMode(OVER_SCROLL_NEVER);
        LinearLayout right = Ui.col(c);
        /* v2.5.2：右栏同样留底部呼吸位（色块多时滚到底不贴 Dock）。 */
        right.setPadding(0, 0, 0, 18);
        rs.addView(right, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        wrap.addView(rs, Ui.lpm(0, LayoutParams.MATCH_PARENT, 1.15f, 8, 0, 0, 0));

        LinearLayout titleRow = Ui.row(c);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(Ui.text(c, "颜色自定义", 17, Palette.TX, true));
        titleRow.addView(Ui.spacer(c));
        /* v2.5.8：整组恢复默认。原来只有每个色块里的「默认」小点，只能一格一格点回来；
         * 而且被删掉的两组（页面文字/首页文字）在 prefs 里还留着值，没有这个按钮就再也清不掉。 */
        TextView resetAll = Ui.text(c, "恢复默认", 12, Palette.TX, false);
        resetAll.setBackground(Ui.glass(11f, 0x1AFFFFFF, 0x33FFFFFF));
        resetAll.setPadding(14, 7, 14, 7);
        resetAll.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                resetAllColors();
            }
        });
        titleRow.addView(resetAll);
        right.addView(titleRow, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 4));
        TextView colorHint = Ui.text(c, "点色块立即生效；右上「恢复默认」清空全部自定义。"
                + "白天黑夜都看不清时，优先试 白 / 黄 / 天蓝。", 11, Palette.TX, false);
        colorHint.setAlpha(0.5f);
        colorHint.setLineSpacing(0, 1.5f);
        right.addView(colorHint, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 10));

        for (int s = 0; s < SECTIONS.length; s++) {
            right.addView(colorSection(c, s), Ui.lpm(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT, 0, 0, s == 0 ? 0 : 12, 0, 0));
        }
    }

    private static String logLabel(FlightLog fl) {
        return "飞行日志：" + (fl.isLogEnabled() ? "开" : "关");
    }

    /* ---------- 颜色分组 ---------- */

    private View colorSection(Context c, final int s) {
        FrameLayout box = panel(c);
        LinearLayout col = Ui.col(c);
        box.addView(col, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        LinearLayout head = Ui.row(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(c, SECTION_NAMES[s], 14, Palette.TX, true));
        head.addView(Ui.spacer(c));
        TextView hint = Ui.text(c, SECTION_HINTS[s], 11, Palette.TX, false);
        hint.setAlpha(0.4f);
        head.addView(hint);
        col.addView(head, Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        LinearLayout pair = Ui.row(c);
        for (int night = 0; night < 2; night++) {
            final int which = SECTIONS[s][night];
            LinearLayout column = Ui.col(c);

            LinearLayout lab = Ui.row(c);
            lab.setGravity(Gravity.CENTER_VERTICAL);
            lab.addView(Ui.text(c, night == 0 ? "昼间" : "夜间", 12, Palette.TX, true));
            curLabel[s][night] = Ui.text(c, "默认", 11, Palette.TX, false);
            curLabel[s][night].setAlpha(0.55f);
            lab.addView(curLabel[s][night], Ui.lpm(LayoutParams.WRAP_CONTENT,
                    LayoutParams.WRAP_CONTENT, 0, 8, 0, 0, 0));
            column.addView(lab, Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

            LinearLayout grid = Ui.col(c);
            dotGrid[s][night] = grid;
            column.addView(grid, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));

            pair.addView(column, Ui.lpm(0, LayoutParams.WRAP_CONTENT, 1f, night == 0 ? 0 : 16, 0, 0, 0));
        }
        col.addView(pair, Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        return box;
    }

    /**
     * v2.5.8：清空**全部 10 个槽位**并立即生效。
     *
     * <p>为什么清 10 个而不是界面上剩的 6 个：被删掉的「页面文字」「首页文字」两组
     * prefs 里仍存着值，`Palette.pageTxt()/homeTxt()` 照旧会读 —— 不清就是"看不见、
     * 改不回去，还在跟壁纸自适应打架"。
     */
    public void resetAllColors() {
        if (prefs == null) return;
        int[] zero = new int[10];
        prefs.setUserColors(zero);
        Palette.loadUserColors(zero);
        refreshSwatches();
        if (listener != null) {
            listener.onColorsChanged();
            listener.toast("已恢复默认配色");
        }
    }

    /** 重建所有色块网格（也要在外部改色后调用）。 */
    public void refreshSwatches() {
        if (prefs == null) return;
        Context c = getContext();
        for (int s = 0; s < SECTIONS.length; s++) {
            for (int night = 0; night < 2; night++) {
                final int which = SECTIONS[s][night];
                LinearLayout grid = (LinearLayout) dotGrid[s][night];
                if (grid == null) continue;
                grid.removeAllViews();
                int cur = prefs.getUserColors()[which];

                for (int i = 0; i < SWATCHES.length; i += SW_COLS) {
                    LinearLayout row = Ui.row(c);
                    for (int j = 0; j < SW_COLS; j++) {
                        int idx = i + j;
                        if (idx >= SWATCHES.length) {
                            row.addView(Ui.spacer(c), Ui.lpm(0, 1, 1f, j == 0 ? 0 : 6, 0, 0, 0));
                            continue;
                        }
                        row.addView(swatch(c, which, idx, cur),
                                Ui.lpm(0, SW_SIZE, 1f, j == 0 ? 0 : 6, 0, 0, 0));
                    }
                    grid.addView(row, Ui.lpm(LayoutParams.MATCH_PARENT, SW_SIZE,
                            0, 0, i == 0 ? 0 : 6, 0, 0));
                }
                curLabel[s][night].setText(cur == 0 ? "默认"
                        : String.format("#%06X", cur & 0xFFFFFF));
            }
        }
    }

    private View swatch(Context c, final int which, final int idx, int cur) {
        int color = SWATCHES[idx];
        boolean active = (cur == 0 && idx == 0) || (cur != 0 && color == cur);
        return swatchDot(c, color, idx == 0, active, new OnClickListener() {
            public void onClick(View v) {
                if (prefs == null) return;
                int[] colors = prefs.getUserColors();
                colors[which] = SWATCHES[idx];
                prefs.setUserColors(colors);
                Palette.loadUserColors(colors);
                refreshSwatches();
                if (listener != null) {
                    listener.onColorsChanged();
                    listener.toast(slotName(which) + " → " + SWATCH_NAMES[idx]);
                }
            }
        });
    }

    /** 色块小圆点：选中的那格描一圈橙色粗边。「默认」格是半透明的灰圆，不对应某一种颜色。 */
    private View swatchDot(Context c, int color, boolean isDefault, boolean active, OnClickListener l) {
        View dot = new View(c);
        dot.setBackground(swatchBg(color, isDefault, active));
        dot.setOnClickListener(l);
        return dot;
    }

    /** {@link #swatchDot} 的底。单独拿出来，是为了选中态变了不用重建圆点、换个底就行。 */
    private static android.graphics.drawable.Drawable swatchBg(int color, boolean isDefault, boolean active) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        if (isDefault) {
            d.setColor(0x33888888);
            d.setStroke(active ? 4 : 2, 0xFF888888);
        } else {
            d.setColor(color);
            d.setStroke(active ? 4 : 1, active ? 0xFFFF9F43 : 0x66000000);
        }
        return d;
    }

    private static String slotName(int which) {
        for (int s = 0; s < SECTIONS.length; s++) {
            if (SECTIONS[s][0] == which) return SECTION_NAMES[s] + "·昼间";
            if (SECTIONS[s][1] == which) return SECTION_NAMES[s] + "·夜间";
        }
        return "颜色";
    }

    /* ---------- 通用行 ---------- */

    private View rowToggle(Context c, final int which, String key, String desc) {
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(2, 11, 2, 11);

        LinearLayout texts = Ui.col(c);
        texts.addView(Ui.text(c, key, 14, Palette.TX, false));
        TextView d = Ui.text(c, desc, 11, Palette.TX, false);
        d.setAlpha(0.4f);
        texts.addView(d, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 0));
        r.addView(texts, Ui.lp(0, LayoutParams.WRAP_CONTENT, 1f));

        switches[which] = toggle(c, false, new OnClickListener() {
            public void onClick(View v) {
                boolean on = !toggleOn(v);
                setToggleState(v, on);
                apply(which, on);
            }
        });
        r.addView(switches[which], Ui.lp(46, 26));

        FrameLayout box = Ui.frame(c);
        box.addView(r, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        View line = new View(c);
        line.setBackgroundColor(0x12FFFFFF);
        box.addView(line, Ui.flpm(LayoutParams.MATCH_PARENT, 1, Gravity.BOTTOM, 0, 0, 0, 0));
        return box;
    }

    /** v1.0.2 第 6 项：「锁定当前主页」行。开关同 rowToggle，但副文字要跟着主页变。 */
    private View lockRow(Context c) {
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(2, 11, 2, 11);

        LinearLayout texts = Ui.col(c);
        texts.addView(Ui.text(c, "锁定当前主页", 14, Palette.TX, false));
        lockDesc = Ui.text(c, "", 11, Palette.TX, false);
        lockDesc.setAlpha(0.4f);
        texts.addView(lockDesc, Ui.lpm(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 0));
        r.addView(texts, Ui.lp(0, LayoutParams.WRAP_CONTENT, 1f));

        switches[3] = toggle(c, false, new OnClickListener() {
            public void onClick(View v) {
                boolean on = !toggleOn(v);
                setToggleState(v, on);
                apply(3, on);
            }
        });
        r.addView(switches[3], Ui.lp(46, 26));

        FrameLayout box = Ui.frame(c);
        box.addView(r, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        View line = new View(c);
        line.setBackgroundColor(0x12FFFFFF);
        box.addView(line, Ui.flpm(LayoutParams.MATCH_PARENT, 1, Gravity.BOTTOM, 0, 0, 0, 0));
        return box;
    }

    /** 由 Activity 在 bind 与主页切换时喂当前主页名。 */
    public void refreshHomeLock(int homePageIndex) {
        if (prefs != null) setToggleState(switches[3], prefs.getHomeLock());
        if (lockDesc != null) {
            lockDesc.setText("当前：" + (homePageIndex == 0 ? "卡片式"
                    : homePageIndex == 1 ? "信息式" : "极简模式"));
        }
    }

    /* ---------- 车模：极简导航卡上的那辆车（车漆 / 车牌 / 牌面颜色） ---------- */

    /** 编辑浮层里色块和键盘的格子大小（设计像素）。 */
    private static final int CAR_SW = 44, CAR_KEY_H = 40;
    /** 牌面底色 / 文字色的备选。底色第 0 格是「出厂」（蓝牌，8 位新能源绿牌），不存值。 */
    private static final int[] PLATE_BACKS = {
            0, 0xFF2A5FC0, 0xFF2FA85A, 0xFFFFD400, 0xFFFFFFFF, 0xFF17191D, 0xFFC8102E};
    private static final int[] PLATE_FRONTS = {
            0xFFFFFFFF, 0xFF17191D, 0xFF2A5FC0, 0xFF2FA85A, 0xFFFFD400, 0xFFC8102E};
    private static final String HEX_KEYS = "0123456789ABCDEF";

    private TextView carDesc;
    /** 车模编辑浮层。打开时建、关掉就移除，原因同更新记录（见 {@link #showChangelog}）。 */
    private FrameLayout carOverlay;
    /* 下面这些浮层关掉时都是 null。预览和主页卡片上的车是同一种视图（Car3DHost，里面是 36 帧看车）。 */
    private Car3DHost carPreview;
    private View carHexDot;
    private TextView carHex;
    private TextView carPlateText;
    private LinearLayout carKeys;
    private final View[] carPaintDots = new View[Car3D.PAINTS.length];
    private final View[] carBackDots = new View[PLATE_BACKS.length];
    private final View[] carFrontDots = new View[PLATE_FRONTS.length];
    private final SeekBar[] carRgb = new SeekBar[3];
    private final TextView[] carRgbVal = new TextView[3];
    /** HEX 输入框里已经敲进去、还没凑满 6 位的那些位。 */
    private String carHexBuf = "";
    /** 正在把当前车色刷到滑杆上：这期间滑杆的回调不算用户操作。 */
    private boolean carRgbSync;

    /** 「车模」行：副文字是当前车牌，点开编辑浮层。 */
    private View carRow(Context c) {
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(2, 11, 2, 11);
        r.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                showCarEditor();
            }
        });
        LinearLayout texts = Ui.col(c);
        texts.addView(Ui.text(c, "车模", 14, Palette.TX, false));
        carDesc = Ui.text(c, "", 11, Palette.TX, false);
        carDesc.setAlpha(0.4f);
        texts.addView(carDesc, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 0));
        r.addView(texts, Ui.lp(0, LayoutParams.WRAP_CONTENT, 1f));
        TextView arrow = Ui.text(c, "›", 18, Palette.TX, false);
        arrow.setAlpha(0.35f);
        r.addView(arrow);

        FrameLayout box = Ui.frame(c);
        box.addView(r, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        View line = new View(c);
        line.setBackgroundColor(0x12FFFFFF);
        box.addView(line, Ui.flpm(LayoutParams.MATCH_PARENT, 1, Gravity.BOTTOM, 0, 0, 0, 0));
        return box;
    }

    private void refreshCarRow() {
        if (carDesc == null || prefs == null) return;
        String plate = prefs.getCarPlate();
        carDesc.setText(plate.length() == 0 ? "极简导航卡上的车 · 未上牌"
                : "极简导航卡上的车 · " + Car3D.display(plate));
    }

    /**
     * 「车模」编辑浮层，三栏：左边可拖动的大预览，中间车漆（6 个预设 + 自定义颜色的 HEX 键盘 / RGB 滑杆），
     * 右边车牌（应用内键盘 + 牌面底色 / 文字色）。
     *
     * <p>不用系统输入法：仓库里没有文本输入的先例，车机 ROM 上系统弹窗又会渲染成黑块。
     * 车牌键盘和 HEX 键盘都是应用内的键。车牌先选省份，再按字母数字，最多 8 位（满 8 位默认画绿牌）。
     * 改了立即落盘；预览和主页那辆车（{@link Car3DHost}）自己监听 Prefs，跟着变。
     */
    public void showCarEditor() {
        if (prefs == null) return;
        dismissCarEditor();
        Context c = getContext();
        FrameLayout scrim = Ui.frame(c);
        scrim.setBackgroundColor(0xFA05070A);
        scrim.setClickable(true);

        LinearLayout col = Ui.col(c);
        col.setPadding(36, 24, 36, 24);
        scrim.addView(col, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout head = Ui.row(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(c, "车模", 20, Palette.TX, true));
        TextView hint = Ui.text(c, "改了立即保存 · 主页卡片上按住拖也能转", 12, Palette.TX, false);
        hint.setAlpha(0.55f);
        head.addView(hint, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 12, 0, 0, 0));
        head.addView(Ui.spacer(c));
        TextView close = Ui.text(c, "关闭", 14, Palette.TX, false);
        close.setBackground(Ui.glass(12f, 0x0FFFFFFF, 0x28FFFFFF));
        close.setPadding(18, 10, 18, 10);
        close.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                dismissCarEditor();
            }
        });
        head.addView(close);
        col.addView(head, Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        LinearLayout row = Ui.row(c);
        col.addView(row, Ui.lpm(LayoutParams.MATCH_PARENT, 0, 1f, 0, 16, 0, 0));

        /* 左：大预览。它的角度、车漆、车牌就是主页卡片上的那个 —— 主页那块看车页已经加载好的话，
           直接借过来显示，浮层一打开就是真车（不用再等一遍 36 帧）。借不到（主页的页面还没就绪 /
           不可用）就自己加载，这期间车位空着，只留页面上那行加载进度（Car3DHost 加载期间不垫低模）。 */
        carPreview = new Car3DHost(c, prefs);
        carPreview.adoptFrom(host != null ? host.carHost() : null);
        LinearLayout left = Ui.col(c);
        left.addView(carPreview, Ui.lp(LayoutParams.MATCH_PARENT, 0, 1f));
        TextView tip = Ui.text(c, "按住左右拖动转车，双指缩放，松手记住角度", 12, Palette.TX, false);
        tip.setAlpha(0.45f);
        left.addView(tip, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 12, 0, 0));
        row.addView(left, Ui.lpm(0, LayoutParams.MATCH_PARENT, 1f, 0, 0, 24, 0));

        /* 中：车漆 */
        LinearLayout paint = Ui.col(c);
        row.addView(paint, Ui.lpm(340, LayoutParams.MATCH_PARENT, 0, 0, 0, 0, 0));
        paint.addView(Ui.text(c, "车身颜色", 16, Palette.TX, true));
        LinearLayout presets = Ui.row(c);
        for (int i = 0; i < Car3D.PAINTS.length; i++) {
            final int idx = i;
            carPaintDots[i] = swatchDot(c, Car3D.PAINTS[i], false, false, new OnClickListener() {
                public void onClick(View v) {
                    carHexBuf = "";
                    prefs.setCarColor(Car3D.PAINTS[idx]);
                    refreshCarPaint();
                }
            });
            presets.addView(carPaintDots[i], Ui.lpm(CAR_SW, CAR_SW, 0, i == 0 ? 0 : 8, 0, 0, 0));
        }
        paint.addView(presets, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        paint.addView(Ui.text(c, "自定义颜色", 14, Palette.TX, true),
                Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 18, 0, 0));

        /* HEX 输入框：左边是当前车色的小圆点，右边是色值。敲到一半时显示已经敲进去的那几位 */
        LinearLayout hexBox = Ui.row(c);
        hexBox.setGravity(Gravity.CENTER_VERTICAL);
        hexBox.setBackground(Ui.glass(12f, Palette.CHIP_BG, Palette.CHIP_BD));
        carHexDot = new View(c);
        hexBox.addView(carHexDot, Ui.lpm(26, 26, 0, 10, 0, 0, 0));
        carHex = Ui.text(c, "", 22, Palette.TX, true);
        hexBox.addView(carHex, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 10, 0, 0, 0));
        paint.addView(hexBox, Ui.lpm(LayoutParams.MATCH_PARENT, 46, 0, 0, 8, 0, 0));

        /* HEX 键盘：0-9 A-F、「退格」「清空」，敲满 6 位才算一个颜色 */
        LinearLayout hexKeys = Ui.col(c);
        String[] hexLabels = new String[18];
        OnClickListener[] hexActs = new OnClickListener[18];
        for (int i = 0; i < 16; i++) {
            hexLabels[i] = HEX_KEYS.substring(i, i + 1);
            hexActs[i] = hexKey(hexLabels[i]);
        }
        hexLabels[16] = "退格";
        hexActs[16] = hexEdit(false);
        hexLabels[17] = "清空";
        hexActs[17] = hexEdit(true);
        keyboard(c, hexKeys, hexLabels, hexActs);
        paint.addView(hexKeys, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));

        /* RGB 滑杆 */
        for (int i = 0; i < 3; i++) {
            LinearLayout line = Ui.row(c);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.addView(Ui.text(c, "RGB".substring(i, i + 1), 13, Palette.TX, true), Ui.lp(18, LayoutParams.WRAP_CONTENT));
            carRgb[i] = slider(c, i);
            line.addView(carRgb[i], Ui.lpm(0, 14, 1f, 0, 0, 8, 0));
            carRgbVal[i] = Ui.text(c, "0", 12, Palette.TX, false);
            carRgbVal[i].setGravity(Gravity.RIGHT);
            line.addView(carRgbVal[i], Ui.lpm(30, LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 0));
            paint.addView(line, Ui.lpm(LayoutParams.MATCH_PARENT, 28, 0, 0, i == 0 ? 14 : 2, 0, 0));
        }

        /* 右：车牌 + 牌面颜色 */
        LinearLayout plate = Ui.col(c);
        row.addView(plate, Ui.lpm(400, LayoutParams.MATCH_PARENT, 0, 0, 0, 0, 0));
        plate.addView(Ui.text(c, "车牌", 16, Palette.TX, true));
        carPlateText = Ui.text(c, "", 40, 0xFFFFFFFF, true);
        carPlateText.setGravity(Gravity.CENTER);
        plate.addView(carPlateText, Ui.lpm(LayoutParams.MATCH_PARENT, 84, 0, 0, 8, 0, 0));
        carKeys = Ui.col(c);
        plate.addView(carKeys, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        plate.addView(Ui.text(c, "牌面颜色", 14, Palette.TX, true),
                Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 14, 0, 0));
        plate.addView(colorLine(c, "底色", PLATE_BACKS.length, carBackDots, true),
                Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        plate.addView(colorLine(c, "文字", PLATE_FRONTS.length, carFrontDots, false),
                Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));

        refreshCarEditor();

        ViewGroup root = (host != null && host.overlayHost() != null) ? host.overlayHost() : this;
        root.addView(scrim, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        scrim.bringToFront();       // 压在顶栏 / Dock 之上
        carOverlay = scrim;
    }

    /** 「底色」/「文字」一行：名字 + 一排色块。dots[0..n) 由这里填好。 */
    private LinearLayout colorLine(Context c, String name, int n, final View[] dots, final boolean back) {
        LinearLayout line = Ui.row(c);
        line.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = Ui.text(c, name, 12, Palette.TX, false);
        t.setAlpha(0.6f);
        line.addView(t, Ui.lpm(44, LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 0));
        for (int i = 0; i < n; i++) {
            final int idx = i;
            dots[i] = swatchDot(c, back ? PLATE_BACKS[i] : PLATE_FRONTS[i], back && i == 0, false,
                    new OnClickListener() {
                        public void onClick(View v) {
                            if (back) {
                                prefs.setCarPlateBg(idx == 0 ? "" : Car3D.hex(PLATE_BACKS[idx]));   // 第 0 格 = 出厂
                            } else {
                                prefs.setCarPlateFg(Car3D.hex(PLATE_FRONTS[idx]));
                            }
                            refreshCarPlate();
                        }
                    });
            line.addView(dots[i], Ui.lpm(36, 36, 0, i == 0 ? 0 : 8, 0, 0, 0));
        }
        return line;
    }

    /** 浮层里的车牌、键盘、车漆、滑杆，以及左栏那一行的副文字，全按 Prefs 重画。 */
    private void refreshCarEditor() {
        refreshCarRow();
        refreshCarPaint();
        refreshCarPlate();
    }

    /** 车漆这半边按 Prefs 重画：预设的选中态、HEX 框、三个滑杆。 */
    private void refreshCarPaint() {
        if (carHex == null) return;
        int cur = prefs.getCarColor();
        for (int i = 0; i < carPaintDots.length; i++) {
            carPaintDots[i].setBackground(swatchBg(Car3D.PAINTS[i], false, Car3D.PAINTS[i] == cur));
        }
        carHexDot.setBackground(Ui.oval(cur, 0x66000000));
        carHex.setText(carHexBuf.length() > 0 ? "#" + (carHexBuf + "······").substring(0, 6)
                : Car3D.hex(cur).toUpperCase(java.util.Locale.US));

        carRgbSync = true;
        for (int i = 0; i < 3; i++) {      // carRgb[0..2] 是 R / G / B
            int v = (cur >> ((2 - i) * 8)) & 255;
            carRgb[i].setProgress(v);
            carRgbVal[i].setText(String.valueOf(v));
        }
        carRgbSync = false;
    }

    /** 敲一位十六进制。满 6 位落成一个车漆色；上一次敲满的还留在框里时，这一下算新的一组。 */
    private OnClickListener hexKey(final String digit) {
        return new OnClickListener() {
            public void onClick(View v) {
                if (carHexBuf.length() >= 6) carHexBuf = "";
                carHexBuf += digit;
                if (carHexBuf.length() == 6) prefs.setCarColor(Car3D.parseHex(carHexBuf, prefs.getCarColor()));
                refreshCarPaint();
            }
        };
    }

    /** HEX 键盘上的「退格」（clear = false）/「清空」（clear = true）。 */
    private OnClickListener hexEdit(final boolean clear) {
        return new OnClickListener() {
            public void onClick(View v) {
                carHexBuf = clear ? "" : carHexBuf.substring(0, Math.max(0, carHexBuf.length() - 1));
                refreshCarPaint();
            }
        };
    }

    /** 按完车牌键盘上的一个键之后的车牌。 */
    private OnClickListener plateKey(final String next) {
        return new OnClickListener() {
            public void onClick(View v) {
                prefs.setCarPlate(next);
                refreshCarPlate();
            }
        };
    }

    /** 车牌那半边按 Prefs 重画：大字（底色文字色就是真实的牌面颜色）、键盘、牌面色块的选中态。 */
    private void refreshCarPlate() {
        if (carPlateText == null) return;
        Context c = getContext();
        final String plate = prefs.getCarPlate();
        String bgPref = prefs.getCarPlateBg(), fgPref = prefs.getCarPlateFg();
        boolean province = Car3D.pickingProvince(plate);
        int bg = Car3D.parseHex(bgPref, 0), fg = Car3D.parseHex(fgPref, 0);
        if (bg == 0) bg = Car3D.isNewEnergy(plate) ? Car3D.PLATE_GREEN : Car3D.PLATE_BLUE;
        if (fg == 0) fg = Car3D.PLATE_WHITE;

        carPlateText.setText(plate.length() == 0 ? "先选省份" : Car3D.display(plate));
        carPlateText.setTextColor(province ? Palette.TX2 : fg);
        carPlateText.setBackground(Ui.glass(12f, province ? 0x14FFFFFF : bg, province ? 0 : fg));

        for (int i = 0; i < PLATE_BACKS.length; i++) {
            boolean on = i == 0 ? bgPref.length() == 0 : bgPref.equals(Car3D.hex(PLATE_BACKS[i]));
            carBackDots[i].setBackground(swatchBg(PLATE_BACKS[i], i == 0, on));
        }
        for (int i = 0; i < PLATE_FRONTS.length; i++) {
            /* 没存过文字色 = 出厂的白字 */
            boolean on = fgPref.length() == 0 ? PLATE_FRONTS[i] == Car3D.PLATE_WHITE
                    : fgPref.equals(Car3D.hex(PLATE_FRONTS[i]));
            carFrontDots[i].setBackground(swatchBg(PLATE_FRONTS[i], false, on));
        }

        /* 键盘：还没选省份时是 31 个省份，之后是字母和数字，都加「清空」，后者再加「退格」 */
        String keys = province ? Car3D.provinces() : Car3D.letters() + "0123456789";
        int n = keys.length() + (province ? 1 : 2);
        String[] labels = new String[n];
        OnClickListener[] acts = new OnClickListener[n];
        for (int i = 0; i < n; i++) {
            final String next;
            if (i < keys.length()) {
                /* 按了这个键之后的车牌；null = 这一位不让填这个字符（第 2 位只能是字母、已经满了） */
                labels[i] = keys.substring(i, i + 1);
                next = Car3D.append(plate, labels[i]);
            } else if (i == keys.length()) {
                labels[i] = "清空";
                next = "";
            } else {
                labels[i] = "退格";
                next = Car3D.deleteLast(plate);
            }
            acts[i] = next == null ? null : plateKey(next);
        }
        carKeys.removeAllViews();
        keyboard(c, carKeys, labels, acts);
    }

    /**
     * RGB 滑杆：细轨道 + 白色圆钮。拖动期间置 {@link Car3DView} 的「正在拖车」标志 ——
     * 否则 HomeActivity 会把横拖滑杆当成翻页手势。
     */
    private SeekBar slider(Context c, final int which) {
        final int pad = 4;
        android.graphics.drawable.Drawable track = new android.graphics.drawable.InsetDrawable(
                Ui.glass(3f, 0x26FFFFFF, 0), 0, pad, 0, pad);
        android.graphics.drawable.Drawable fill = new android.graphics.drawable.InsetDrawable(
                new android.graphics.drawable.ClipDrawable(Ui.glass(3f, Palette.ACC, 0),
                        Gravity.LEFT, android.graphics.drawable.ClipDrawable.HORIZONTAL), 0, pad, 0, pad);
        android.graphics.drawable.LayerDrawable layers = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{track, fill});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);

        SeekBar s = new SeekBar(c);
        s.setMax(255);
        s.setProgressDrawable(layers);
        android.graphics.drawable.GradientDrawable thumb = Ui.oval(0xFFFFFFFF, 0);
        thumb.setSize(14, 14);
        s.setThumb(thumb);
        s.setThumbOffset(0);
        s.setPadding(7, 0, 7, 0);
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                carRgbVal[which].setText(String.valueOf(progress));
                if (!fromUser || carRgbSync) return;
                carHexBuf = "";
                prefs.setCarColor(0xFF000000 | (carRgb[0].getProgress() << 16)
                        | (carRgb[1].getProgress() << 8) | carRgb[2].getProgress());
                refreshCarPaint();           // 色值框、预设的选中态跟着滑杆走（滑杆自己的回调不算用户操作，见 carRgbSync）
            }

            public void onStartTrackingTouch(SeekBar seekBar) {
                Car3DView.setDragging(true);
            }

            public void onStopTrackingTouch(SeekBar seekBar) {
                Car3DView.setDragging(false);
            }
        });
        return s;
    }

    /**
     * 一块 6 列的键盘。第 i 个键的键面是 labels[i]，点了跑 acts[i]；
     * acts[i] 是 null 表示这个键此刻按不了，显示成灰的。
     */
    private static void keyboard(Context c, LinearLayout into, String[] labels, OnClickListener[] acts) {
        final int cols = 6;
        for (int i = 0; i < labels.length; i += cols) {
            LinearLayout line = Ui.row(c);
            for (int j = 0; j < cols; j++) {
                int idx = i + j;
                if (idx >= labels.length) {
                    line.addView(Ui.spacer(c), Ui.lpm(0, CAR_KEY_H, 1f, j == 0 ? 0 : 8, 0, 0, 0));
                    continue;
                }
                View k = key(c, labels[idx], acts[idx]);
                if (acts[idx] == null) k.setAlpha(0.25f);
                line.addView(k, Ui.lpm(0, CAR_KEY_H, 1f, j == 0 ? 0 : 8, 0, 0, 0));
            }
            into.addView(line, Ui.lpm(LayoutParams.MATCH_PARENT, CAR_KEY_H, 0, 0, i == 0 ? 0 : 8, 0, 0));
        }
    }

    /** 键盘上的一个键：单个字符 20 号粗体，两个字的（清空 / 退格）14 号。 */
    private static TextView key(Context c, String label, OnClickListener l) {
        TextView t = Ui.text(c, label, label.length() > 1 ? 14 : 20, Palette.TX, true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(Ui.glass(12f, Palette.CHIP_BG, Palette.CHIP_BD));
        t.setOnClickListener(l);
        return t;
    }

    /** 关掉并移除「车模」浮层：预览里自己的 WebView 就地释放，借主页卡片的那块还回去。主页那辆车自己监听 Prefs，不用再通知。 */
    private void dismissCarEditor() {
        if (carOverlay == null) return;
        ViewParent pr = carOverlay.getParent();
        if (pr instanceof ViewGroup) ((ViewGroup) pr).removeView(carOverlay);
        carOverlay = null;
        if (carPreview != null) carPreview.destroy();
        carPreview = null;
        carHex = null;
        carPlateText = null;
        carKeys = null;
        carHexBuf = "";
    }

    private void apply(int which, boolean on) {
        if (prefs == null) return;
        switch (which) {
            case 0:
                prefs.setNavDim(on);
                break;
            case 1:
                prefs.setNavInfoOn(0, on);
                if (listener != null) listener.onNavInfoChanged();
                break;
            case 2:
                prefs.setNavInfoOn(1, on);
                if (listener != null) listener.onNavInfoChanged();
                break;
            case 3:
                /* v1.0.2 第 6 项：锁定当前主页。重启保留由 Prefs 落盘保证。 */
                prefs.setHomeLock(on);
                if (listener != null) listener.onHomeLockChanged();
                break;
        }
        if (listener != null) {
            listener.toast("已保存");
        }
    }

    /* ---------- 天气 ---------- */

    private TextView weaDesc;
    private FrameLayout cityOverlay;

    /** 天气行：显示当前城市/数据状态，点开选城市。 */
    private View weatherRow(Context c) {
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(2, 11, 2, 11);
        r.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                showCityPicker();
            }
        });

        LinearLayout texts = Ui.col(c);
        texts.addView(Ui.text(c, "天气", 14, Palette.TX, false));
        weaDesc = Ui.text(c, "自动定位", 11, Palette.TX, false);
        weaDesc.setAlpha(0.4f);
        texts.addView(weaDesc, Ui.lpm(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 0));
        r.addView(texts, Ui.lp(0, LayoutParams.WRAP_CONTENT, 1f));

        TextView arrow = Ui.text(c, "›", 18, Palette.TX, false);
        arrow.setAlpha(0.35f);
        r.addView(arrow);

        FrameLayout box = Ui.frame(c);
        box.addView(r, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        View line = new View(c);
        line.setBackgroundColor(0x12FFFFFF);
        box.addView(line, Ui.flpm(LayoutParams.MATCH_PARENT, 1, Gravity.BOTTOM, 0, 0, 0, 0));
        return box;
    }

    /** 天气行副标题（由 Activity 的 refresh 喂）。 */
    public void setWeatherState(String s) {
        if (weaDesc != null && s != null) weaDesc.setText(s);
    }

    /** 城市选择浮层（内嵌 View，车机上 PopupWindow / Dialog 会渲染成黑块）。 */
    private void showCityPicker() {
        if (cityOverlay != null) {
            cityOverlay.setVisibility(VISIBLE);
            return;
        }
        final Context c = getContext();
        FrameLayout scrim = Ui.frame(c);
        scrim.setBackgroundColor(0xE6080B12);
        scrim.setPadding(30, 30, 30, 30 + DOCK_SPACE);
        scrim.setClickable(true);

        LinearLayout col = Ui.col(c);
        scrim.addView(col, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout head = Ui.row(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(c, "天气城市", 20, Palette.TX, true));
        TextView hint = Ui.text(c, "高德天气 · 不用 key · 默认自动定位（GPS / 网络）",
                11, Palette.TX, false);
        hint.setAlpha(0.45f);
        head.addView(hint, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                0, 12, 0, 0, 0));
        head.addView(Ui.spacer(c));

        TextView refresh = Ui.text(c, "立即刷新", 14, Palette.TX, true);
        refresh.setBackground(Ui.glass(13f, 0x3D4DA3FF, Palette.ACC));
        refresh.setPadding(20, 10, 20, 10);
        refresh.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                if (listener != null) listener.onWeatherRefresh();
            }
        });
        head.addView(refresh);

        /* 车机是定向流量（只有白名单应用能上网），天气不通时先跑这个看断在哪一层 */
        TextView diag = Ui.text(c, "网络诊断", 14, Palette.TX, false);
        diag.setBackground(Ui.glass(12f, 0x0FFFFFFF, 0x28FFFFFF));
        diag.setPadding(18, 10, 18, 10);
        diag.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                showNetDiag();
            }
        });
        head.addView(diag, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                0, 12, 0, 0, 0));

        TextView close = Ui.text(c, "关闭", 14, Palette.TX, false);
        close.setBackground(Ui.glass(12f, 0x0FFFFFFF, 0x28FFFFFF));
        close.setPadding(18, 10, 18, 10);
        close.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                cityOverlay.setVisibility(GONE);
            }
        });
        head.addView(close, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                0, 12, 0, 0, 0));
        col.addView(head, Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(c);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout grid = Ui.col(c);
        sv.addView(grid, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        col.addView(sv, Ui.lpm(LayoutParams.MATCH_PARENT, 0, 1f, 0, 14, 0, 0));

        /* 自动定位 + 城市（6 列，够大点） */
        java.util.ArrayList<String[]> items = new java.util.ArrayList<String[]>();
        items.add(new String[]{"自动定位", "0"});
        for (String[] city : WeatherCities.LIST) items.add(city);

        final int cols = 6;
        for (int i = 0; i < items.size(); i += cols) {
            LinearLayout row = Ui.row(c);
            for (int j = 0; j < cols; j++) {
                int idx = i + j;
                if (idx < items.size()) {
                    row.addView(cityChip(c, items.get(idx)),
                            Ui.lpm(0, 40, 1f, j == 0 ? 0 : 8, 0, 0, 0));
                } else {
                    row.addView(Ui.spacer(c), Ui.lpm(0, 1, 1f, j == 0 ? 0 : 8, 0, 0, 0));
                }
            }
            grid.addView(row, Ui.lpm(LayoutParams.MATCH_PARENT, 40, 0, 0, i == 0 ? 0 : 8, 0, 0));
        }

        addView(scrim, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        cityOverlay = scrim;
        refreshCityChips();
    }

    /* ---------- 关于 / 更新记录（v2.0.2） ---------- */

    private String appVersionName() {
        try {
            PackageInfo pi = getContext().getPackageManager()
                    .getPackageInfo(getContext().getPackageName(), 0);
            return pi.versionName == null ? "?" : pi.versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    private int appVersionCode() {
        try {
            PackageInfo pi = getContext().getPackageManager()
                    .getPackageInfo(getContext().getPackageName(), 0);
            return pi.versionCode;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 设置页「查看更新记录」：浮层 + 滚动显示 APK 内置的 CHANGELOG。
     *
     * <p><b>v2.7.8：改成每次打开都重建、关闭就移除。</b>
     * 原来复用 {@code changelogOverlay} 实例（存在就 setVisibility(VISIBLE)），
     * 实测在 Activity 被重建后旧实例还挂在已销毁的视图树上，复用它就是 0×0 / 隐藏状态，
     * 用户看到的就是「点了没反应、里面空白」。重建一次的成本可以忽略。
     */
    private void showChangelog() {
        dismissChangelog();
        Context c = getContext();
        FrameLayout scrim = Ui.frame(c);
        /* v2.7.13：90% → 98%。原来底下的设置页还能透出来，跟正文抢视线；
         * 更新记录是"要读"的内容，给一块干净的底比透出壁纸重要。 */
        scrim.setBackgroundColor(0xFA05070A);
        scrim.setClickable(true);

        LinearLayout col = Ui.col(c);
        col.setPadding(36, 30, 36, 30);
        scrim.addView(col, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout head = Ui.row(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(c, "更新记录", 20, Palette.TX, true));
        TextView ver = Ui.text(c, "v" + appVersionName() + " (" + appVersionCode() + ")",
                12, Palette.TX, false);
        ver.setAlpha(0.55f);
        head.addView(ver, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                0, 12, 0, 0, 0));
        head.addView(Ui.spacer(c));

        TextView close = Ui.text(c, "关闭", 14, Palette.TX, false);
        close.setBackground(Ui.glass(12f, 0x0FFFFFFF, 0x28FFFFFF));
        close.setPadding(18, 10, 18, 10);
        close.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                dismissChangelog();
            }
        });
        head.addView(close);
        col.addView(head, Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(c);
        sv.setVerticalScrollBarEnabled(false);
        TextView text = Ui.text(c, readChangelog(), 13, Palette.TX, false);
        text.setLineSpacing(0, 1.45f);
        sv.addView(text, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        col.addView(sv, Ui.lpm(LayoutParams.MATCH_PARENT, 0, 1f, 0, 14, 0, 0));

        ViewGroup root = (host != null && host.overlayHost() != null)
                ? host.overlayHost() : this;
        root.addView(scrim, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        scrim.bringToFront();       // 压在顶栏 / Dock 之上
        changelogOverlay = scrim;
    }

    /** 关掉并**从视图树里移除**更新记录浮层（不留隐藏实例，避免下次复用到失效的视图）。 */
    private void dismissChangelog() {
        if (changelogOverlay == null) return;
        ViewParent pr = changelogOverlay.getParent();
        if (pr instanceof ViewGroup) ((ViewGroup) pr).removeView(changelogOverlay);
        changelogOverlay = null;
    }

    /** v2.7.5：调试用 —— 直接打开「更新记录」浮层（手机点击被系统吞掉）。 */
    public void showChangelogForDebug() {
        post(new Runnable() {
            public void run() {
                showChangelog();
            }
        });
    }

    /** 读取构建时打进 assets 的 changelog.txt；去掉 Markdown 标记便于车机阅读。 */
    private String readChangelog() {
        try {
            InputStream in = getContext().getAssets().open("changelog.txt");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            String s = new String(bo.toByteArray(), "UTF-8");
            s = s.replace("**", "").replace("`", "").replace("\r", "");
            s = s.replaceAll("(?m)^#{1,6}\\s*", "");
            s = s.replaceAll("(?m)^>\\s?", "");
            /* v2.7.13：Markdown 表格在车机上是一屏管道符（| # | 原因 | 证据 |），
             * 没法读。把分隔行整行删掉，数据行拆成「甲 · 乙 · 丙」，
             * 其余水平线也去掉 —— 只保留文字本身。 */
            s = s.replaceAll("(?m)^\\|?[\\s:|-]{6,}\\|?$", "");
            StringBuilder sb = new StringBuilder();
            for (String line : s.split("\n")) {
                String t = line.trim();
                if (t.startsWith("|") && t.endsWith("|") && t.length() > 2) {
                    String[] cells = t.substring(1, t.length() - 1).split("\\|");
                    StringBuilder row = new StringBuilder();
                    for (String cell : cells) {
                        String v = cell.trim();
                        if (v.length() == 0) continue;
                        if (row.length() > 0) row.append(" · ");
                        row.append(v);
                    }
                    if (row.length() > 0) {
                        sb.append("· ").append(row).append('\n');
                        continue;
                    }
                }
                if (t.matches("^-{3,}$")) continue;          // 水平线
                sb.append(line).append('\n');
            }
            s = sb.toString().replaceAll("\n{3,}", "\n\n");
            /* v2.7.4：4 个版本的小节比原来长，上限从 3 万提到 6 万字符。 */
            if (s.length() > 60000) {
                s = s.substring(0, 60000) + "\n\n…（更早记录见仓库 CHANGELOG.md）";
            }
            s = s.trim();
            if (s.length() < 20) {
                return "更新记录为空。\n\n说明：构建时没能读到仓库的 CHANGELOG.md，"
                        + "请重新构建一次（build.ps1 会把最近 4 个版本打进 APK）。";
            }
            return s;
        } catch (Throwable t) {
            return "暂无更新记录（构建时未打包 CHANGELOG）。\n\n"
                    + "技术原因：" + t.getClass().getSimpleName();
        }
    }

    /* ---------- 网络诊断 ---------- */

    private NetDiagOverlay diagOverlay;

    /**
     * 车机 TCU 是定向流量（只有白名单应用能上网），天气不通时靠这页判断
     * 是"按应用拦"还是"按域名拦"、断在哪一层。结果也会写进飞行日志。
     */
    private void showNetDiag() {
        if (diagOverlay != null) {
            diagOverlay.setVisibility(VISIBLE);
            return;
        }
        diagOverlay = new NetDiagOverlay(getContext(), new NetDiagOverlay.Listener() {
            public void onClose() {
                if (diagOverlay == null) return;
                ViewGroup p = (ViewGroup) diagOverlay.getParent();
                if (p != null) p.removeView(diagOverlay);
                diagOverlay = null;
            }

            public void onToast(String msg) {
                if (listener != null) listener.toast(msg);
            }
        });
        addView(diagOverlay, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    }

    private View cityChip(final Context c, final String[] item) {
        final TextView t = Ui.text(c, item[0], 14, Palette.TX, false);
        t.setGravity(Gravity.CENTER);
        t.setTag(item);
        t.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                int adcode = 0;
                try {
                    adcode = Integer.parseInt(item[1]);
                } catch (Throwable ignored) {
                }
                if (listener != null) {
                    listener.onWeatherCity(adcode, adcode == 0 ? "" : item[0]);
                }
                refreshCityChips();
            }
        });
        return t;
    }

    private void refreshCityChips() {
        if (cityOverlay == null || prefs == null) return;
        int cur = prefs.getWeatherManualAdcode();
        ViewGroup grid = (ViewGroup) ((ViewGroup) cityOverlay.getChildAt(0)).getChildAt(1);
        retintCityChips(grid, cur);
    }

    private void retintCityChips(View v, int cur) {
        if (v instanceof TextView && v.getTag() instanceof String[]) {
            String[] item = (String[]) v.getTag();
            int adcode = 0;
            try {
                adcode = Integer.parseInt(item[1]);
            } catch (Throwable ignored) {
            }
            boolean on = adcode == cur;
            ((TextView) v).setTextColor(on ? Palette.ACC : Palette.TX);
            v.setBackground(Ui.glass(13f, on ? 0x3D4DA3FF : Palette.CHIP_BG,
                    on ? Palette.ACC : Palette.CHIP_BD));
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) retintCityChips(g.getChildAt(i), cur);
        }
    }

    private View link(Context c, String key, String desc, final int which) {
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(2, 11, 2, 11);
        r.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                if (listener != null) listener.onOpenPage(which);
            }
        });
        LinearLayout texts = Ui.col(c);
        texts.addView(Ui.text(c, key, 14, Palette.TX, false));
        TextView d = Ui.text(c, desc, 11, Palette.TX, false);
        d.setAlpha(0.4f);
        texts.addView(d, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 0));
        r.addView(texts, Ui.lp(0, LayoutParams.WRAP_CONTENT, 1f));
        TextView arrow = Ui.text(c, "›", 18, Palette.TX, false);
        arrow.setAlpha(0.35f);
        r.addView(arrow);

        FrameLayout box = Ui.frame(c);
        box.addView(r, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        View line = new View(c);
        line.setBackgroundColor(0x12FFFFFF);
        box.addView(line, Ui.flpm(LayoutParams.MATCH_PARENT, 1, Gravity.BOTTOM, 0, 0, 0, 0));
        return box;
    }

    /* ---------------- v2.1.5：系统自检 ---------------- */

    /** 一行「名称 …… 状态」，返回右侧状态 TextView 供刷新。 */
    private TextView healthRow(Context c, LinearLayout parent, String key) {
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView k = Ui.text(c, key, 13, Palette.TX, false);
        k.setAlpha(0.85f);
        TextView v = Ui.text(c, "--", 13, Palette.TX2, true);
        row.addView(k, Ui.lpm(0, LayoutParams.WRAP_CONTENT, 1f, 0, 0, 12, 0));
        row.addView(v);
        parent.addView(row, Ui.lpm(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
                0, 0, 9, 0, 0));
        return v;
    }

    private static void setHealth(TextView v, String text, int color) {
        if (v == null) return;
        if (!text.equals(v.getText().toString())) v.setText(text);
        v.setTextColor(color);
    }

    private static boolean pkgInstalled(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 现场探一次并刷新全部行。不缓存结果——点开看到的必须是此刻的状态。 */
    private void refreshHealth() {
        Context c = getContext();
        if (c == null || healthBinder == null) return;
        DataHub hub = DataHub.get(c);

        Health.Item[] items = hub.healthSnapshot();
        for (int i = 0; i < items.length && i < healthBinder.length; i++) {
            Health.Item it = items[i];
            setHealth(healthBinder[i], it.stateText(),
                    it.ok() ? Palette.GRN : it.core ? Palette.RED : Palette.AMB);
        }

        /* 高德：装没装 + 最近一帧导航数据多久以前 */
        if (!pkgInstalled(c, "com.autonavi.amapauto")) {
            setHealth(healthAmap, "未安装", Palette.RED);
        } else {
            long age = hub.guide.updatedMs == 0 ? -1
                    : (SystemClock.elapsedRealtime() - hub.guide.updatedMs) / 1000;
            if (age < 0) {
                setHealth(healthAmap, "已安装 · 暂无数据", Palette.TX2);
            } else if (age < 60) {
                setHealth(healthAmap, "已安装 · " + age + " 秒前", Palette.GRN);
            } else {
                setHealth(healthAmap, "已安装 · " + (age / 60) + " 分钟前", Palette.AMB);
            }
        }

        /* 天气：城市 + 温度 + 数据年龄 */
        DataHub.Weather w = hub.weather;
        if (w.usable()) {
            long min = w.fetchedAtMs > 0
                    ? (System.currentTimeMillis() - w.fetchedAtMs) / 60000 : -1;
            String s = (w.city == null || w.city.length() == 0 ? "" : w.city + " ")
                    + w.temp + "°";
            if (min >= 0) s += " · " + min + " 分钟前";
            setHealth(healthWeather, s, min > 30 ? Palette.AMB : Palette.GRN);
        } else {
            setHealth(healthWeather, "不可用", Palette.AMB);
        }

        /* 网络 / 定位 / 日志 */
        DataHub.Conn conn = hub.conn;
        String net = conn.wifi ? "WiFi" : conn.hotspot ? "热点" : "无网络";
        if (conn.bluetooth) net += " · 蓝牙开";
        setHealth(healthNet, net, (conn.wifi || conn.hotspot) ? Palette.GRN : Palette.AMB);

        boolean pos = hub.carPos.valid();
        setHealth(healthGps, pos ? "已定位（高德）" : "无定位",
                pos ? Palette.GRN : Palette.TX2);

        boolean logOn = FlightLog.get(c.getApplicationContext()).isLogEnabled();
        setHealth(healthLog, logOn ? "已开启" : "已关闭",
                logOn ? Palette.GRN : Palette.TX2);
    }

    private View sys(Context c, String key, String desc, final String action) {
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(2, 11, 2, 11);
        r.setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                if (action == null) {
                    if (listener != null) listener.toast("行车视频需在系统设置里确认免责");
                    return;
                }
                try {
                    Intent i = new Intent(action);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    getContext().startActivity(i);
                } catch (Throwable t) {
                    if (listener != null) listener.toast("本机没有这个设置页");
                }
            }
        });
        LinearLayout texts = Ui.col(c);
        texts.addView(Ui.text(c, key, 14, Palette.TX, false));
        TextView d = Ui.text(c, desc, 11, Palette.TX, false);
        d.setAlpha(0.4f);
        texts.addView(d, Ui.lpm(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 0));
        r.addView(texts, Ui.lp(0, LayoutParams.WRAP_CONTENT, 1f));
        TextView arrow = Ui.text(c, "›", 18, Palette.TX, false);
        arrow.setAlpha(0.35f);
        r.addView(arrow);

        FrameLayout box = Ui.frame(c);
        box.addView(r, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        View line = new View(c);
        line.setBackgroundColor(0x12FFFFFF);
        box.addView(line, Ui.flpm(LayoutParams.MATCH_PARENT, 1, Gravity.BOTTOM, 0, 0, 0, 0));
        return box;
    }

    /** 离开页面时收起浮层（城市选择 / 网络诊断 / 车模编辑）。 */
    public void dismissOverlays() {
        dismissChangelog();
        dismissCarEditor();
        if (cityOverlay != null) cityOverlay.setVisibility(GONE);
        if (diagOverlay != null) {
            ViewGroup p = (ViewGroup) diagOverlay.getParent();
            if (p != null) p.removeView(diagOverlay);
            diagOverlay = null;
        }
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public void bind(Prefs p) {
        prefs = p;
        setToggleState(switches[0], p.getNavDim());
        setToggleState(switches[1], p.getNavInfoOn(0));
        setToggleState(switches[2], p.getNavInfoOn(1));
        setToggleState(switches[3], p.getHomeLock());
        refreshSwatches();
        refreshCityChips();
        refreshCarRow();
    }
}
