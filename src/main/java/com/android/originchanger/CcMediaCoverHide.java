package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 隐藏控制中心媒体卡的「空态音符」占位图，保留真实专辑封面。
 *
 * ══════════════════════════════════════════════════════════════
 * 目标 View（UI dump 实测）
 * ══════════════════════════════════════════════════════════════
 *   com.vivo.musicmixcard:id/siv_cover_img   [808,542]-[996,730]  188x188
 * 它同时承担两个角色：
 *   · 空态：XML 的 android:src + 代码里的 setImageResource(ic_cover_default)
 *           → 显示一个音符（就是要隐藏的那个）
 *   · 播放：setImageBitmap(真实封面)
 *
 * ══════════════════════════════════════════════════════════════
 * 代码路径（mmc 反编译实证）
 * ══════════════════════════════════════════════════════════════
 *   j2.B.h()  (restoreDefaultView)
 *     const v1, 0x7f080248          ← drawable/ic_cover_default
 *     invoke-virtual {v0, v1}, Landroid/widget/ImageView;->setImageResource(I)V
 *   j2.z (updateCoverBitmap)
 *     invoke-virtual {v2, v1}, Landroid/widget/ImageView;->setImageBitmap(Landroid/graphics/Bitmap;)V
 *
 * 所以只要盯住这两个 setter：
 *   · 设的是 ic_cover_default  → 清空图片 + INVISIBLE
 *   · 设的是真实 Bitmap      → VISIBLE，原样放行
 *
 * ══════════════════════════════════════════════════════════════
 * 隔离
 * ══════════════════════════════════════════════════════════════
 * 双重判定：
 *   1. 资源名必须是 com.vivo.musicmixcard:id/siv_cover_img
 *   2. 祖先链里必须有 ControlCenter / VivoQsMix（控制中心媒体容器）
 *      —— 通知栏的媒体卡（4x2）祖先不同，不会被误伤。
 */
final class CcMediaCoverHide {

    private static final String TAG = "CcMediaCoverHide";

    /** 目标 View 的资源名。 */
    private static final String ID_COVER = "com.vivo.musicmixcard:id/siv_cover_img";

    /** 占位音符 drawable 名。 */
    private static final String NAME_COVER_DEFAULT = "ic_cover_default";

    /** 占位底填充色：取自 ic_cover_default.xml 的第一个 path（#26ebebeb）。 */
    private static final int COVER_BG = 0x26EBEBEB;

    /**
     * 占位底圆角（dp）。
     *
     * 实测参考（同一测量方法，1 像素 1 字符的轮廓图）：
     *   系统自带占位图   dx=46 @ dy=0，dx=0 @ dy≈42  → 圆角 ≈46px（11.5dp）
     *   播放态专辑封面   dx=48 @ dy=0，dx=0 @ dy≈54  → 圆角 ≈54px（13.5dp）
     * 用户要求按 iOS 风格再加大 → G2 超椭圆（n=2.8）+ 24dp。
     */
    private static final float CORNER_DP = 12f;

    /** G2 超椭圆指数。n=2.0 为普通圆形圆角（实测播放态封面 n=2.00，R=12.1dp）。 */
    private static final float G2_N = 2.0f;

    /** 控制中心媒体容器的祖先关键字。 */
    private static final String[] CC_FRAMES = {
            "ControlCenterMusicMix",
            "VivoQsMixMusic",
            "VivoQsMix",
    };

    /** 防止在 hook 内部再次触发自己。 */
    private static final ThreadLocal<Boolean> BUSY = new ThreadLocal<>();

    private static int hiddenCount;
    private static int shownCount;

    private CcMediaCoverHide() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        try {
            Class<?> ivCls = Class.forName("android.widget.ImageView", false, cl);

            // ① setImageResource(int)：占位图 → 隐藏
            Method setRes = ivCls.getDeclaredMethod("setImageResource", int.class);
            setRes.setAccessible(true);
            xposed.hook(setRes).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        if (isTarget(chain.getThisObject())) {
                            ImageView iv = (ImageView) chain.getThisObject();
                            Object resId = chain.getArg(0);
                            if (resId instanceof Integer && isPlaceholder(iv, (Integer) resId)) {
                                applyEmptyCover(iv);
                                return null;    // 跳过原调用，不画音符
                            }
                            show(iv);
                        }
                    } catch (Throwable t) {
                        Safety.fail("cover-hide-setres", t);
                    }
                    return chain.proceed();
                }
            });

            // ② setImageBitmap(Bitmap)：真实封面 → 显示
            Method setBmp = ivCls.getDeclaredMethod("setImageBitmap",
                    android.graphics.Bitmap.class);
            setBmp.setAccessible(true);
            xposed.hook(setBmp).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        if (isTarget(chain.getThisObject())) {
                            Object bmp = chain.getArg(0);
                            if (bmp == null) applyEmptyCover((ImageView) chain.getThisObject());
                            else show((ImageView) chain.getThisObject());
                        }
                    } catch (Throwable t) {
                        Safety.fail("cover-hide-setbmp", t);
                    }
                    return chain.proceed();
                }
            });

            // ③ setImageDrawable(Drawable)：兜底（占位图也可能走这条路）
            Method setDrw = ivCls.getDeclaredMethod("setImageDrawable", Drawable.class);
            setDrw.setAccessible(true);
            xposed.hook(setDrw).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        if (isTarget(chain.getThisObject())) {
                            ImageView iv = (ImageView) chain.getThisObject();
                            Object d = chain.getArg(0);
                            if (d == null) {
                                applyEmptyCover(iv);
                            } else if (isPlaceholderDrawable(iv, (Drawable) d)) {
                                applyEmptyCover(iv);
                                return null;
                            } else {
                                show(iv);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("cover-hide-setdrw", t);
                    }
                    return chain.proceed();
                }
            });

            // ④ onAttachedToWindow：XML 里 android:src 直接是占位图的情况
            Method attach = Class.forName("android.view.View", false, cl)
                    .getDeclaredMethod("onAttachedToWindow");
            attach.setAccessible(true);
            xposed.hook(attach).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof ImageView && isTarget(self)) {
                            ImageView iv = (ImageView) self;
                            Drawable d = iv.getDrawable();
                            if (d == null || isPlaceholderDrawable(iv, d)) {
                                applyEmptyCover(iv);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("cover-hide-attach", t);
                    }
                    return r;
                }
            });

            sink.log(Log.INFO, TAG, "installed, hide empty-state note in control center");
            markText("installed", "ok");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    /** 是不是媒体卡的封面 View。 */
    private static boolean isTarget(Object o) {
        if (!(o instanceof ImageView)) return false;
        ImageView iv = (ImageView) o;
        try {
            int id = iv.getId();
            if (id == View.NO_ID) return false;
            String name = iv.getResources().getResourceName(id);
            if (name == null || !ID_COVER.equals(name)) return false;
            return inControlCenter(iv);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 祖先链里有没有控制中心媒体容器。 */
    private static boolean inControlCenter(View v) {
        View cur = v;
        int guard = 0;
        while (cur != null && guard++ < 12) {
            String n = cur.getClass().getName();
            for (String k : CC_FRAMES) {
                if (n.contains(k)) return true;
            }
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return false;
    }

    /** 资源 id 是不是 ic_cover_default。 */
    private static boolean isPlaceholder(ImageView iv, int resId) {
        try {
            String name = iv.getResources().getResourceName(resId);
            return name != null && name.contains(NAME_COVER_DEFAULT);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * drawable 是不是占位音符。
     *
     * 实证依据：mmc 的 res/drawable/ic_cover_default.xml 是 **VectorDrawable**
     * （一段音符 path + 44dp 圆角底），而真实封面一律来自 setImageBitmap
     * → BitmapDrawable。所以「是矢量」即「是占位音符」，判据精确。
     */
    private static boolean isPlaceholderDrawable(ImageView iv, Drawable d) {
        if (d == null) return true;
        return d instanceof android.graphics.drawable.VectorDrawable;
    }

    /**
     * 空态：保留圆角方块底，只去掉里面的音符。
     *
     * 依据（mmc 资源实证）：
     *   ic_cover_default.xml 是一个 VectorDrawable，里面**同时**画了
     *     ① 底色 #26ebebeb（圆角方块）
     *     ② 音符 path（要隐藏的那个）
     *   layout: siv_cover_img 用 app:shapeAppearanceOverlay="@style/CoverCorner2x2"
     *   styles: CoverCorner2x2 = cornerFamily=rounded, cornerSize=@dimen/dp_13
     *
     * 所以不能把 drawable 置空（会把底也一起去掉），
     * 而是换成一个「只有底、没有音符」的 G2 超椭圆（iOS squircle）。
     */
    private static void applyEmptyCover(ImageView iv) {
        if (Boolean.TRUE.equals(BUSY.get())) return;
        BUSY.set(Boolean.TRUE);
        try {
            float density = iv.getResources().getDisplayMetrics().density;
            float corner = CORNER_DP * (density > 0 ? density : 4f);
            iv.setImageDrawable(new SquircleDrawable(corner, COVER_BG));
            iv.setVisibility(View.VISIBLE);     // 底要留着
            shiftCover(iv, density);            // 下移/右移 1dp，与右上按钮上边距对齐
            if (hiddenCount++ < 10) {
                markText("empty-" + hiddenCount,
                        "size=" + iv.getWidth() + "x" + iv.getHeight()
                                + " corner=" + corner + "px (" + CORNER_DP + "dp)"
                                + " n=" + G2_N
                                + " color=#" + Integer.toHexString(COVER_BG));
            }
        } catch (Throwable t) {
            Safety.fail("cover-empty", t);
        } finally {
            BUSY.set(Boolean.FALSE);
        }
    }

    /**
     * 把占位块下移 + 右移各 1dp，使其与右上按钮（iv_right_icon，14dp）的上边距完全对齐。
     * 布局 XML 里 siv_cover_img 是 layout_marginTop=13dp / layout_marginStart=13dp，
     * 按钮是 layout_marginTop=14dp，所以各 +1dp 即可让两者顶边距相等。
     */
    private static void shiftCover(ImageView iv, float density) {
        try {
            android.view.ViewGroup.LayoutParams lp = iv.getLayoutParams();
            if (lp == null) return;
            int dp = (int) (density > 0 ? density : 4f);
            boolean changed = false;
            if (lp instanceof android.widget.RelativeLayout.LayoutParams) {
                android.widget.RelativeLayout.LayoutParams rlp =
                        (android.widget.RelativeLayout.LayoutParams) lp;
                if (rlp.topMargin < 14 * dp) {
                    rlp.topMargin = 14 * dp;
                    changed = true;
                }
                if (rlp.getMarginStart() < 14 * dp) {
                    rlp.setMarginStart(14 * dp);
                    changed = true;
                }
            }
            if (changed) {
                iv.setLayoutParams(lp);
                iv.requestLayout();
                markText("shift-" + (hiddenCount > 0 ? hiddenCount : 1),
                        "top=" + (14 * dp) + "px start=" + (14 * dp) + "px");
            }
        } catch (Throwable t) {
            Safety.fail("cover-shift", t);
        }
    }

    /**
     * G2 超椭圆填充（iOS squircle）。
     *
     *   x = sign(cosθ)·|cosθ|^(2/n)
     *   y = sign(sinθ)·|sinθ|^(2/n)
     *
     * n=2 退化成普通圆角矩形；n 越大越接近直角但过渡更连续。
     */
    static final class SquircleDrawable extends android.graphics.drawable.Drawable {
        private final float mRadius;
        private final int mColor;
        private final android.graphics.Paint mPaint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();
        private final RectF mRect = new RectF();

        SquircleDrawable(float radius, int color) {
            mRadius = radius;
            mColor = color;
            mPaint.setColor(color);
            mPaint.setStyle(android.graphics.Paint.Style.FILL);
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            mRect.set(b);
            buildPath(mPath, mRect, mRadius, G2_N);
            canvas.drawPath(mPath, mPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            mPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter cf) {
            mPaint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    /** 构建超椭圆 Path（四角各 24 段）。 */
    private static void buildPath(Path path, RectF r, float radius, float n) {
        path.reset();
        float maxR = Math.min(r.width(), r.height()) / 2f;
        float rad = Math.min(radius, maxR);
        if (rad <= 0.5f) {
            path.addRect(r, Path.Direction.CW);
            return;
        }
        float exp = 2f / n;
        float l = r.left, t = r.top, rr = r.right, b = r.bottom;

        path.moveTo(l + rad, t);
        path.lineTo(rr - rad, t);
        corner(path, rr - rad, t + rad, rad, exp, -90f);   // 右上
        path.lineTo(rr, b - rad);
        corner(path, rr - rad, b - rad, rad, exp, 0f);     // 右下
        path.lineTo(l + rad, b);
        corner(path, l + rad, b - rad, rad, exp, 90f);     // 左下
        path.lineTo(l, t + rad);
        corner(path, l + rad, t + rad, rad, exp, 180f);    // 左上
        path.close();
    }

    private static void corner(Path path, float cx, float cy, float rad,
                               float exp, float startDeg) {
        final int STEPS = 24;
        for (int i = 1; i <= STEPS; i++) {
            double deg = startDeg + (i * 90.0 / STEPS);
            double a = Math.toRadians(deg);
            double c = Math.cos(a), s = Math.sin(a);
            float x = cx + rad * (float) (Math.signum(c) * Math.pow(Math.abs(c), exp));
            float y = cy + rad * (float) (Math.signum(s) * Math.pow(Math.abs(s), exp));
            path.lineTo(x, y);
        }
    }

    /** 显示：有真实封面时恢复。 */
    private static void show(ImageView iv) {
        if (Boolean.TRUE.equals(BUSY.get())) return;
        try {
            if (iv.getVisibility() != View.VISIBLE) {
                iv.setVisibility(View.VISIBLE);
                if (shownCount++ < 10) {
                    markText("show-" + shownCount,
                            "size=" + iv.getWidth() + "x" + iv.getHeight());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.coverhide-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
