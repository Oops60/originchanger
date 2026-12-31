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

    /**
     * 媒体卡圆角修复开关。
     *
     * ⚠ 2026-12-13：用户确认改 media_parent 的 OutlineProvider（124→16px）
     * **界面毫无变化** → 那层 outline 不是可见圆角来源。先关闭，
     * 用 CcMediaRadiusTrace 溯源，找到真正的承载者再改。
     */
    private static final boolean MEDIA_CORNER_FIX_ENABLED = false;

    /**
     * 媒体卡可见圆角半径（dp）。
     *
     * ⚠ 当前 = 4dp，用户要求先用极端值验证。
     *   验证通过后改成目标值。
     */
    /**
     * 媒体卡可见圆角半径（dp）—— 28dp，与左上角连接区完全一致。
     *
     * 2026-12-13 已实测生效（极端值 50dp 验证通过）。
     */
    private static final float MEDIA_CARD_RADIUS_DP = 28f;

    /**
     * 诊断开关（默认关）。
     *
     * 打开后会：
     *   · 把媒体卡整棵子树染成品红（判定可见层）
     *   · 逐层 dump 圆角信息到 radarlayers.log
     *   · 记录每次 apply 的尺寸到 redtrace.log
     * 平时不要开，会破坏卡片外观。
     */
    private static final boolean RED_TEST_ENABLED = false;

    /** 半透明红实验：判定卡面颜色是否由圆角承载层自己绘制。 */
    private static final boolean COLOR_TEST_ENABLED = false;

    /**
     * View 层圆角修复开关。
     *
     * ⛔ 2026-12-13 关闭：这些手段全部无效（用户实测"圆角始终是系统默认最圆润档"）。
     *   媒体卡可见圆角是系统圆角档位统一绘制的，与单个 View 的
     *   background/outline/clip 无关。
     *   正确方案：CcCornerLevelHook —— hook QsUtils.getFixedDimensionPixelSize。
     */
    private static final boolean VIEW_CORNER_FIX_ENABLED = false;

    /**
     * 专辑主色背景开关。
     *
     * ⛔ 2026-12-14 关闭（用户明确：只要原生玻璃拟态，不要专辑取色）。
     *   这套逻辑是「媒体卡背景反复被覆盖」的根源：
     *   播放时 setBackground(专辑色 GradientDrawable)、未播放时 setBackground(null)
     *   + setClipToOutline(false)，会跟系统圆角互相打架。
     *   关掉后媒体卡完全回到 vivo 原生玻璃。
     */
    private static final boolean ALBUM_TINT_ENABLED = false;

    /**
     * 给媒体卡"裁圆角的那一层"应用目标圆角。
     *
     * 实测定位（2026-12-13，radarlayers.log）：
     *   L0 VivoQsMixMusicContainer  bg=ColorDrawable  clip=false
     *    .L1 E
     *     ..L2 RelativeLayout
     *      ...L3 RelativeLayout     bg=ColorDrawable  clip=true   ← 就是这层
     *
     * 判据：子树里 clipToOutline=true 且背景非空的那层。
     * 做法：换成带圆角的 GradientDrawable，同时确保 clip=true，
     *       并把 OutlineProvider 设成同半径的圆角矩形。
     */
    private static void applyCornerToClipLayer(View root) {
        try {
            View target = findClipLayer(root);
            if (target == null) {
                appendText("cornerfix.log", "no clip layer found");
                return;
            }
            float density = target.getResources().getDisplayMetrics().density;
            float rr = MEDIA_CARD_RADIUS_DP * density;

            // 📐 记录几何：这层在屏幕上的真实矩形 vs 卡片的可见矩形。
            //   用户实测：染色时右侧有一条没被盖到 → 这层比可见卡片窄，
            //   必须把宽度按可见边界对齐，否则圆角右侧会缺一块。
            try {
                int[] loc = new int[2];
                target.getLocationOnScreen(loc);
                int[] rloc = new int[2];
                root.getLocationOnScreen(rloc);
                appendText("rectlog.log",
                        "target=" + target.getWidth() + "x" + target.getHeight()
                                + " screen=[" + loc[0] + "," + loc[1] + ","
                                + (loc[0] + target.getWidth()) + ","
                                + (loc[1] + target.getHeight()) + "]"
                                + " | root=" + root.getWidth() + "x" + root.getHeight()
                                + " screen=[" + rloc[0] + "," + rloc[1] + ","
                                + (rloc[0] + root.getWidth()) + ","
                                + (rloc[1] + root.getHeight()) + "]");
            } catch (Throwable ignored) {
            }

            // 🎯🎯 最终做法（2026-12-13 四轮对比后定稿）：
            //   这层的圆角必须由**背景 drawable 自己**带出来，光靠 clip 不够
            //   （实测：原生 ColorDrawable + clip=true 依旧是直角，vivo 那层
            //    很可能走了硬件层/自绘，clipToOutline 裁不到它）。
            //
            //   同时颜色不能写死：
            //     · 写死 0xFF1C1C1E → 圆角对了，但专辑色被盖成黑（用户否掉）
            //     · 设 TRANSPARENT   → 黑底没了，圆角也看不见
            //
            // 🔴🔴 2026-12-13 用户明确否定：不要用自己画的色块盖住原生卡片！
            //   之前这里 setBackground(GradientDrawable) 是**用一个自绘方块替换原生卡面**，
            //   再改那个方块的圆角 —— 本质是"拿黑块盖住卡片改黑块的角"。
            //   表现就是：黑块在时圆角对但颜色错；黑块被清掉又露出直角原生卡。
            //
            //   正解：**完全不碰背景**，只改裁剪形状（outline + clip）。
            //   原生卡面继续由 vivo 自己画，我们只把它裁成圆角。


            final float frr = rr;
            target.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View v, android.graphics.Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), frr);
                }
            });
            target.setClipToOutline(true);
            target.invalidateOutline();
            target.invalidate();

            appendText("cornerfix.log",
                    "ok " + target.getClass().getSimpleName()
                            + " " + target.getWidth() + "x" + target.getHeight()
                            + " radius=" + MEDIA_CARD_RADIUS_DP + "dp clip=true");
        } catch (Throwable t) {
            appendText("cornerfix.log", "err " + t);
        }
    }

    /** 已认准的圆角承载层（按媒体卡根 View 记），避免反复查找、也防被背景变化干扰。 */
    private static final java.util.Map<View, View> sCornerOwner =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, View>());

    /**
     * 各承载层的**原生背景色**（第一次读到就记住）。
     * 因为我们会把背景换成自己生成的 GradientDrawable，
     * 之后再去读就读到自己的颜色了（会越来越不准），必须缓存。
     */
    private static final java.util.Map<View, Integer> sNativeColor =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, Integer>());

    /** 读出一个 View 的原生背景色（ColorDrawable），失败/透明返回 0。 */
    private static int readBgColor(View v) {
        Integer cached = sNativeColor.get(v);
        if (cached != null) return cached;
        try {
            android.graphics.drawable.Drawable d = v.getBackground();
            if (d instanceof android.graphics.drawable.ColorDrawable) {
                int c = ((android.graphics.drawable.ColorDrawable) d).getColor();
                if ((c >>> 24) != 0) {
                    sNativeColor.put(v, c);
                    return c;
                }
            }
            // 已经是我们的 GradientDrawable：回退到深色卡面
            if (d instanceof android.graphics.drawable.GradientDrawable) {
                Integer prev = sNativeColor.get(v);
                if (prev != null) return prev;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * 找圆角承载层：子树里 clipToOutline=true 的那层（离根最近）。
     *
     * ⚠ 不能要求 "getBackground() != null"：我们把背景换成透明后
     *   背景仍非 null，但若别的代码清成 null 就会找不到，
     *   导致圆角忽有忽无。这里靠 sCornerOwner 记住已经认准的那层。
     */
    private static View findClipLayer(View root) {
        View known = sCornerOwner.get(root);
        if (known != null && known.getWidth() > 0 && known.getHeight() > 0) {
            return known;
        }
        View found = findClipLayerRec(root, 0);
        if (found != null) sCornerOwner.put(root, found);
        return found;
    }

    private static View findClipLayerRec(View v, int depth) {
        if (v == null || depth > 6) return null;
        if (depth > 0 && v.getClipToOutline()) {
            return v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findClipLayerRec(g.getChildAt(i), depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 递归扫描每一层的圆角信息，追加写入 radarlayers.log。 */
    private static void scanRadiusLayers(View v, int depth) {
        if (v == null || depth > 8) return;

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) sb.append('.');
        sb.append('L').append(depth).append(' ')
          .append(v.getClass().getSimpleName())
          .append(' ').append(v.getWidth()).append('x').append(v.getHeight());

        android.graphics.drawable.Drawable bg = v.getBackground();
        sb.append(" bg=").append(bg == null ? "-" : bg.getClass().getSimpleName());

        sb.append(" clip=").append(v.getClipToOutline());
        android.view.ViewOutlineProvider op = v.getOutlineProvider();
        if (op != null) {
            try {
                android.graphics.Outline o = new android.graphics.Outline();
                op.getOutline(v, o);
                android.graphics.Rect r = new android.graphics.Rect();
                o.getRect(r);
                sb.append(" R=").append(o.getRadius())
                  .append(" rect=").append(r.left).append(',').append(r.top)
                  .append(',').append(r.right).append(',').append(r.bottom);
            } catch (Throwable t) {
                sb.append(" Rerr");
            }
        }
        appendText("radarlayers.log", sb.toString());

        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                scanRadiusLayers(g.getChildAt(i), depth + 1);
            }
        }
    }

    /** 递归把 View 染成指定颜色（背景），用于定位可见层。 */
    private static void paintRed(View v, int color, int depth) {
        if (v == null || depth > 6) return;
        try {
            v.setBackgroundColor(color);
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                paintRed(g.getChildAt(i), color, depth + 1);
            }
        }
    }

    /** 读出一个 View 的背景/前景 drawable 的真实类型与圆角值，落盘。 */
    private static void dumpNativeBg(View v, String tag) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(tag).append(' ').append(v.getClass().getSimpleName())
              .append(' ').append(v.getWidth()).append('x').append(v.getHeight());
            // 裁切状态：圆角很可能来自 clipToOutline + OutlineProvider
            sb.append(" clipToOutline=").append(v.getClipToOutline());
            android.view.ViewOutlineProvider op = v.getOutlineProvider();
            sb.append(" op=").append(op == null ? "null" : op.getClass().getName());
            if (op != null) {
                try {
                    android.graphics.Outline o = new android.graphics.Outline();
                    op.getOutline(v, o);
                    android.graphics.Rect r = new android.graphics.Rect();
                    o.getRect(r);
                    sb.append(" OUTLINE[rect=").append(r.left).append(',').append(r.top)
                      .append(',').append(r.right).append(',').append(r.bottom)
                      .append(" R=").append(o.getRadius())
                      .append(" alpha=").append(o.getAlpha()).append(']');
                } catch (Throwable t) {
                    sb.append(" outlineErr=").append(t);
                }
            }
            appendText("nativebg.log", sb.toString());

            dumpDrawable("  bg", v.getBackground());
            dumpDrawable("  fg", v.getForeground());
        } catch (Throwable t) {
            appendText("nativebg.log", tag + " err=" + t);
        }
    }

    private static void dumpDrawable(String label, android.graphics.drawable.Drawable d) {
        if (d == null) {
            appendText("nativebg.log", label + " = null");
            return;
        }
        StringBuilder sb = new StringBuilder(label + " = " + d.getClass().getName());
        // GradientDrawable：反射读 mGradientState 里的 mRadius / mRadiusArray
        if (d instanceof android.graphics.drawable.GradientDrawable) {
            try {
                java.lang.reflect.Field f =
                        android.graphics.drawable.GradientDrawable.class
                                .getDeclaredField("mGradientState");
                f.setAccessible(true);
                Object st = f.get(d);
                if (st != null) {
                    for (String fn : new String[]{"mRadius", "mRadiusArray",
                            "mShape", "mWidth", "mHeight"}) {
                        try {
                            java.lang.reflect.Field ff = st.getClass().getDeclaredField(fn);
                            ff.setAccessible(true);
                            Object val = ff.get(st);
                            sb.append(" ").append(fn).append('=');
                            if (val instanceof float[]) {
                                float[] arr = (float[]) val;
                                sb.append('[');
                                for (int i = 0; i < arr.length; i++) {
                                    if (i > 0) sb.append(',');
                                    sb.append(arr[i]);
                                }
                                sb.append(']');
                            } else {
                                sb.append(val);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable t) {
                sb.append(" reflect_err=").append(t);
            }
        }
        // 全部字段名（找 vivo 自定义的圆角字段）
        try {
            StringBuilder fns = new StringBuilder();
            for (Class<?> c = d.getClass(); c != null && c != Object.class;
                 c = c.getSuperclass()) {
                for (java.lang.reflect.Field ff : c.getDeclaredFields()) {
                    String n = ff.getName().toLowerCase();
                    if (n.contains("corner") || n.contains("radius")
                            || n.contains("fillet")) {
                        try {
                            ff.setAccessible(true);
                            fns.append(ff.getName()).append('=')
                               .append(ff.get(d)).append(',');
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            if (fns.length() > 0) sb.append(" custom[").append(fns).append(']');
        } catch (Throwable ignored) {
        }
        appendText("nativebg.log", sb.toString());
    }

    /** 追加写日志（调试用）。 */
    /**
     * 🔍 诊断：遍历整棵树，把所有媒体按钮图标（ImageView）的真实状态写出来。
     * 绕过 IDNAME_CACHE 直接读 id 名，用于确认「动画里那个小图标」到底是谁。
     */
    private static void dumpIconTree(View v, int depth, String file) {
        if (v == null || depth > 40) return;
        if (v instanceof android.widget.ImageView) {
            String nm = null;
            try {
                int id = v.getId();
                if (id != View.NO_ID) nm = v.getResources().getResourceEntryName(id);
            } catch (Throwable ignored) {}
            String cnm = nm == null ? "" : nm;
            if (true) {   // 诊断：不过滤，所有 ImageView 都记
                android.widget.ImageView iv = (android.widget.ImageView) v;
                StringBuilder sb = new StringBuilder();
                sb.append(cnm).append(" w=").append(iv.getWidth())
                  .append(" sx=").append(iv.getScaleX())
                  .append(" vis=").append(iv.getVisibility())
                  .append(" alpha=").append(iv.getAlpha());
                android.view.ViewParent p = iv.getParent();
                int g = 0;
                while (p instanceof View && g++ < 5) {
                    View pv = (View) p;
                    sb.append(" <-").append(pv.getClass().getSimpleName())
                      .append("[w=").append(pv.getWidth())
                      .append(",clip=").append(pv instanceof ViewGroup
                              ? ((ViewGroup) pv).getClipChildren() : -1)
                      .append(",sx=").append(pv.getScaleX()).append("]");
                    p = pv.getParent();
                }
                appendText(file, sb.toString());
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                dumpIconTree(vg.getChildAt(i), depth + 1, file);
            }
        }
    }

    private static void appendText(String name, String line) {
        // ⚠ 2026-12-26 止血：这些落盘日志都是排查期的诊断输出，
        // 其中 diagt.log 由每帧的 dumpIconTree 追加，实测已涨到 204MB，
        // 加上 liquidspring 的 scale-call(60MB) 等共 264MB，持续写盘会拖垮
        // SystemUI 甚至把 /data 写满（该目录 /data 已用 94%）。
        // 全部诊断输出在此统一关闭；需要排查时改 true 即可恢复。
        if (!DIAG_LOG) return;
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, name), true);
            try {
                w.write(line + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 诊断落盘总开关（关：不再产生 cornerfix/rectlog/nativebg/diagt/btnscale 等日志）。 */
    private static final boolean DIAG_LOG = false;

    private static final String CLS_CONTROLLER =
            "com.vivo.systemuiplugin.systemui.qs.VivoQs4x2MixWidgetController";
    /** 控制中心媒体卡的容器类（layout: qs_mix_music_container.xml 的根节点）。 */
    private static final String CLS_MIX_MUSIC_CONTAINER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoQsMixMusicContainer";

    // ── 媒体卡资源 id ──
    // ⚠⚠ 2026-12-12 系统更新（CP2A.260605.016_V000L1，12-07 构建）之后，
    //   下面这些数字 id **全部变了**，findViewById 一律返回 null，
    //   导致 medialayout.nobottom.mark、媒体卡排版与按钮替换整体失效。
    //   资源「名字」在新版里没变 → 改为运行时按名字解析，数字 id 只做兜底。
    private static final String PKG_MIX = "com.vivo.musicmixcard";
    private static final String N_MEDIA_PARENT = "media_parent";
    private static final String N_COVER        = "siv_cover_img";
    private static final String N_CAST         = "iv_right_icon";
    private static final String N_TITLE        = "tv_music_name";
    private static final String N_BOTTOM       = "music_control_panel";
    private static final String N_PREV         = "menu_prev";
    private static final String N_PLAY         = "menu_play_control";
    private static final String N_NEXT         = "menu_next";
    /** 歌手行（新版才有，旧版没有这个 id） */
    private static final String N_ARTIST       = "tv_music_author";
    /** 兜底数字 id（新版 0x7f090199 = music_control_panel）；按名字优先 */
    private static final int ID_BOTTOM_FALLBACK = 0x7f090199;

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
    /** 歌名/歌手的「原始左边距」，用于把累加式修正改成幂等的绝对修正。 */
    private static final int TAG_TITLE_BASE_MARGIN = 0x0C0FFEE2;
    private static final int TAG_ARTIST_BASE_MARGIN = 0x0C0FFEE3;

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

    private static volatile XposedInterface sXp;

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        sXp = xposed;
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
                                // 🔴🔴 关键：必须在绘制前同步补缩放，不能 post。
                                //   进二级菜单再返回时，RecyclerView 会重新 bind，
                                //   若 drawable 命中缓存就不再走 setImageDrawable 钩子，
                                //   图标回到原生尺寸。如果等到 post 才补，
                                //   第一帧已经按小图标画出来了 —— 那一帧就是用户看到的「一闪而过」。
                                //   这里直接同步调用，早于绘制，尺寸一次就对。
                                try {
                                    MediaCardStyler.forceResetMediaButtons(v.getRootView());
                                } catch (Throwable ignored) {
                                }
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

        // ── 触发点①b：容器的 dispatchDraw —— 专辑色最终必须画在这里
        //
        //  🔴 为什么要 hook 而不是设 Drawable：
        //     实测把 media_parent 的 foreground 整块涂红，卡面中间变红了，
        //     但外圈仍剩 ~10px 黑边 —— 那圈是容器在**子 View 之后**画的
        //     原生玻璃（native blur 合成），Android 层的 background /
        //     foreground 都在它下面，压不住。
        //     唯一能盖住它的位置就是 super.dispatchDraw() 之后直接往画布上画。
        //
        //  ⚠ 安全：必须确认 dispatchDraw 声明在本类或 vivo 自己的基类里。
        //     如果只声明在 android.view.ViewGroup，hook 它会波及全局所有
        //     ViewGroup，绝对不行 —— 那种情况宁可不做。
        try {
            Class<?> c = Class.forName(CLS_MIX_MUSIC_CONTAINER, false, pluginCl);
            java.lang.reflect.Method m = findMethodUp(c, "dispatchDraw",
                    android.graphics.Canvas.class);
            java.lang.reflect.Method mo = findMethodUp(c, "onDraw",
                    android.graphics.Canvas.class);
            markText("drawdecls-" + System.identityHashCode(c),
                    "dispatchDraw=" + (m == null ? "null" : m.getDeclaringClass().getName())
                    + " | onDraw=" + (mo == null ? "null" : mo.getDeclaringClass().getName())
                    + " | cls=" + c.getName());
            if (m == null) {
                markText("drawover-skip", "no dispatchDraw");
            } else {
                Class<?> decl = m.getDeclaringClass();
                markText("drawover-decl", decl.getName());
                boolean safe = decl != android.view.ViewGroup.class
                        && decl != android.view.View.class
                        && !decl.getName().startsWith("android.view.");
                if (!safe) {
                    sink.log(android.util.Log.WARN, TAG,
                            "dispatchDraw declared in " + decl.getName()
                                    + " -> 跳过，避免波及全局");
                } else {
                    hookDispatchDraw(xposed, m, sink);
                }
            }
        } catch (Throwable t) {
            sink.log(android.util.Log.WARN, TAG, "drawover hook skip: " + t);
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

    /**
     * 沿父类链找带参数的方法。
     *
     * ⚠ 上一版 findMethodUp 只调 getDeclaredMethod(name)，对 dispatchDraw(Canvas)
     *   这种带参数的方法永远返回 null，导致 hook 静默跳过
     *   （标记只写出 drawover-skip）。onAttachedToWindow() 无参所以一直没暴露。
     */
    private static java.lang.reflect.Method findMethodUp(Class<?> c, String name,
                                                         Class<?>... params) {
        while (c != null) {
            try {
                java.lang.reflect.Method m = c.getDeclaredMethod(name, params);
                if (m != null) return m;
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    /**
     * 是否接管「播放键行」的尺寸/居中。
     *
     * ⚠ 2026-12-12 系统更新后置为 false：新版按钮行是
     *   music_control_panel → panel_card → lock_base → menu_* 的嵌套结构，
     *   三个键由 lock_base 自己定位，再按旧公式改宽度/居中会挤错位。
     *   图标替换不受影响（那是 MediaCardStyler 的活）。
     */
    private static final boolean LAYOUT_BUTTON_ROW = false;

    /** 自愈式排版：每次布局都校验一次，不符合目标就重设。 */
    private static void apply(View anchor, CcBigCardCorner.LogSink sink) {
        try {
            // 🔴🔴 红色实验（2026-12-13）：放在最开头，保证一定执行。
            //   目的：判定「我改的媒体卡 View 树」到底是不是屏幕上看得见的那层。
            //   如果卡片完全不变粉 → 整棵树都不在渲染路径上，方向必须换。
            if (RED_TEST_ENABLED) {
                try {
                    // 记录每一次调用的尺寸，追加写，看 apply 到底被以什么尺寸调用过
                    appendText("redtrace.log",
                            "apply size=" + anchor.getWidth() + "x" + anchor.getHeight()
                                    + " vis=" + anchor.getVisibility()
                                    + " parent=" + (anchor.getParent() == null ? "null"
                                            : anchor.getParent().getClass().getSimpleName()));
                    // 🔬 决定性诊断：读 native 背景到底是什么（含圆角半径）。
                    //   红色实验已证明：给 anchor 设纯色背景后，卡片区域变直角品红
                    //   → 原生圆角就是由 anchor 的【背景 drawable】画出来的。
                    //   现在把它的真实类型和圆角值读出来。
                    dumpNativeBg(anchor, "mix");
                    android.view.ViewParent pp2 = anchor.getParent();
                    if (pp2 instanceof View) {
                        dumpNativeBg((View) pp2, "tile");
                    }
                    // 🎯 2026-12-13 逐层圆角扫描（决定性）
                    //   已实测：给 anchor 的直接子层 E 染绿色后，
                    //   绿色块是直角，但四角露出了灰色原生圆角弧线
                    //   → 原生圆角属于 E【之下】的某层。
                    //   这里把 anchor 整棵树每一层的：
                    //     背景类型 / clipToOutline / Outline.radius
                    //   全部落盘，直接指出谁带圆角。
                    scanRadiusLayers(anchor, 0);
                } catch (Throwable t) {
                    markText("redtestfail", String.valueOf(t));
                }
            }

            // 🎯🎯 媒体卡圆角修复（2026-12-13，已实测生效）
            //   目标层 = 子树里 clipToOutline=true 且带背景的那层
            //   （实测为 media_parent：553x562，原生 bg=ColorDrawable、clip=true）。
            //
            //   为什么必须同时做三件事，缺一不可：
            //     ① 换背景为带 cornerRadius 的 GradientDrawable
            //        —— 原生的 ColorDrawable 根本没有圆角能力
            //     ② 设 OutlineProvider 为同半径的圆角矩形
            //        —— clip 需要 outline 才能裁
            //     ③ setClipToOutline(true)
            //        —— MediaAlbumTint 在未播放时会把它设成 false，必须补回来
            //
            //   验证方式：极端值 50dp 时圆角明显变大（用户确认），
            //   几何 dump 显示 target 与卡片完全重合（553x562 @ 760,492-1313,1054）。
            // ⛔ 2026-12-13 停用：用户明确"一次都没成功，圆角始终是系统默认档"。
            //   改 View 的背景/outline/clip 全部无效 —— 可见圆角其实是系统
            //   圆角档位统一绘制的。正确做法见 CcCornerLevelHook
            //   （hook QsUtils.getFixedDimensionPixelSize 的圆角资源 ID）。
            if (VIEW_CORNER_FIX_ENABLED) {
                try {
                    applyCornerToClipLayer(anchor);
                } catch (Throwable t) {
                    markText("cornerfixfail", String.valueOf(t));
                }
            }
            // 只在媒体卡自己的子树里找。旧版用 anchor.getRootView() 在整个窗口
            // findViewById：新版树里存在同名/同 id 的其它实例，抓到尺寸为 0 的那个
            // 会让 apply() 永远停在 nosize，标题/封面/按钮全部得不到校正。
            View root = anchor;
            View found = findView(root, N_BOTTOM, ID_BOTTOM_FALLBACK);
            if (found == null) {
                root = anchor.getRootView();
                found = findView(root, N_BOTTOM, ID_BOTTOM_FALLBACK);
            }
            if (found == null) mark("nobottom");
            final View bottom = found;

            ViewGroup card = null;
            if (bottom != null && bottom.getParent() instanceof ViewGroup) {
                card = (ViewGroup) bottom.getParent();
            }
            if (card == null && anchor instanceof ViewGroup) card = (ViewGroup) anchor;
            if (card == null) return;

            final int W = card.getWidth(), H = card.getHeight();
            // 🔍 诊断：文件名带尺寸+实例哈希，每个实例每种尺寸各写一个文件，
            //    这样首次（尺寸 0）和布局后的真实尺寸都能看到。
            markText("probe-" + W + "x" + H + "-" + System.identityHashCode(anchor),
                    "anchor=" + anchor.getClass().getSimpleName()
                            + " " + anchor.getWidth() + "x" + anchor.getHeight()
                            + " attached=" + anchor.isAttachedToWindow()
                            + " card=" + card.getClass().getSimpleName()
                            + " bottom=" + (bottom == null ? "null"
                                    : bottom.getClass().getSimpleName())
                            + " cover=" + (findView(root, N_COVER, 0) != null)
                            + " cast=" + (findView(root, N_CAST, 0) != null)
                            + " title=" + (findView(root, N_TITLE, 0) != null)
                            + " artist=" + (findView(root, N_ARTIST, 0) != null));
            // 🔴🔴 缩放必须放在尺寸检查之前，无条件执行。
            //   返回二级菜单时第一帧 W/H 还是 0，若等下面的检查通过再套，
            //   那一帧已经按原生小图标画出来了 —— 就是用户看到的「一闪而过」。
            try {
                // 🔴 从窗口根按容器名找三个按钮，而不是只看 anchor 子树。
                //   实测：主卡按钮的图标是 iv_menu_item，挂在
                //   menu_prev/menu_play_control/menu_next 下面，
                //   而这三个容器不在 anchor(VivoQsMixMusicContainer) 的子树里，
                //   所以 forceResetMediaButtons(anchor) 一个都没碰到。
                int _cnt = MediaCardStyler.forceResetMediaButtons(anchor);
                appendText("scale.log", "apply cnt=" + _cnt + " W=" + W + " H=" + H
                        + " anchorW=" + anchor.getWidth());
            } catch (Throwable ignored) {
            }
            if (W <= 0 || H <= 0) { mark("nosize"); return; }

            // 🔍 圆角雷达（2026-12-13）：量出媒体卡子树里到底谁在裁圆角。
            //   背景：容器自身的 setCustomRadius 全是空方法（smali 实证），
            //   VivoEffectHelper 也从不被媒体卡使用（实测 NO_HIT）。
            //   这里直接把每个 clipToOutline=true 的 View 的 outline 圆角
            //   半径读出来，一次定位真正的承载者。
            try {
                CcMediaRadiusProbe.probeFrom(anchor, sink);
            } catch (Throwable t) {
                markText("radarfail-" + W, String.valueOf(t));
            }

            // 🎯 媒体卡圆角改成 28dp（与连接卡一致）。
            //   ⚠ 2026-12-13 用户确认：改 media_parent 的 OutlineProvider 半径
            //   （124→16px，日志确认改了）**界面上毫无变化**。
            //   说明那层 outline 不是可见圆角的来源，先关掉，改用溯源探针。
            if (MEDIA_CORNER_FIX_ENABLED) {
                try {
                    CcMediaCardCornerFix.apply(anchor, sink);
                } catch (Throwable t) {
                    markText("mcfixfail-" + W, String.valueOf(t));
                }
            }
            // 🔎 圆角溯源：把每个有背景的 View 的背景/圆角/尺寸全落盘。
            try {
                CcMediaRadiusTrace.traceFrom(anchor, sink);
            } catch (Throwable t) {
                markText("tracefail-" + W, String.valueOf(t));
            }
            // 🔎 找媒体卡的玻璃层（真正画卡面圆角的 VivoEffectSimpleView）。
            //   连接卡就是靠这块玻璃 + setMaterialCornerRadius 改成 28dp 的。
            try {
                CcMediaGlassFinder.find(anchor, sink);
            } catch (Throwable t) {
                markText("glassfindfail-" + W, String.valueOf(t));
            }

            // ============ 媒体卡右边缘对齐 ============
            // 用户要求：媒体卡右边缘与下方组件（连接中心等）右边缘对齐。
            // 实测：GridItemContainer 720..1328 pad=40/40，
            //       卡内容区 760..1288，但容器自身 553 宽会溢出到 1313，
            //       需要左移约 24px 才能让「可见右缘」落回 1288。
            // ⚠ 必须绝对设置（setTranslationX 天然幂等），
            //   累加会把 -24 叠成 -48，已经踩过。
            try {
                float want = 0f;
                if (anchor.getTranslationX() != want) {
                    anchor.setTranslationX(want);
                }
            } catch (Throwable ignored) {
            }
            // ==========================================
            // 取色：铺在 card(media_parent) 上，并关掉 clipToOutline，
            // 否则会被裁到 528 宽，左右露出黑边（已踩过）。
            try {
            // 自研取色已停用（用户要求回归系统原生取色）。
            // 保留这段是为了记录踩过的层次关系和为什么不能给这些层设背景：
            //   mix.bg=透明 / media_parent.fg=玻璃(盖在背景之上) / 父级 528 宽会裁切
            // 现在什么都不做，让原生玻璃和原生取色自己表现。
            markText("tintval", "native (self-made tint disabled)");
            // 🔍 全量树诊断：把每个 prev/next/play ImageView 的真实状态写出来。
            //   绕过 IDNAME_CACHE，直接读 getId + getResourceEntryName，
            //   避免「第一次查失败后被缓存成空串 → 永远判为非媒体按钮」的坑。
            //   ⚠ 已关闭：该调用在每帧更新路径里，dump 整棵树并追加写盘，
            //   实测 diagt.log 涨到 204MB，是 SystemUI 卡死/崩溃的元凶之一。
            if (DIAG_LOG) {
                try {
                    dumpIconTree(anchor.getRootView(), 0, "diagt.log");
                } catch (Throwable ignored) {
                }
            }
            // 🔍 诊断：直接从 BtnRow 读三个按钮容器的 scale/translation/width
            try {
                BtnRow _br = sBtnRows.get(anchor);
                if (_br != null) {
                    View[] _bs = new View[]{_br.prev, _br.play, _br.next};
                    String[] _ns = new String[]{"prev", "play", "next"};
                    for (int _i = 0; _i < 3; _i++) {
                        View _v = _bs[_i];
                        if (_v == null) { appendText("btnscale.log", _ns[_i] + " null"); continue; }
                        appendText("btnscale.log", _ns[_i]
                                + " sx=" + _v.getScaleX() + " tx=" + _v.getTranslationX()
                                + " w=" + _v.getWidth() + " h=" + _v.getHeight()
                                + " clip=" + (_v instanceof ViewGroup
                                    ? ((ViewGroup) _v).getClipChildren() : -1)
                                + " cls=" + _v.getClass().getSimpleName());
                    }
                } else {
                    appendText("btnscale.log", "row null");
                }
            } catch (Throwable _t) { appendText("btnscale.log", "err " + _t); }

            } catch (Throwable ignored) {
            }
            // 🔴 强制复位：prev/next/play 三个按钮一律回到原生位置、固定 1.8 倍。
            //   之前的节距校正在动画/回收后会把 translationX 推出去，
            //   表现就是「按钮往两边跑」+「图标比播放键小」。
            //   原生布局本身就是对称的（实测 884/1036/1189，节距 152/153），
            //   根本不需要挪，直接清零最稳。
            try {
                MediaCardStyler.forceResetMediaButtons(anchor);
            } catch (Throwable ignored) {
            }
            // 🔴 缩放兜底：每次 apply 都把 prev/next 的 1.8 倍重新套一遍。
            //   展开/收起的动画过程中会用到另一组按钮实例（superCenter_expanded），
            //   它们不走 setImageDrawable（同图缓存 / 直接 bind），
            //   只依赖那个钩子就会出现「静态态正常、动画里偏小」。
            //   applyScale 内部只在值不同时才 setScale，反复调用无副作用，
            //   也不会和动画打架（scale 是相对视图的，跟随 transform）。
            try {
                MediaCardStyler.reapplyScalesGlobal(anchor);
            } catch (Throwable ignored) {
            }

            // ④0 专辑主色背景（用户要求：整张卡用专辑色，而不是透壁纸玻璃）
            //
            //  🔴 上色层必须是 media_parent_panel，不是 mix_music_container。
            //     实测结构：mix_music_container（VivoQsMixMusicContainer，玻璃在
            //     onDraw 里画）→ RelativeLayout → RelativeLayout →
            //     { media_parent_panel, media_parent(内容) }。
            //     把颜色铺在 mix_music_container 的 background 上是垫在**玻璃下面**，
            //     玻璃照旧模糊壁纸，壁纸亮的地方压过颜色 ——
            //     表现就是卡片两边「漏玻璃」。
            //     media_parent_panel 是内容的同级兄弟且排在前面（先画），
            //     正好位于「玻璃之上、内容之下」。
            try {
                if (ALBUM_TINT_ENABLED) {
                    MediaAlbumTint.install(root.getContext(), sink);
                }
            } catch (Throwable t) {
                markText("installfail-" + W, String.valueOf(t));
            }
            try {
                View mix = findAncestorByName(card, "mix_music_container", 6);
                // 🔴 决定性结论（三色实验 + padding 诊断）：
                //   容器bg=红 完全不显示（被玻璃盖住）
                //   panel bg=绿 完全不显示（被 media_parent 盖住）
                //   media_parent bg=蓝 显示，但只有 528 宽，左右各缺 12px
                //   而 media_parent 的 padding 是 0/0/0/0、宽度 553。
                //   → 唯一能裁掉它的就是 clipToOutline=true，
                //     它用的 outline 是 vivo 设的 528 宽圆角矩形，
                //     所以背景只画到 528，剩下 12px 露出玻璃（黑边）。
                // 取色已在上面（右边缘对齐那段）用 card + clip=false 处理，这里不再重复
                markText("bgafter-" + W, "cardBg=" + describe(card.getBackground())
                        + " | cardFg=" + describe(card.getForeground())
                        + " | mixBg=" + (mix == null ? "-" : describe(mix.getBackground()))
                        + " | mixFg=" + (mix == null ? "-" : describe(mix.getForeground())));                // 🔴🔴 根因（祖先链实测）：
                //   0 mix_music_container            w=553   ← 放大模块放大的只有这层
                //   1 VivoSuperQSTileCustomViewImpl  w=528   ← 父级没放大！
                //   2 GridItemContainer              w=608 lat=40
                //   容器比父级宽 25px，多出来的 12px 左右各悬在父级外面，
                //   那圈没有父级背景，显示的就是 CC 底色 → 用户看到的「黑边」。
                //   这就是「放大没有把 UI 相关也放大」的具体表现。
                //
                //   修法：把父级宽度同步到容器宽度，容器就完整落在父级内，
                //   专辑色自然也铺满，不需要再盖任何东西。
                android.view.ViewParent par1 = mix != null ? mix.getParent() : null;
                if (false && par1 instanceof View) {
                    // ⚠ 已停用：把父级宽度改成 553 并没有解决黑边，
                    //   反而可能把卡片挤出原本的居中位置。留着记录，不再执行。
                    View pv = (View) par1;
                    if (pv.getLayoutParams() != null
                            && pv.getWidth() != mix.getWidth()
                            && mix.getWidth() > 0) {
                        android.view.ViewGroup.LayoutParams lp = pv.getLayoutParams();
                        lp.width = mix.getWidth();
                        pv.setLayoutParams(lp);
                        markText("parentgrow-" + W,
                                "parent=" + pv.getClass().getSimpleName()
                                        + " -> " + mix.getWidth());
                    }
                }
                // 🔴 黑边根因：GridItemContainer 的 padding=40/40
                //   x=720 w=608 pad=40 → 内容区 760..1288（528 宽），
                //   而媒体卡容器是 553 宽，多出的 25px 落在 padding 里露出玻璃。
                //
                // ⚠ 但不能直接把 padding 归零！那会让卡片失去居中基准，
                //   整体向左偏（实测卡片右边缘 1273，应和 rv_first 的 1328 对齐）。
                //   正确做法：按「容器宽 - 卡片宽」算出新的左右 padding，
                //   让卡片仍然居中，同时宽度刚好包住 553。
                //   608 宽容器、553 宽卡片 → 左右各 (608-553)/2 = 27.5 ≈ 28。
                // 对齐逻辑已移到上面的 anc 之后（那里更早、不会被前面的异常跳过）。
                View gridFound = null;
                if (gridFound != null) {
                    View grid = gridFound;
                    int gw = 0, cw = 0;
                    try {
                        gw = grid.getWidth();
                        cw = mix != null ? mix.getWidth() : 0;
                        markText("gridprobe-" + W, "gridCls="
                                + grid.getClass().getSimpleName()
                                + " gw=" + gw + " cw=" + cw
                                + " padL=" + grid.getPaddingLeft()
                                + " padR=" + grid.getPaddingRight());
                    } catch (Throwable t) {
                        markText("gridprobeerr-" + W, String.valueOf(t));
                    }
                    if (false && gw > cw && cw > 0) {
                        // ⚠ 已停用：改 GridItemContainer 的 padding 会影响整个网格
                        //   的其它卡片，而且实测受布局时序影响经常不生效。
                        //   改成下面的 translationX 平移方案。
                        int want = (gw - cw) / 2;
                        if (grid.getPaddingLeft() != want
                                || grid.getPaddingRight() != want) {
                            grid.setPadding(want, grid.getPaddingTop(),
                                    want, grid.getPaddingBottom());
                            markText("gridpad-" + W, "grid=" + gw + " card=" + cw
                                    + " pad -> " + want + "/" + want);
                        }
                    }
                }
                // 对齐逻辑在上面（anc 之后）已处理，这里不再重复。
                markText("tint-" + W, "clip=" + card.getClipToOutline()
                        + " fg=" + (card.getForeground() == null ? "null" : "keep")
                        + " mixBg=" + (mix == null ? "-" : describe(mix.getBackground()))
                        + " color=#" + Integer.toHexString(MediaAlbumTint.color()));
                // 🔬 祖先链：那 12px 黑边如果不在这棵子树里，就在某个祖先上。
                StringBuilder anc = new StringBuilder();
                View p = mix;
                for (int i = 0; i < 8 && p != null; i++) {
                    int[] loc = new int[2];
                    p.getLocationInWindow(loc);
                    anc.append(i).append(' ').append(entryNameOf(p)).append(' ')
                       .append(p.getClass().getSimpleName())
                       .append(" x=").append(loc[0]).append(" y=").append(loc[1])
                       .append(" w=").append(p.getWidth()).append(" h=").append(p.getHeight())
                       .append(" bg=").append(describe(p.getBackground()))
                       .append(" fg=").append(describe(p.getForeground()))
                       .append(" pad=").append(p.getPaddingLeft()).append('/')
                       .append(p.getPaddingRight())
                       .append('\n');
                    p = p.getParent() instanceof View ? (View) p.getParent() : null;
                }
                markText("anc-" + W, anc.toString());

                // 🔴🔴 媒体卡右边缘对齐（用户要求：与下方组件右边缘对齐）
                //
                //   实测：rv_first 右边缘 1328，媒体卡右边缘 1273，左偏 55px。
                //   历史教训（都写在这儿，别再试）：
                //     × 把 GridItemContainer 的 padding 归零 → 卡片失去居中基准，左偏更严重
                //     × 改容器父级宽度 → 无效
                //   ✅ 现在只做 translationX 平移，完全不碰布局参数。
                //
                //   注意 getLocationInWindow 已含 translationX，
                //   否则每轮都会再累加一次、越挪越远。
                try {
                    if (false && mix != null) {
                        // ⚠ 已停用：按 GridItemContainer 右边缘对齐会把卡片往左推，
                        //   正是用户看到的「整体左偏」的来源。
                        View gridRef = null;
                        View cur = mix;
                        for (int g = 0; g < 8 && cur != null; g++) {
                            android.view.ViewParent up = cur.getParent();
                            if (!(up instanceof View)) break;
                            cur = (View) up;
                            if (cur.getClass().getSimpleName()
                                    .contains("GridItemContainer")) {
                                gridRef = cur;
                                break;
                            }
                        }
                        if (gridRef != null) {
                            int[] ml = new int[2];
                            int[] gl = new int[2];
                            mix.getLocationInWindow(ml);
                            gridRef.getLocationInWindow(gl);
                            int layoutRight = ml[0] - Math.round(mix.getTranslationX())
                                    + mix.getWidth();
                            int targetRight = gl[0] + gridRef.getWidth();
                            int wantTx = targetRight - layoutRight;
                            if (Math.abs(mix.getTranslationX() - wantTx) > 1) {
                                mix.setTranslationX(wantTx);
                                markText("align-" + W, "layoutR=" + layoutRight
                                        + " target=" + targetRight + " tx=" + wantTx);
                            }
                        } else {
                            markText("alignnogrid-" + W, "mixParent="
                                    + (mix.getParent() == null ? "null"
                                    : mix.getParent().getClass().getSimpleName()));
                        }
                    }
                } catch (Throwable t) {
                    markText("alignerr-" + W, String.valueOf(t));
                }

            } catch (Throwable t) {
                markText("tintfail-" + W, String.valueOf(t));
            }

            // 🎯 圆角收尾：MediaAlbumTint 那条路会在未播放时 setClipToOutline(false)、
            //   播放时 setBackground(专辑色 drawable)，都会破坏圆角。
            //   所以在上色逻辑之后**再补一次**，保证最终状态是圆角 + 透明底。
            // ⛔ 同上，View 层圆角修复已停用，改由 CcCornerLevelHook 统一处理。
            if (VIEW_CORNER_FIX_ENABLED) {
                try {
                    applyCornerToClipLayer(anchor);
                } catch (Throwable t) {
                    markText("cornerfix2fail-" + W, String.valueOf(t));
                }
            }

            final int btnW = Math.round(BTN_PITCH * W);
            boolean changed = false;

            // ① 播放键行：改成 wrap_content 居中，三个键等宽、不再平分
            if (LAYOUT_BUTTON_ROW && bottom != null
                    && bottom.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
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
            String[] names = LAYOUT_BUTTON_ROW
                    ? new String[]{N_PREV, N_PLAY, N_NEXT} : new String[0];
            for (String nm : names) {
                View b = findView(root, nm, 0);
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
            View cover = findView(root, N_COVER, 0);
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
            // 封面铺满 1:1：原生 XML 是 fitCenter，非正方形专辑图会留黑边
            if (cover instanceof android.widget.ImageView) {
                android.widget.ImageView civ = (android.widget.ImageView) cover;
                if (civ.getScaleType() != android.widget.ImageView.ScaleType.CENTER_CROP) {
                    civ.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
                    changed = true;
                }
                ensureCoverScaleHook(civ);
            }

            // ④ 投屏按钮：自绘矢量 + 按参考图校正尺寸/位置
            //
            //  参考实测（卡 530x524）：圆直径 139、圆心 (412,117)
            //   → 比例 直径 0.2623W、圆心 0.7774W / 0.2233H
            //
            //  🔴 位置用 translation 校正，**不改父容器的 layout 规则**。
            //     上一版用 marginEnd 定位：iv_right_icon 的父容器是 rl_top_parent
            //     [760,492][1288,898]，和卡片原点重合但高度不同，
            //     按卡片算出的边距套到它身上就把按钮推出了右边缘（被裁一半）。
            //     translation 只做视觉偏移，父容器怎么摆都不影响。
            View cast = findView(root, N_CAST, 0);
            if (cast instanceof android.widget.ImageView) {
                android.widget.ImageView iv = (android.widget.ImageView) cast;
                int d = Math.max(1, Math.round(CAST_SIZE * W));
                android.view.ViewGroup.LayoutParams lp = iv.getLayoutParams();
                if (lp != null) {
                    boolean ch2 = false;
                    if (lp.width != d) { lp.width = d; ch2 = true; }
                    if (lp.height != d) { lp.height = d; ch2 = true; }
                    if (ch2) {
                        iv.setLayoutParams(lp);
                        changed = true;
                    }
                }
                // 尺寸生效后按「卡片坐标系」校正圆心
                if (iv.getWidth() > 0 && iv.getHeight() > 0) {
                    int wantCx = Math.round(CAST_CX * W);
                    int wantCy = Math.round(CAST_CY * H);
                    int curCx = iv.getLeft() + iv.getWidth() / 2;
                    int curCy = iv.getTop() + iv.getHeight() / 2;
                    float tx = wantCx - curCx;
                    float ty = wantCy - curCy;
                    if (Math.abs(iv.getTranslationX() - tx) > 0.5f) {
                        iv.setTranslationX(tx);
                        changed = true;
                    }
                    if (Math.abs(iv.getTranslationY() - ty) > 0.5f) {
                        iv.setTranslationY(ty);
                        changed = true;
                    }
                }
                android.graphics.drawable.Drawable d0 = selfDrawable(cast.getContext());
                if (d0 != null && iv.getDrawable() != d0) {
                    iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                    iv.setImageDrawable(d0);
                    iv.setBackground(null);
                    changed = true;
                }
                // ⚠ 插件会给「未连接/未播放」状态的图标降透明度，
                //   导致自绘的纯白被压成灰（实测只剩约 200/255）。
                //   这里强制拉回不透明，否则永远比参考图暗一档。
                if (iv.getImageAlpha() != 255) iv.setImageAlpha(255);
                if (iv.getAlpha() != 1f) iv.setAlpha(1f);
                if (iv.getColorFilter() != null) iv.clearColorFilter();
            }

            // ④b 三个播放键的间距：按参考节距 0.286W 收紧
            //
            //  新版把三个键交给 lock_base 均分，实测中心距 176/177，
            //  而参考设计是 151（0.286W）——铺得太开，显得散。
            //  这里只动 prev/next 的 translation（play 不动）。
            //
            //  🔴 测量必须放到 post() 里做：apply() 是由 addOnLayoutChangeListener
            //     触发的，此刻布局还没提交，getLocationInWindow 读到的是**旧位置**
            //     （实测 cPrev=925 而真实是 876，差了 49px，位移方向全反）。
            //  🔴 绝对不能「先清零再测量」：清零后若此刻 getWidth() 还是 0，
            //     下面的判空会直接 return —— 位移已被清掉却没重设，
            //     三个键就回到原生布局往外散（用户报的「有时候会跑」正是这个）。
            //     现在改成不破坏原状态：读到的位置减去已有位移，失败则原样不动。
            {
                final View bp = findView(root, N_PREV, 0);
                final View bpl = findView(root, N_PLAY, 0);
                final View bn = findView(root, N_NEXT, 0);
                final int fw = W;
                if (bp != null && bpl != null && bn != null) {
                    final View poster = root;
                    // ⚠ 不能把 bp/bpl/bn 直接捕获进监听器：
                    //    控制中心是 RecyclerView，卡片会被回收复用，
                    //    复用后旧的 View 已经 detach，捕获的值就成了野指针，
                    //    新的一批按钮永远得不到校正。
                    //    改成每次 apply() 更新映射，监听器每次读最新值。
                    sBtnRows.put(poster, new BtnRow(bp, bpl, bn, fw));
                    // ⚠ 这里不做缩放（会和动画的 transform 打架，实测撑到 201px）。
                    //   缩放交给 onGlobalLayout：等动画结束（位置连续不变）再套。
                    //   动画中途的「灰色小图标」是原生状态，属于正常过渡，
                    //   我们不介入，避免抢动画导致忽大忽小。
                    // ⚠ 这里**不再**直接调 correctButtonPitch。
                    //    apply() 由 addOnLayoutChangeListener 触发，
                    //    而展开/收起动画每帧都会触发布局 ⇒ 这里若 post 一次
                    //    位移校正，就会在动画中间插一脚，
                    //    表现就是「按钮尺寸/位置在动画前后不一致」。
                    //    实际校正统一交给下面的 onGlobalLayout，
                    //    它内部会等「位置+宽度连续两帧不变」才动手。
                    if (sPitchWatched.add(poster)) {
                        poster.getViewTreeObserver().addOnGlobalLayoutListener(
                                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                                    @Override
                                    public void onGlobalLayout() {
                                        BtnRow row = sBtnRows.get(poster);
                                        if (row == null) return;
                                        // 🔴 动画期间**也要**套缩放。
                                        //   之前这里是「动画中直接 return」，
                                        //   理由是「别和动画抢 transform」。
                                        //   但实测动画/回收过程中会重新 bind 出
                                        //   未缩放的新实例，那些实例就一直是原生小尺寸，
                                        //   等动画结束才补 —— 中间那一段就是「小的」。
                                        //   setScaleX 只在值不同时才写，且 scale 是相对
                                        //   视图的、跟随 transform，不会和动画打架。
                                        int _n = MediaCardStyler.forceResetMediaButtons(poster.getRootView());
                                        // 🔍 诊断：记录每次复位处理了几个图标、poster 是哪个
                                        //   用来确认动画期间用的是不是同一棵子树。
                                        markText("reset-" + _n, "poster="
                                                + poster.getClass().getSimpleName()
                                                + " w=" + poster.getWidth()
                                                + " children=" + ((poster instanceof ViewGroup)
                                                ? ((ViewGroup) poster).getChildCount() : -1));
                                    }
                                });
                    }
                }
            }

            // ④c（已移除）曾误以为二级菜单按钮需要单独缩放。
            //   用户指出：视频里那段是**动画期间**，不是二级菜单静态态。
            //   动画期间按钮变小/错位，根因是布局每帧变化时
            //   缩放和位移跟着 getWidth() 重算。


            // ⑤ 标题：右移到参考左边缘 + 缩小字号
            View title = findView(root, N_TITLE, 0);
            if (title != null) {
                if (title.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
                    RelativeLayout.LayoutParams tp =
                            (RelativeLayout.LayoutParams) title.getLayoutParams();
                    float wantLeft = TITLE_LEFT * W;
                    int dx = Math.round(wantLeft - title.getLeft());
                    if (Math.abs(dx) > 2) {
                        // 🔴 必须是「相对原始 margin 的绝对修正」，不能累加。
                        //   原来写的是 tp.getMarginStart() + dx —— 每次 apply()
                        //   都在当前值上再加一次，动画期间 apply() 被调用几十次，
                        //   margin 就累加几十次，标题/歌手越推越远，
                        //   连带把整行挤偏 ⇒ 用户看到的「prev/next 错位」。
                        //   用 tag 记原始 margin，每轮都从它算目标值，天然幂等。
                        Object baseM = title.getTag(TAG_TITLE_BASE_MARGIN);
                        int baseMargin;
                        if (baseM instanceof Integer) {
                            baseMargin = (Integer) baseM;
                        } else {
                            baseMargin = tp.getMarginStart();
                            title.setTag(TAG_TITLE_BASE_MARGIN, baseMargin);
                        }
                        tp.setMarginStart(Math.max(0, baseMargin + dx));
                        title.setLayoutParams(tp);
                    }
                }
                if (title instanceof TextView) {
                    TextView tv = (TextView) title;
                    // 字号保持原生（用户要求：字号调回去，靠间距解决）。
                    // tag 存「原始字号」，保证每次布局都算出同一个目标值，
                    // 不会像之前那样在当前值上反复乘系数越缩越小。
                    Object base0 = tv.getTag(TAG_TITLE_SCALED);
                    float base;
                    if (base0 instanceof Float) {
                        base = (Float) base0;
                    } else {
                        base = tv.getTextSize();
                        tv.setTag(TAG_TITLE_SCALED, base);
                    }
                    float target = base;
                    if (Math.abs(tv.getTextSize() - target) > 0.5f) {
                        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, target);
                        changed = true;
                    }
                    // 单行 + 省略号 + 宽度不超卡片，杜绝横向溢出
                    if (tv.getMaxLines() != 1) { tv.setMaxLines(1); changed = true; }
                    if (tv.getEllipsize() != android.text.TextUtils.TruncateAt.END) {
                        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                        changed = true;
                    }
                    int maxW = Math.max(0, W - Math.round(TITLE_LEFT * W)
                            - Math.round(0.03f * W));
                    if (tv.getMaxWidth() != maxW) { tv.setMaxWidth(maxW); changed = true; }
                }
            }

            // ⑤b 歌手行：字号同样保持原生，只做宽度约束 + 单行省略
            View artist = findView(root, N_ARTIST, 0);
            if (artist instanceof TextView) {
                TextView av = (TextView) artist;
                if (av.getMaxLines() != 1) { av.setMaxLines(1); changed = true; }
                if (av.getEllipsize() != android.text.TextUtils.TruncateAt.END) {
                    av.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    changed = true;
                }
                int maxW2 = Math.max(0, W - Math.round(TITLE_LEFT * W)
                        - Math.round(0.03f * W));
                if (av.getMaxWidth() != maxW2) { av.setMaxWidth(maxW2); changed = true; }
                // ⑤b-2 歌手左边缘对齐歌名
                //  原生把歌手贴到封面左边（796），歌名在 809，
                //  差 13px 肉眼看得出来是「没对齐」。
                //  两者同在 rl_top_parent 下，getLeft() 可直接相减。
                if (title != null && title.getWidth() > 0 && av.getWidth() > 0
                        && av.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
                    RelativeLayout.LayoutParams ap =
                            (RelativeLayout.LayoutParams) av.getLayoutParams();
                    int dxa = title.getLeft() - av.getLeft();
                    if (Math.abs(dxa) > 1) {
                        // 同样不能累加：用 tag 记原始 margin，每轮从它算目标值。
                        Object bm = av.getTag(TAG_ARTIST_BASE_MARGIN);
                        int baseA;
                        if (bm instanceof Integer) {
                            baseA = (Integer) bm;
                        } else {
                            baseA = ap.getMarginStart();
                            av.setTag(TAG_ARTIST_BASE_MARGIN, baseA);
                        }
                        ap.setMarginStart(Math.max(0, baseA + dxa));
                        av.setLayoutParams(ap);
                        changed = true;
                    }
                }
            }

            // ⑤c 空状态：「未在播放」垂直居中到「封面底 ~ 播放键行顶」之间
            //
            //  空状态实测（卡 528x562）：封面底 y=238、播放键行顶 y=422，
            //  标题却贴在封面正下方（top=262），下面留了一大片空白。
            //  居中后 top=288，中心 330 = (238+422)/2。
            //
            //  ⚠ 只在空状态做；播放中必须把位移清零——
            //     否则歌名会被推走（用户要求歌名/歌手保持现在的排法）。
            //  「空状态」判据 = 歌手行为空：播放中 vivo 一定会填歌手，
            //  空状态只显示一行「未在播放」。
            float ty = 0f;
            boolean emptyState = true;
            if (artist instanceof TextView) {
                CharSequence cs = ((TextView) artist).getText();
                emptyState = cs == null || cs.toString().trim().isEmpty();
            }
            if (emptyState && cover != null && bottom != null
                    && title.getHeight() > 0
                    && cover.getBottom() > 0
                    && bottom.getTop() > cover.getBottom()) {
                int freeCenter = (cover.getBottom() + bottom.getTop()) / 2;
                ty = freeCenter - title.getHeight() / 2f - title.getTop();
            }
            if (Math.abs(title.getTranslationY() - ty) > 0.5f) {
                title.setTranslationY(ty);
                changed = true;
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
                    "/data/user_de/0/com.android.systemui/originchanger/");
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

    /**
     * 按资源名解析媒体卡插件里的 view id。
     *
     * 系统更新会改数字 id（2026-12-12 已发生一次，全部失效），但资源名稳定，
     * 所以优先按名字找；名字也找不到时才退回旧数字 id。
     */
    private static int idByName(View root, String name) {
        try {
            int id = root.getResources().getIdentifier(name, "id", PKG_MIX);
            if (id != 0) return id;
        } catch (Throwable ignored) {
        }
        try {
            int id = root.getContext().getResources()
                    .getIdentifier(name, "id", PKG_MIX);
            if (id != 0) return id;
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * 按资源名找 view。
     *
     * 🔴 2026-12-12 系统更新后的实测教训：
     *   {@code getIdentifier(name, "id", "com.vivo.musicmixcard")} 对插件资源
     *   **恒返回 0**（musicmixcard 以插件方式加载，Resources 的 package 与宿主不同）。
     *   上一版"按名字解析"其实一直没生效，全靠数字兜底 ID 顶着，
     *   所以 cover/cast/title/artist 四个在探针里全是 false。
     *
     *   正确做法：遍历视图树，用 {@code getResourceEntryName(id)} 反查名字。
     *   资源**名字**跨版本稳定，数字 ID 每次都变，所以这是唯一可靠的锚点。
     */
    private static View findView(View root, String name, int fallback) {
        View v = findByEntryName(root, name);
        if (v != null) return v;
        int id = idByName(root, name);
        if (id != 0) {
            v = root.findViewById(id);
            if (v != null) return v;
        }
        return fallback != 0 ? root.findViewById(fallback) : null;
    }

    /** 视图树里按资源条目名查找（深度优先）。 */
    private static View findByEntryName(View root, String name) {
        if (root == null || name == null) return null;
        if (name.equals(entryNameOf(root))) return root;
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) root;
            int n = g.getChildCount();
            for (int i = 0; i < n; i++) {
                View f = findByEntryName(g.getChildAt(i), name);
                if (f != null) return f;
            }
        }
        return null;
    }

    /** 资源条目名缓存（getResourceEntryName 是字符串表查询，别每次布局都重查）。 */
    private static final java.util.Map<View, String> NAME_CACHE =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, String>());

    /** 已挂过间距校正的卡片（WeakSet，避免重复挂全局布局监听） */
    private static final java.util.Set<View> sPitchWatched =
            java.util.Collections.newSetFromMap(
                    new java.util.WeakHashMap<View, Boolean>());

    /**
     * 每张卡当前那一批按钮。
     *
     * 卡片会被 RecyclerView 回收复用，按钮 View 会换新，
     * 所以监听器不能捕获旧值，必须每次从这张表里取最新的。
     */
    private static final class BtnRow {
        final View prev;
        final View play;
        final View next;
        final int w;
        /** 上次执行校正的时间戳，用于 onGlobalLayout 节流。 */
        long lastRun;
        /** 上次观测到的「位置+宽度」签名，用于判断动画是否还在进行。 */
        long lastSig;
        /** 签名连续不变的次数，达到阈值才认为动画结束。 */
        int settleCount;

        BtnRow(View p, View pl, View n, int w) {
            this.prev = p;
            this.play = pl;
            this.next = n;
            this.w = w;
        }
    }

    private static final java.util.Map<View, BtnRow> sBtnRows =
            new java.util.WeakHashMap<View, BtnRow>();

    /*
     * correctButtonPitchNow / correctButtonPitch 已删除。
     *
     * 它们试图把 prev/next 收到一个算出来的「参考节距」上，但基准来自
     * 「缩放后的视觉中心 - translationX」，图标放大 1.8 倍后这个减法
     * 还原不出真正的布局中心，每轮调用基准都不同 → 位移被越推越大，
     * 表现为「prev/next 往两边钻」且大小看着不一致。
     *
     * 实测原生布局本来就是对称的（中心 884/1036/1189，节距 152/153），
     * 根本不需要挪位置。现在统一用 MediaCardStyler.forceResetMediaButtons()：
     * 位移清零 + 缩放固定，幂等，不会被动画或 item 回收打乱。
     */

    /*
     * iconVisualCenterAbsX / findIconIn 已删除（只服务于上面那套节距校正）。
     * 它们读的是「缩放后的视觉中心」，配合 translationX 反推布局位置，
     * 在图标被放大 1.8 倍后本身就不准，正是「往两边钻」的来源。
     */
    /** 按类名（简名包含）在子树里找第一个 View。 */
    private static View findByClass(View root, String simpleName) {
        if (root == null) return null;
        if (root.getClass().getSimpleName().contains(simpleName)) return root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByClass(g.getChildAt(i), simpleName);
                if (r != null) return r;
            }
        }
        return null;
    }

    /**
     * 媒体卡右边缘对齐到 GridItemContainer 右边缘。
     *
     * 用户要求：媒体卡右边缘要和下方组件（连接中心等）右边缘对齐。
     * 实测：rv_first 右边缘 1328，媒体卡右边缘 1273 → 左偏 55px。
     *
     * 只用 translationX 平移，完全不改布局参数：
     *   × 改 GridItemContainer padding → 卡片失去居中基准，反而更偏
     *   × 改容器父级宽度 → 无效
     *
     * getLocationInWindow 已含 translationX，必须先减掉它，
     * 否则每轮都会再累加一次、越挪越远。
     */
    private static void alignToGrid(View from) {
        markText("aligncalled", from == null ? "from=null" : "from="
                + from.getClass().getSimpleName());
        try {
            if (from == null) return;
            View mix = null, grid = null;
            View cur = from;
            for (int i = 0; i < 10 && cur != null; i++) {
                String n = cur.getClass().getSimpleName();
                String e = entryNameOf(cur);
                if (mix == null && (("mix_music_container".equals(e))
                        || n.contains("VivoQsMixMusicContainer"))) {
                    mix = cur;
                }
                // 网格容器：类名匹配，或回去按 id 名匹配
                if (grid == null && (n.contains("GridItemContainer")
                        || "GridItemContainer".equals(e))) {
                    grid = cur;
                }
                if (mix != null && grid != null) break;
                android.view.ViewParent up = cur.getParent();
                cur = up instanceof View ? (View) up : null;
            }
            if (mix == null || grid == null) {
                try {
                    View rootView = from.getRootView();
                    if (mix == null) mix = findView(rootView, "mix_music_container", 0);
                    // grid 必须从 mix 的祖先链上找，不能全树找第一个
                    // （全树第一个是连接区那张卡的网格容器）
                    if (grid == null && mix != null) grid = findByClass(mix, "GridItemContainer");
                } catch (Throwable ignored) {
                }
            }
            if (mix == null || grid == null) {
                markText("alignskip", "mix=" + (mix == null ? "null" : "ok")
                        + " grid=" + (grid == null ? "null" : "ok"));
                return;
            }
            int[] ml = new int[2];
            int[] gl = new int[2];
            mix.getLocationInWindow(ml);
            // 🎯 对齐基准不是 rv_first（那是 RecyclerView 边界 1328，
            //    中间还夹着条目的左右内边距），而是**连接中心那条卡片的右边缘**，
            //    用户要的就是「跟下方组件右边缘对齐」。
            View refCard = findView(from.getRootView(), "vivo_super_qs_connect_group", 0);
            if (refCard == null) refCard = findView(from.getRootView(), "connect_center", 0);
            if (refCard == null) refCard = findView(from.getRootView(), "sleep_mode", 0);
            View target = refCard != null ? refCard : grid;
            target.getLocationInWindow(gl);
            int layoutRight = ml[0] - Math.round(mix.getTranslationX()) + mix.getWidth();
            int targetRight = gl[0] + target.getWidth();
            int wantTx = targetRight - layoutRight;
            markText("alignref", "ref=" + target.getClass().getSimpleName()
                    + " targetR=" + targetRight + " layoutR=" + layoutRight);
            if (Math.abs(wantTx) < 400
                    && Math.abs(mix.getTranslationX() - wantTx) > 1) {
                mix.setTranslationX(wantTx);
                markText("align", "layoutR=" + layoutRight + " target=" + targetRight
                        + " tx=" + wantTx);
            }
        } catch (Throwable t) {
            markText("alignerr", String.valueOf(t));
        }
    }

    /**
     * hook 容器的 dispatchDraw：super 之后补画专辑色。
     *
     * 只在声明类是 vivo 自己的类时才调用（外面已经判过）。
     */
    private static volatile View sCoverIv;
    private static volatile boolean sCoverScaleHooked;

    /** 插件每次换图会调用 setScaleType(FIT_CENTER) 把铺满改回留边，这里拦成 CENTER_CROP */
    private static void ensureCoverScaleHook(android.widget.ImageView iv) {
        sCoverIv = iv;
        if (sCoverScaleHooked || sXp == null) return;
        sCoverScaleHooked = true;
        try {
            java.lang.reflect.Method m = android.widget.ImageView.class
                    .getDeclaredMethod("setScaleType", android.widget.ImageView.ScaleType.class);
            sXp.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        Object[] args = chain.getArgs().toArray();
                        if (self == sCoverIv && args.length > 0) {
                            args[0] = android.widget.ImageView.ScaleType.CENTER_CROP;
                            return chain.proceed(args);
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            Safety.fail("cc-cover-scale", t);
        }
    }

    private static void hookDispatchDraw(XposedInterface xposed,
                                         java.lang.reflect.Method m,
                                         final CcBigCardCorner.LogSink sink) {
        try {
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();   // 先让原生把玻璃画完
                    try {
                        Object self = chain.getThisObject();
                        Object[] args = chain.getArgs().toArray();
                        if (self instanceof View && args.length > 0
                                && args[0] instanceof android.graphics.Canvas
                                && ALBUM_TINT_ENABLED) {
                            MediaAlbumTint.drawOver((View) self,
                                    (android.graphics.Canvas) args[0]);
                            mark("drawover");
                        }
                    } catch (Throwable ignored) {
                    }
                    return r;
                }
            });
            sink.log(android.util.Log.INFO, TAG, "hooked dispatchDraw -> drawOver");
        } catch (Throwable t) {
            sink.log(android.util.Log.WARN, TAG, "hookDispatchDraw failed: " + t);
        }
    }

    /** 诊断用：把子树每层的 id 名/类/位置/尺寸/背景/前景写成文本。 */
    private static String dumpTree(View v, int depth) {
        StringBuilder sb = new StringBuilder();
        if (depth > 5) return sb.toString();
        for (int i = 0; i < depth; i++) sb.append("  ");
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        sb.append(entryNameOf(v)).append(' ').append(v.getClass().getSimpleName())
          .append(" absX=").append(loc[0]).append(" absY=").append(loc[1])
          .append(" W=").append(v.getWidth()).append(" H=").append(v.getHeight())
          .append(" bg=").append(describe(v.getBackground()))
          .append(" fg=").append(describe(v.getForeground()))
          .append('\n');
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                sb.append(dumpTree(g.getChildAt(i), depth + 1));
            }
        }
        return sb.toString();
    }

    private static String describe(android.graphics.drawable.Drawable d) {
        if (d == null) return "-";
        String n = d.getClass().getSimpleName();
        if (d instanceof android.graphics.drawable.ColorDrawable) {
            int c = ((android.graphics.drawable.ColorDrawable) d).getColor();
            return n + "#" + Integer.toHexString(c) + "(a=" + (c >>> 24) + ")";
        }
        return n;
    }

    /** 从 v 自身开始往上找指定资源名的祖先（含自身），最多 maxDepth 层。 */
    private static View findAncestorByName(View v, String name, int maxDepth) {
        View p = v;
        for (int i = 0; i < maxDepth && p != null; i++) {
            if (name.equals(entryNameOf(p))) return p;
            p = p.getParent() instanceof View ? (View) p.getParent() : null;
        }
        return null;
    }

    private static String entryNameOf(View v) {
        String cached = NAME_CACHE.get(v);
        if (cached != null) return cached.isEmpty() ? null : cached;
        String name = null;
        try {
            int id = v.getId();
            if (id != 0 && id != View.NO_ID) {
                name = v.getResources().getResourceEntryName(id);
            }
        } catch (Throwable ignored) {
        }
        NAME_CACHE.put(v, name == null ? "" : name);
        return name;
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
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
