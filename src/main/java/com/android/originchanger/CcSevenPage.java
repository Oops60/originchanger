package com.android.originchanger;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 七合一控制中心页（page 2）。
 *
 * 逐行复刻自 com.haitai.hidecelltype QsToolbar.buildSeven() / sevenTile()：
 *   panelW = 1160/1440 * W
 *   gap    = 56/1160 * panelW
 *   half   = (panelW - gap) / 2
 *   tileH  = 220/1028 * panelW
 *   顶部留白 = 17/96 * H，底部 0.04H
 *
 * 磁贴（sevenTile）：
 *   背景 0x33FFFFFF，圆角 = 方形 ? half*0.2029 : tileH/2
 *   图标底盘：圆，关 0x26FFFFFF；开 = 飞行 0xffff9500 / 热点·移动数据 0xff22c55e / 其余 0xff3b82f6
 *   底盘直径 px1028(rowW, 130)，方形贴 leftMargin=topMargin=44，整宽贴 leftMargin=44 + 垂直居中
 *   图标：SEVEN_B64 的 PNG（spec 0..6），蓝牙用 SystemUI 的 vd_bluetooth
 *   主文字 15sp 粗白，副文字 14sp 粗 0xB3FFFFFF（打开/关闭），左 margin 方形 58 / 整宽 201，右 44，下 55
 *
 * 开关直接调系统 API（MiniHub 已有实现），不走 vivo 磁贴。
 */
final class CcSevenPage {

    /** 七合一的 7 个 spec：WLAN / 个人热点 / 移动数据 / 定位服务 / 飞行模式 / 勿扰模式 / 蓝牙。 */
    static final int[] SPECS = {0, 1, 2, 3, 4, 5, 7};
    private static final String[] NAMES = {
            "WLAN", "个人热点", "移动数据", "定位服务", "飞行模式", "勿扰模式", "蓝牙"};
    /** spec 0..6 对应 seven0..six6 资源（spec 7 蓝牙走 SystemUI 的 vd_bluetooth）。 */
    private static final int[] RES = {
            R.drawable.seven0, R.drawable.seven1, R.drawable.seven2,
            R.drawable.seven3, R.drawable.seven4, R.drawable.seven5,
            R.drawable.seven6, 0};

    private static final int COL_OFF = 0x26FFFFFF;
    private static final int COL_AIRPLANE = 0xffff9500;
    private static final int COL_GREEN = 0xff22c55e;
    private static final int COL_BLUE = 0xff3b82f6;

    /** 每个面板自己的磁贴表：第三页与长按连接区弹出的面板互不干扰。 */
    private static final java.util.WeakHashMap<FrameLayout, List<Tile>> sPanelTiles =
            new java.util.WeakHashMap<>();
    private static final java.util.WeakHashMap<FrameLayout, int[]> sPanelLastSize =
            new java.util.WeakHashMap<>();
    private static Context sModCtx;

    private CcSevenPage() {}

    static FrameLayout build(final Context ctx) {
        final FrameLayout panel = new FrameLayout(ctx);
        panel.setClickable(true);
        panel.setBackground(null);
        sPanelTiles.put(panel, new ArrayList<Tile>());
        sPanelLastSize.put(panel, new int[]{-1, -1});
        panel.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                int w = r - l, h = b - t;
                if (w <= 0 || h <= 0) return;
                int[] last = sPanelLastSize.get(panel);
                if (panel.getChildCount() > 0 && last != null
                        && w == last[0] && h == last[1]) return;
                if (last != null) { last[0] = w; last[1] = h; }
                buildInto(panel, ctx, w, h);
            }
        });
        return panel;
    }

    static void refresh(Context ctx) {
        for (List<Tile> tiles : sPanelTiles.values()) {
            for (int i = 0; i < tiles.size(); i++) refreshOne(ctx, tiles.get(i));
        }
    }

    /** 只刷新某一个面板（第三页面板或长按弹出的面板各自一份）。 */
    static void refreshPanel(Context ctx, FrameLayout panel) {
        List<Tile> tiles = sPanelTiles.get(panel);
        if (tiles == null) return;
        for (int i = 0; i < tiles.size(); i++) refreshOne(ctx, tiles.get(i));
    }

    private static void buildInto(FrameLayout panel, Context ctx, int W, int H) {
        panel.removeAllViews();
        List<Tile> tiles = sPanelTiles.get(panel);
        if (tiles == null) {
            tiles = new ArrayList<Tile>();
            sPanelTiles.put(panel, tiles);
        }
        tiles.clear();
        modCtx(ctx);

        int panelW = Math.round((1160f / 1440f) * W);
        int gap = Math.max(1, Math.round(panelW * (56f / 1160f)));
        int half = Math.max(1, Math.round((panelW - gap) * 0.5f));
        int rowW = half * 2 + gap;
        int tileH = px1028(rowW, 220);
        int padX = Math.max(0, (W - rowW) / 2);

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setClipChildren(false);
        col.setClipToPadding(false);
        col.setPadding(padX, Math.round((17f / 96f) * H), padX, Math.round(H * 0.04f));

        // 第 1 个：整宽
        View t0 = tile(ctx, tiles, 0, SPECS[0], false, rowW, tileH, half);
        col.addView(t0, new LinearLayout.LayoutParams(rowW, tileH));

        // 参考图结构：2 行方形（共 4 个），余下项目整宽排列。
        int index = 1;
        int squareCount = 0;
        while (index < SPECS.length) {
            int remaining = SPECS.length - index;
            if (squareCount < 4 && remaining >= 2 && (remaining > 2 || squareCount == 0)) {
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setClipChildren(false);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(rowW, half);
                rlp.topMargin = gap;
                for (int j = 0; j < 2; j++) {
                    int tileIndex = index + j;
                    View t = tile(ctx, tiles, tileIndex, SPECS[tileIndex], true, rowW, tileH, half);
                    LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(half, half);
                    if (j == 1) tlp.leftMargin = gap;
                    row.addView(t, tlp);
                }
                col.addView(row, rlp);
                index += 2;
                squareCount += 2;
            } else {
                LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(rowW, tileH);
                flp.topMargin = gap;
                col.addView(tile(ctx, tiles, index, SPECS[index], false, rowW, tileH, half), flp);
                index++;
            }
        }

        panel.addView(col, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private static View tile(final Context ctx, final List<Tile> tiles,
                             final int index, final int spec,
                             final boolean square, final int rowW, final int tileH, final int half) {
        final Tile t = new Tile();
        t.index = index;
        t.spec = spec;
        t.square = square;
        t.rowW = rowW;

        final FrameLayout card = new FrameLayout(ctx);
        card.setClickable(true);
        // 长条卡用胶囊形 tileH/2（≈124px），这是 iOS 控制中心长条控件的观感；
        // 方形卡保持 0.2029*half（≈112px），与音乐页 0.08*W（115px）接近。
        float radius = square ? half * 0.2029f : tileH / 2f;
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(0x33FFFFFF);
        bg.setCornerRadius(radius);
        card.setBackground(bg);
        if (CcGlass.apply(ctx, card, radius)) card.setBackground(null);
        t.card = card;

        // 图标底盘
        final int discSize = px1028(rowW, 130);
        final FrameLayout disc = new FrameLayout(ctx);
        disc.setClipChildren(false);
        disc.setClipToPadding(false);
        final View plate = new View(ctx);
        GradientDrawable pg = new GradientDrawable();
        pg.setShape(GradientDrawable.OVAL);
        pg.setColor(COL_OFF);
        plate.setBackground(pg);
        disc.addView(plate, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        t.plate = plate;

        final ImageView icon = new ImageView(ctx);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setClickable(false);
        if (spec == 7) {
            int pad = Math.round(discSize * 0.19f);
            icon.setPadding(pad, pad, pad, pad);
        }
        disc.addView(icon, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        t.icon = icon;

        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(discSize, discSize);
        dlp.gravity = square ? (Gravity.TOP | Gravity.LEFT) : (Gravity.CENTER_VERTICAL | Gravity.LEFT);
        dlp.leftMargin = px1028(rowW, 44);
        if (square) dlp.topMargin = px1028(rowW, 44);
        card.addView(disc, dlp);

        // 文字块
        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(ctx);
        label.setText(NAMES[index]);
        label.setTextSize(15);
        label.setTextColor(0xFFFFFFFF);
        label.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        label.setGravity(Gravity.LEFT);
        label.setClickable(false);
        texts.addView(label, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout secRow = new LinearLayout(ctx);
        secRow.setOrientation(LinearLayout.HORIZONTAL);
        secRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView sec = new TextView(ctx);
        sec.setTextSize(14);
        sec.setTextColor(0xB3FFFFFF);
        sec.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        sec.setGravity(Gravity.LEFT);
        sec.setClickable(false);
        secRow.addView(sec, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView chev = new TextView(ctx);
        chev.setText("\u203A");
        chev.setTextSize(14);
        chev.setTextColor(0xB3FFFFFF);
        chev.setVisibility(View.GONE);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = Math.round(ctx.getResources().getDisplayMetrics().density * 5f);
        secRow.addView(chev, clp);
        texts.addView(secRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        tlp.gravity = square ? (Gravity.BOTTOM | Gravity.LEFT) : (Gravity.CENTER_VERTICAL | Gravity.LEFT);
        tlp.leftMargin = px1028(rowW, square ? 58 : 201);
        tlp.rightMargin = px1028(rowW, 44);
        tlp.bottomMargin = square ? px1028(rowW, 55) : 0;
        card.addView(texts, tlp);

        t.label = label;
        t.secondary = sec;
        t.chevron = chev;

        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean on = state(ctx, spec);
                toggle(ctx, spec, !on);
                refresh(ctx);
                card.postDelayed(new Runnable() {
                    @Override public void run() { refresh(ctx); }
                }, 600L);
            }
        });
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                try { v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignored) {}
                return true;
            }
        });

        tiles.add(t);
        refreshOne(ctx, t);
        return card;
    }

    private static void refreshOne(Context ctx, Tile t) {
        boolean on = state(ctx, t.spec);
        try {
            int col = on ? discColor(t.spec) : COL_OFF;
            GradientDrawable pg = new GradientDrawable();
            pg.setShape(GradientDrawable.OVAL);
            pg.setColor(col);
            t.plate.setBackground(pg);

            Drawable d = icon(t.spec, on);
            if (d != null) {
                t.icon.setImageDrawable(d);
                if (t.spec == 7) {
                    t.icon.setColorFilter(0xFFFFFFFF, android.graphics.PorterDuff.Mode.SRC_IN);
                }
            }
            boolean dual = t.spec == 0 || t.spec == 1 || t.spec == 2 || t.spec == 5 || t.spec == 7;
            String txt = on ? "打开" : "关闭";
            t.secondary.setText(txt);
            t.chevron.setVisibility(t.square && dual ? View.VISIBLE : View.GONE);
            t.label.setTextColor(0xFFFFFFFF);
        } catch (Throwable ignored) {}
    }

    private static int discColor(int spec) {
        if (spec == 4) return COL_AIRPLANE;
        if (spec == 1 || spec == 2) return COL_GREEN;
        return COL_BLUE;
    }

    private static Drawable icon(int spec, boolean on) {
        try {
            Context m = sModCtx;
            if (m == null) return null;
            if (spec >= 0 && spec < RES.length && RES[spec] != 0) {
                return m.getResources().getDrawable(RES[spec], m.getTheme());
            }
            // 蓝牙：SystemUI 的 vd_bluetooth
            Context sc = m.createPackageContext("com.android.systemui", 2);
            Resources r = sc.getResources();
            int id = r.getIdentifier("vd_bluetooth", "drawable", "com.android.systemui");
            if (id != 0) {
                Drawable d = r.getDrawable(id, null);
                if (d != null) return d.mutate();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean state(Context ctx, int spec) {
        if (spec == 5) {
            try {
                return Settings.Global.getInt(ctx.getContentResolver(), "zen_mode", 0) != 0;
            } catch (Throwable t) {
                return false;
            }
        }
        int id = tileId(spec);
        if (id < 0) return false;
        return MiniHub.readRealState(ctx, id);
    }

    private static void toggle(Context ctx, int spec, boolean on) {
        if (spec == 5) {
            try {
                Settings.Global.putInt(ctx.getContentResolver(), "zen_mode", on ? 1 : 0);
            } catch (Throwable ignored) {}
            return;
        }
        int id = tileId(spec);
        if (id < 0) return;
        MiniHub.toggleRealState(ctx, id, on);
    }

    /** spec → MiniHub 的 tileId。 */
    private static int tileId(int spec) {
        switch (spec) {
            case 0: return 1;   // WLAN
            case 1: return 4;   // 个人热点
            case 2: return 3;   // 移动数据
            case 3: return 5;   // 定位服务
            case 4: return 0;   // 飞行模式
            case 7: return 2;   // 蓝牙
            default: return -1;
        }
    }

    static Context modCtx(Context ctx) {
        if (sModCtx != null) return sModCtx;
        try {
            sModCtx = ctx.createPackageContext("com.android.originchanger",
                    Context.CONTEXT_IGNORE_SECURITY | Context.CONTEXT_INCLUDE_CODE);
        } catch (Throwable ignored) {}
        return sModCtx;
    }

    static int px1028(int ref, int v) {
        return Math.max(1, Math.round(ref * v / 1028f));
    }

    private static final class Tile {
        int index;
        int spec;
        boolean square;
        int rowW;
        FrameLayout card;
        View plate;
        ImageView icon;
        TextView label;
        TextView secondary;
        TextView chevron;
    }
}
