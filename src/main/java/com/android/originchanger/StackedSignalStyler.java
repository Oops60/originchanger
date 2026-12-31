package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;

/**
 * 堆叠信号（双卡）自绘 —— 贴着系统规则接管，不做暴力替换。
 *
 * 背景：2026-12-28 系统更新后，状态栏多了一套原生堆叠信号视图
 *   com.vivo.systemui.statusbar.pipeline.mobile.ui.view.StackedStatusBarMobileView
 *   里面两个 VivoMobileSignal（vivo_stacked_mobile_row1 / row2）叠在同一个
 *   FrameLayout 里，靠 drawable 自己把「上排」画在 0..8.5dp、「下排」画在
 *   9.8..12dp —— 上排 8.5dp、下排只有 2.2dp，极度不对称，看着很丑。
 *
 * 本类只替换这两个 row 的 drawable（不改任何布局 / 宽度 / 槽位）：
 *   · 画布尺寸严格等于原生 15×12dp，ImageView 的 wrap_content 尺寸不变
 *     → 右侧 Wi-Fi 图标位置不动，不会出现老 StackedBarsDrawable 那种
 *       「预留 158px 给 5G/wifi，实际只用 75px」造成的大间隙。
 *   · 双卡：上排画在 0..5.4dp、下排画在 6.6..12dp（对称，中间 1.2dp 缝）。
 *   · 单卡 / 虚拟卡：整块 0..12dp 画满。
 *   · 条宽 2.2dp / 间距 4.0dp / 未点亮条 26% 透明度 —— 与原生同一套量纲。
 *
 * 入口：hook VivoMobileSignal.applyLevelInternal()（所有 stacked setter 都走它）
 *   和 refreshStackedForTheme()（换主题时系统会重设资源图）。
 */
final class StackedSignalStyler {

    private static final String TAG = "OriginChanger";
    private static final String CLS_SIGNAL = "com.vivo.systemui.statusbar.network.VivoMobileSignal";

    /** 总开关 */
    private static final boolean ENABLED = true;

    /* ---- 几何（dp）---- */
    private static final float VIEW_W_DP = 15f;
    private static final float VIEW_H_DP = 12f;
    private static final float BAR_W_DP = 2.2f;
    private static final float PITCH_DP = 4.0f;
    private static final float X0_DP = 0.395f;
    private static final float ROW_GAP_DP = 1.2f;
    private static final float INACTIVE_ALPHA = 0.26f;
    /** 4 根条的高度占比（取自原生：3.2 / 4.9 / 6.5 / 8.5） */
    private static final float[] FRAC = {0.376f, 0.576f, 0.765f, 1.0f};

    static final int MODE_SINGLE = 0;
    static final int MODE_TOP = 1;
    static final int MODE_BOTTOM = 2;

    private static final Map<View, BarsDrawable> OURS = new IdentityHashMap<>();

    private static Field fIsStacked, fIsSingle, fIsVirtual, fDisplayLevel, fSlot;

    static void install(XposedInterface xposed, ClassLoader cl, SignalStyler.LogSink sink) {
        if (!ENABLED) return;
        try {
            Class<?> cls = Class.forName(CLS_SIGNAL, false, cl);
            fIsStacked = field(cls, "mIsStacked");
            fIsSingle = field(cls, "mIsStackedSingle");
            fIsVirtual = field(cls, "mIsStackedVirtual");
            fDisplayLevel = field(cls, "mDisplayLevel");
            fSlot = field(cls, "mSlotIndex");

            Method apply = cls.getDeclaredMethod("applyLevelInternal");
            xposed.hook(apply).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        onApplied(chain.getThisObject(), sink);
                    } catch (Throwable t) {
                        Safety.fail("stacked-signal", t);
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked " + CLS_SIGNAL + ".applyLevelInternal (stacked)");

            try {
                Method theme = cls.getDeclaredMethod("refreshStackedForTheme");
                xposed.hook(theme).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object result = chain.proceed();
                        try {
                            onApplied(chain.getThisObject(), sink);
                        } catch (Throwable t) {
                            Safety.fail("stacked-signal-theme", t);
                        }
                        return result;
                    }
                });
                sink.log(Log.INFO, TAG, "hooked " + CLS_SIGNAL + ".refreshStackedForTheme (stacked)");
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "stacked signal hook skip: " + t);
        }
    }

    private static Field field(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean bool(Field f, Object self) {
        try {
            return f != null && f.getBoolean(self);
        } catch (Throwable t) {
            return false;
        }
    }

    private static int integer(Field f, Object self) {
        try {
            return f == null ? 0 : f.getInt(self);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 该 row 在 vivo_stacked_mobile_rows 里的下标：0 = 上排，1 = 下排 */
    private static int rowIndex(View v) {
        try {
            Object p = v.getParent();
            if (p instanceof ViewGroup) {
                return ((ViewGroup) p).indexOfChild(v);
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static void onApplied(Object self, SignalStyler.LogSink sink) {
        if (!(self instanceof ImageView)) return;
        ImageView iv = (ImageView) self;

        boolean stacked = bool(fIsStacked, self);
        boolean single = bool(fIsSingle, self);
        boolean virt = bool(fIsVirtual, self);
        if (!stacked && !single && !virt) return;   // 普通信号走旧链路，不插手

        int level = integer(fDisplayLevel, self);
        int mode;
        if (single || virt) {
            mode = MODE_SINGLE;
        } else {
            mode = rowIndex(iv) == 0 ? MODE_TOP : MODE_BOTTOM;
        }

        float density = iv.getResources().getDisplayMetrics().density;
        BarsDrawable d = OURS.get(iv);
        if (d == null) {
            d = new BarsDrawable(mode, level, density);
            OURS.put(iv, d);
        } else {
            d.mode = mode;
            d.level = level;
            d.density = density;
        }

        int c = StatusBarColor.resolve(iv);
        if (c == 0) c = sampleColor(iv.getDrawable());
        d.color = c;

        iv.setImageDrawable(d);
    }

    /** 从系统刚设进来的 drawable 采一个真实颜色（主题深/浅色） */
    private static int sampleColor(Drawable src) {
        if (src == null) return Color.WHITE;
        try {
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    16, 16, android.graphics.Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Rect old = new Rect(src.getBounds());
            src.setBounds(0, 0, 16, 16);
            src.draw(c);
            src.setBounds(old);
            int best = 0, bestA = 0;
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    int p = bmp.getPixel(x, y);
                    int a = (p >>> 24) & 0xff;
                    if (a > bestA) {
                        bestA = a;
                        best = p;
                    }
                }
            }
            bmp.recycle();
            if (bestA > 0) return best | 0xff000000;
        } catch (Throwable ignored) {
        }
        return Color.WHITE;
    }

    /** 4 根圆头竖条，画布 = 原生 15×12dp 槽位 */
    private static final class BarsDrawable extends Drawable {
        int mode;
        int level;
        int color = Color.WHITE;
        float density;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        BarsDrawable(int mode, int level, float density) {
            this.mode = mode;
            this.level = level;
            this.density = density;
        }

        @Override
        public int getIntrinsicWidth() {
            return Math.round(VIEW_W_DP * density);
        }

        @Override
        public int getIntrinsicHeight() {
            return Math.round(VIEW_H_DP * density);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            float boxW = VIEW_W_DP * density;
            float boxH = VIEW_H_DP * density;
            float s = Math.min(b.width() / boxW, b.height() / boxH);
            float ox = b.left + (b.width() - boxW * s) / 2f;
            float oy = b.top + (b.height() - boxH * s) / 2f;

            float rowH = (VIEW_H_DP - ROW_GAP_DP) / 2f;
            float topY, bottomY;
            if (mode == MODE_TOP) {
                topY = 0f;
                bottomY = rowH;
            } else if (mode == MODE_BOTTOM) {
                topY = VIEW_H_DP - rowH;
                bottomY = VIEW_H_DP;
            } else {
                topY = 0f;
                bottomY = VIEW_H_DP;
            }
            float span = bottomY - topY;
            float rad = BAR_W_DP / 2f;

            for (int i = 0; i < 4; i++) {
                float h = span * FRAC[i];
                float x = X0_DP + i * PITCH_DP;
                rect.set(ox + x * s, oy + (bottomY - h) * s,
                        ox + (x + BAR_W_DP) * s, oy + bottomY * s);
                paint.setColor(color);
                boolean lit = i < level;
                paint.setAlpha(lit ? 255 : Math.round(255 * INACTIVE_ALPHA));
                canvas.drawRoundRect(rect, rad * s, rad * s, paint);
            }
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
