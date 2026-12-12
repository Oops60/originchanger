package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;

import io.github.libxposed.api.XposedInterface;

/**
 * 2026-12-12 用户要求：控制中心「2x2 媒体卡」内部排版改成 iOS 风格。
 *
 * ==================================================================
 * 铁律：卡片外框尺寸不变，只动里面的东西
 * ==================================================================
 *  用户原话：「整个 2x2 控件大小不变，变里面的东西排版就行」。
 *  所以这里**绝不碰 media_parent / media_parent_panel 的宽高**，
 *  只调整其子节点的 LayoutParams。
 *
 * ==================================================================
 * 参考图 → 目标比例（以卡片自身宽高为基准，避免被密度差异坑）
 * ==================================================================
 *  参考截图卡片实测：x 424..954（宽 530）、y 486..1010（高 524），
 *  换算到设备后与原生卡 528x562 基本同尺寸，故按「比例」而非「像素」映射。
 *
 *  卡片内元素实测（相对卡片左上角，参考图坐标）：
 *    封面      x  51..231   y  46..229
 *    投屏图标   x 381..441   y  87..146   → 中心 (411,116)
 *    标题      x  59..248   y 289..334   → 字高 45
 *    上一个     x  79..157   y 418..463   → 中心 x=118
 *    播放      x 235..305   y 402..480   → 中心 x=270
 *    下一个     x 374..452   y 418..463   → 中心 x=413
 *
 *  原生实测（卡片 528x562）：
 *    投屏中心 x=449（应 409）   标题左 36（应 59）
 *    上一个中心 x=86（应 118）  下一个中心 x=442（应 411）
 *    标题字高 61（应 45）
 *
 *  → 结论：播放控制键要从「平分整行」改成「紧凑居中」，
 *    投屏图标内缩、标题右移并缩小字号。
 *
 * ==================================================================
 * 为什么在运行时读实际尺寸、而不是照抄 XML
 * ==================================================================
 *  XML 里的 dp 值与设备实测对不上（按钮 height 写 26dp 应为 104px，
 *  实测 96px；标题 marginStart 写 12dp 应为 48px，实测 36px）。
 *  说明插件在代码里二次改过参数，照抄 XML 会算错。
 *  因此这里一律以「实测比例」为准，自愈式重算。
 */
final class CcMediaLayout {

    private static final String TAG = "CcMediaLayout";
    private static final String CLS_CONTROLLER =
            "com.vivo.systemuiplugin.systemui.qs.VivoQs4x2MixWidgetController";
    /** 控制中心媒体卡的容器类（layout: qs_mix_music_container.xml 的根节点）。 */
    private static final String CLS_MIX_MUSIC_CONTAINER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoQsMixMusicContainer";

    // ── 媒体卡资源 id（来自 /system/app/VivoMusicMixCard/VivoMusicMixCard.apk）
    private static final int ID_MEDIA_PARENT = 0x7f090160;
    private static final int ID_COVER        = 0x7f090231;
    private static final int ID_CAST         = 0x7f09011d;
    private static final int ID_TITLE        = 0x7f0902a2;
    private static final int ID_BOTTOM       = 0x7f090206;
    private static final int ID_PREV         = 0x7f0900ff;
    private static final int ID_PLAY         = 0x7f0900fe;
    private static final int ID_NEXT         = 0x7f0900fd;

    // ── 目标比例（相对卡片宽 W / 高 H）
    /** 投屏按钮圆心（实测 412/530、117/524） */
    private static final float CAST_CX = 0.7774f;
    private static final float CAST_CY = 0.2233f;
    /** 投屏圆底直径 / 卡宽（实测 139/530） */
    private static final float CAST_SIZE = 0.2623f;
    /** 标题左边缘 */
    private static final float TITLE_LEFT = 0.111f;
    /** 相邻播放键中心距 / 卡宽（实测 146/528） */
    private static final float BTN_PITCH = 0.286f;
    /** 播放键行中心高度比例 */
    private static final float BTN_CY = 0.840f;
    /** 封面：左边距 / 上边距 / 边长（相对卡片宽高） */
    private static final float COVER_LEFT = 0.0962f;
    private static final float COVER_TOP  = 0.0897f;
    private static final float COVER_SIZE = 0.3396f;
    /** 标题已缩放的标记 key（任意 int 即可，SparseArray 键） */
    private static final int TAG_TITLE_SCALED = 0x0C0FFEE1;

    /**
     * 标题字号缩放。
     *
     * 实测三方的字形宽度（统一归一化到 530 宽）：
     *   参考 189 / 原生 207 / 曾用 0.74 缩放后 153
     *   → 目标 = 189 / 207 = 0.913
     * 第一版误取 0.74（把 TextView 的 view 高度当成了字高），
     * 用户反馈「字缩太小」，已修正。
     */
    private static final float TITLE_TEXT_SCALE = 0.913f;

    private CcMediaLayout() {}

    /** 自绘投屏图标的缓存。
     *  ⚠ 必须缓存：apply() 里用「引用不同才替换」判断，
     *    如果每次都 new 一个 Drawable，会永远判定为不同 →
     *    每次布局都重设 → 反复 invalidate，直接拖垮 SystemUI。 */
    private static volatile android.graphics.drawable.Drawable sCastIcon;

    /** 取模块自己的自绘投屏图标（SystemUI 的 Context 里没有我们的资源）。 */
    private static android.graphics.drawable.Drawable selfDrawable(android.content.Context ctx) {
        if (sCastIcon != null) return sCastIcon;
        try {
            android.content.Context mctx = ctx.createPackageContext(
                    "com.android.originchanger",
                    android.content.Context.CONTEXT_IGNORE_SECURITY
                            | android.content.Context.CONTEXT_INCLUDE_CODE);
            android.graphics.drawable.Drawable d =
                    mctx.getResources().getDrawable(R.drawable.ic_media_cast, mctx.getTheme());
            // ⚠ VectorDrawable 会继承主题 tint（深色主题下被染黑），显式清掉
            if (d instanceof android.graphics.drawable.VectorDrawable) {
                ((android.graphics.drawable.VectorDrawable) d).setTintList(null);
            }
            sCastIcon = d;
            return d;
        } catch (Throwable t) {
            mark("nodrawable");
            return null;
        }
    }

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;

        // ── 触发点①：VivoQsMixMusicContainer.onAttachedToWindow（主触发）
        //  实测 set4x2MixWidget 在这个状态下不会被调用（装了但从不触发），
        //  而 mix_music_container 这个容器的 onAttachedToWindow 每次展开必走。
        //  注意 onAttachedToWindow 不在本类里（AGENTS.md 坑#1），必须沿父类链找。
        try {
            Class<?> c = Class.forName(CLS_MIX_MUSIC_CONTAINER, false, pluginCl);
            java.lang.reflect.Method m = findMethodUp(c, "onAttachedToWindow");
            if (m != null) {
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object r = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof View) {
                                final View v = (View) self;
                                mark("attached");
                                v.post(new Runnable() {
                                    @Override public void run() { apply(v, sink); }
                                });
                                // 自愈：卡片重新布局后（换歌/展开）再校验一次
                                v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                                    @Override
                                    public void onLayoutChange(View view, int l, int t, int rr, int b,
                                                               int ol, int ot, int or, int ob) {
                                        apply(view, sink);
                                    }
                                });
                            }
                        } catch (Throwable t) {
                            Safety.fail("cc-media-attach", t);
                        }
                        return r;
                    }
                });
                sink.log(android.util.Log.INFO, TAG, "hooked " + CLS_MIX_MUSIC_CONTAINER);
            }
        } catch (Throwable t) {
            sink.log(android.util.Log.WARN, TAG, "attach hook skip: " + t);
        }

        // ── 触发点②：原来的 set4x2MixWidget（保留作兜底，实测不触发）
        try {
            Class<?> ctrl = Class.forName(CLS_CONTROLLER, false, pluginCl);
            java.lang.reflect.Method m = ctrl.getDeclaredMethod("set4x2MixWidget", View.class);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object a0 = chain.getArg(0);
                        Object self = chain.getThisObject();
                        View anchor = null;
                        if (a0 instanceof View) anchor = (View) a0;
                        else if (self instanceof View) anchor = (View) self;
                        if (anchor != null) {
                            final View a = anchor;
                            a.post(new Runnable() {
                                @Override public void run() { apply(a, sink); }
                            });
                        } else {
                            mark("noanchor");
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-media-layout", t);
                    }
                    return r;
                }
            });
            mark("installed");
            sink.log(android.util.Log.INFO, TAG, "installed (set4x2MixWidget + container)");
        } catch (Throwable t) {
            sink.log(android.util.Log.WARN, TAG, "install skip: " + t);
        }
    }

    /** 沿父类链找方法（onAttachedToWindow 这类框架回调常不在子类里）。 */
    private static java.lang.reflect.Method findMethodUp(Class<?> c, String name) {
        while (c != null) {
            try {
                java.lang.reflect.Method m = c.getDeclaredMethod(name);
                if (m != null) return m;
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    /** 自愈式排版：每次布局都校验一次，不符合目标就重设。 */
    private static void apply(View anchor, CcBigCardCorner.LogSink sink) {
        try {
            View root = anchor.getRootView();
            if (root == null) return;

            final View bottom = root.findViewById(ID_BOTTOM);
            if (bottom == null) { mark("nobottom"); return; }
            final ViewGroup card = (ViewGroup) bottom.getParent();
            if (card == null) return;

            final int W = card.getWidth(), H = card.getHeight();
            if (W <= 0 || H <= 0) { mark("nosize"); return; }

            final int btnW = Math.round(BTN_PITCH * W);
            boolean changed = false;

            // ① 播放键行：改成 wrap_content 居中，三个键等宽、不再平分
            if (bottom.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
                RelativeLayout.LayoutParams bp =
                        (RelativeLayout.LayoutParams) bottom.getLayoutParams();
                int wantW = btnW * 3;
                if (bp.width != wantW) { bp.width = wantW; changed = true; }
                int rules = bp.getRules()[RelativeLayout.CENTER_HORIZONTAL];
                if (rules != RelativeLayout.TRUE) {
                    bp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    changed = true;
                }
                if (bp.getRules()[RelativeLayout.ALIGN_PARENT_BOTTOM] != RelativeLayout.TRUE) {
                    bp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    changed = true;
                }
                // 行中心高度对齐参考图。
                // 🔴 注意：这是 alignParentBottom，所以量的是「底边距」，
                //    必须用 (1 - BTN_CY)，不能直接用 BTN_CY——
                //    写反过一次，把行抬了 424px，连带 rl_top_parent
                //    （layout_above 挂在行上面）整块飞出卡片外。
                int rowH = bp.height > 0 ? bp.height : bottom.getHeight();
                if (rowH > 0) {
                    int wantBottomMargin = Math.round((1f - BTN_CY) * H - rowH / 2f);
                    if (wantBottomMargin < 0 || wantBottomMargin > H / 2) {
                        wantBottomMargin = Math.max(0, wantBottomMargin);   // 防御
                    }
                    int curBottomMargin = card.getHeight() - bottom.getBottom();
                    if (Math.abs(curBottomMargin - wantBottomMargin) > 2) {
                        bp.bottomMargin = wantBottomMargin;
                        changed = true;
                    }
                }
                if (changed) bottom.setLayoutParams(bp);
            }

            // ② 三个键等宽
            int[] ids = {ID_PREV, ID_PLAY, ID_NEXT};
            for (int id : ids) {
                View b = root.findViewById(id);
                if (b == null) continue;
                if (!(b.getLayoutParams() instanceof LinearLayout.LayoutParams)) continue;
                LinearLayout.LayoutParams lp =
                        (LinearLayout.LayoutParams) b.getLayoutParams();
                boolean ch = false;
                if (lp.width != btnW) { lp.width = btnW; ch = true; }
                if (lp.weight != 0f) { lp.weight = 0f; ch = true; }
                if (lp.gravity != android.view.Gravity.CENTER) {
                    lp.gravity = android.view.Gravity.CENTER; ch = true;
                }
                if (ch) b.setLayoutParams(lp);
            }

            // ③ 封面：位置 + 尺寸对齐参考图
            //  参考（卡 530x524）：left 51 / top 47 / 边长 180（方）
            //  原生（卡 528x562）：left 36 / top 48 / 边长 176
            //  → 右移约 15px、放大 4px。数值虽小，但这是参考图实测值。
            View cover = root.findViewById(ID_COVER);
            if (cover != null && cover.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
                RelativeLayout.LayoutParams vp =
                        (RelativeLayout.LayoutParams) cover.getLayoutParams();
                int wantLeft = Math.round(COVER_LEFT * W);
                int wantTop = Math.round(COVER_TOP * H);
                int wantSize = Math.round(COVER_SIZE * W);
                boolean ch = false;
                if (Math.abs(vp.getMarginStart() - wantLeft) > 1) {
                    vp.setMarginStart(wantLeft); ch = true;
                }
                if (Math.abs(vp.topMargin - wantTop) > 1) {
                    vp.topMargin = wantTop; ch = true;
                }
                if (Math.abs(vp.width - wantSize) > 1) {
                    vp.width = wantSize; ch = true;
                }
                if (Math.abs(vp.height - wantSize) > 1) {
                    vp.height = wantSize; ch = true;
                }
                if (ch) cover.setLayoutParams(vp);
            }

            // ④ 投屏按钮：换成自绘矢量（圆底 + 三段弧 + 三角），绝对定位
            //  参考实测（卡 530x524）：圆直径 139、圆心 (412,117)
            //  → 比例 直径 0.2623W、圆心 0.7774W / 0.2233H
            View cast = root.findViewById(ID_CAST);
            if (cast != null && cast.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
                RelativeLayout.LayoutParams cp =
                        (RelativeLayout.LayoutParams) cast.getLayoutParams();
                // 尺寸直接取 drawable 的 intrinsic（139px，= 参考图实测直径），
                // 保证 VectorDrawable 1:1 渲染。若按 0.2623*W 取整会得到 138，
                // 产生 138/139 的非整数缩放，边缘发虚。
                android.graphics.drawable.Drawable d0 = null;
                int d;
                if (cast instanceof android.widget.ImageView) {
                    d0 = selfDrawable(cast.getContext());
                }
                d = (d0 != null && d0.getIntrinsicWidth() > 0)
                        ? d0.getIntrinsicWidth()
                        : Math.max(1, Math.round(CAST_SIZE * W));
                int wantCx = Math.round(CAST_CX * W);
                int wantCy = Math.round(CAST_CY * H);
                boolean ch = false;
                if (cp.width != d) { cp.width = d; ch = true; }
                if (cp.height != d) { cp.height = d; ch = true; }
                // 位置：apply() 只在 attach 时跑一次，此时 cast 还没量过
                // （getWidth()==0），只能用绝对估算。实测该估算偏右约 6px，
                // 而 apply() 之后不会再被调用 → 残余误差必须挂在 layout 回调里修。
                if (cast.getWidth() <= 0) {
                    cp.setMarginEnd(Math.max(0, W - wantCx - d / 2));
                    cp.topMargin = Math.max(0, wantCy - d / 2);
                    ch = true;
                }
                if (ch) cast.setLayoutParams(cp);
                scheduleCastCorrect(cast, card, sink);

                // 换上自绘矢量（每次布局都设一次，防止插件按状态换回原生图标）
                if (cast instanceof android.widget.ImageView) {
                    android.widget.ImageView iv = (android.widget.ImageView) cast;
                    if (d0 != null && iv.getDrawable() != d0) {
                        iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                        iv.setImageDrawable(d0);
                        iv.setBackground(null);
                    }
                    // ⚠ 插件会给「未连接/未播放」状态的图标降透明度，
                    //   导致自绘的纯白被压成灰（实测只剩约 200/255）。
                    //   这里强制拉回不透明，否则永远比参考图暗一档。
                    if (iv.getImageAlpha() != 255) iv.setImageAlpha(255);
                    if (iv.getAlpha() != 1f) iv.setAlpha(1f);
                    if (iv.getColorFilter() != null) iv.clearColorFilter();
                }
            }

            // ⑤ 标题：右移到参考左边缘 + 缩小字号
            View title = root.findViewById(ID_TITLE);
            if (title != null) {
                if (title.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
                    RelativeLayout.LayoutParams tp =
                            (RelativeLayout.LayoutParams) title.getLayoutParams();
                    float wantLeft = TITLE_LEFT * W;
                    int dx = Math.round(wantLeft - title.getLeft());
                    if (Math.abs(dx) > 2) {
                        tp.setMarginStart(Math.max(0, tp.getMarginStart() + dx));
                        title.setLayoutParams(tp);
                    }
                }
                if (title instanceof TextView) {
                    TextView tv = (TextView) title;
                    // 记住的是「已缩放的倍数」，不是布尔值：
                    // 这样改了目标倍数后能自动重算（旧版存 "1"，改常数不会生效）
                    Object applied = tv.getTag(TAG_TITLE_SCALED);
                    if (!(applied instanceof Float)
                            || Math.abs((Float) applied - TITLE_TEXT_SCALE) > 0.001f) {
                        float cur = tv.getTextSize();
                        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                                cur * TITLE_TEXT_SCALE);
                        tv.setTag(TAG_TITLE_SCALED, TITLE_TEXT_SCALE);
                        changed = true;
                    }
                }
            }

            if (changed) {
                mark("applied");
                sink.log(android.util.Log.INFO, TAG,
                        "relayout W=" + W + " H=" + H + " btnW=" + btnW);
            }
        } catch (Throwable t) {
            Safety.fail("cc-media-apply", t);
        }
    }

    /** 已挂过 layout 校正的 cast 视图（WeakSet，避免重复挂） */
    private static final java.util.Set<View> sCastWatched =
            java.util.Collections.newSetFromMap(
                    new java.util.WeakHashMap<View, Boolean>());

    /**
     * 布局后把投屏图标校正到目标圆心。
     *
     * 为什么需要它：{@code apply()} 只在 onAttachedToWindow 时被调一次，
     * 那时 cast 还没被测量，只能用「marginEnd = W - wantCx - d/2」估算，
     * 实测该估算**偏右约 6px**（父级的实际排布和这个公式不一致）。
     * 而 apply() 之后不会再被调用，所以残余误差只能挂在 layout 回调里迭代消除。
     *
     * 每改一次 LayoutParams 都会再触发一次 layout → 最多 4 轮收敛，
     * 误差 ≤1px 就停，避免无限重排。
     */
    private static void scheduleCastCorrect(final View cast, final ViewGroup card,
                                            final CcBigCardCorner.LogSink sink) {
        if (!sCastWatched.add(cast)) return;
        cast.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            private int tries;

            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                try {
                    if (tries >= 4) return;
                    if (!(v.getLayoutParams() instanceof RelativeLayout.LayoutParams)) return;
                    int w = card.getWidth(), h = card.getHeight();
                    if (w <= 0 || h <= 0) return;
                    // ⚠ cast 的父级 rl_top_parent 和卡片左边界并不对齐（实测差约 6.5px），
                    //   所以 getLeft()（父级坐标系）不能当卡内坐标用。
                    //   用 getLocationOnScreen 减出真正的卡内位置，跨坐标系才可靠。
                    int[] cv = new int[2], cd = new int[2];
                    v.getLocationOnScreen(cv);
                    card.getLocationOnScreen(cd);
                    int curCx = cv[0] + v.getWidth() / 2 - cd[0];
                    int curCy = cv[1] + v.getHeight() / 2 - cd[1];
                    int dx = Math.round(CAST_CX * w) - curCx;   // 正数=需右移
                    int dy = Math.round(CAST_CY * h) - curCy;   // 正数=需下移
                    if (tries == 0) {
                        RelativeLayout.LayoutParams q =
                                (v.getLayoutParams() instanceof RelativeLayout.LayoutParams)
                                        ? (RelativeLayout.LayoutParams) v.getLayoutParams() : null;
                        markText("castdbg",
                                "cls=" + v.getClass().getName()
                                + "\nlp=" + (v.getLayoutParams() == null ? "null"
                                        : v.getLayoutParams().getClass().getName())
                                + "\nleft=" + v.getLeft() + " top=" + v.getTop()
                                + " w=" + v.getWidth() + " h=" + v.getHeight()
                                + "\nmarginEnd=" + (q == null ? "?" : q.getMarginEnd())
                                + " topMargin=" + (q == null ? "?" : q.topMargin)
                                + "\ntx=" + v.getTranslationX() + " ty=" + v.getTranslationY()
                                + "\ncur=(" + curCx + "," + curCy + ")"
                                + " card=" + cd[0] + "," + cd[1]
                                + " cardWH=" + w + "x" + h
                                + "\nwant=" + Math.round(CAST_CX * w) + ","
                                + Math.round(CAST_CY * h)
                                + "\nparent=" + (v.getParent() == null ? "null"
                                        : v.getParent().getClass().getName()));
                    }
                    if (Math.abs(dx) <= 1 && Math.abs(dy) <= 1) {
                        tries = 4;
                        return;
                    }
                    tries++;
                    // 用 translation 直接偏移渲染位置：
                    // 前三次改用 margin 都无效（位置纹丝不动），说明父级布局会把
                    // margin 重新算回去。translation 是渲染层偏移，不受布局影响。
                    v.setTranslationX(v.getTranslationX() + dx);
                    v.setTranslationY(v.getTranslationY() + dy);
                    markText("castfix", "tries=" + tries + " dx=" + dx + " dy=" + dy
                            + " tx=" + v.getTranslationX() + " ty=" + v.getTranslationY());
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** 落盘一段文本（同名文件只写一次，用于调试几何） */
    private static void markText(String suffix, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "medialayout." + suffix + ".mark");
            if (!f.exists()) {
                java.io.FileWriter w = new java.io.FileWriter(f);
                w.write(text);
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "medialayout." + suffix + ".mark");
            if (!f.exists()) {
                java.io.FileWriter w = new java.io.FileWriter(f);
                w.write(String.valueOf(System.currentTimeMillis()));
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

