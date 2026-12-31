package com.android.originchanger;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

/**
 * 二级展开/收起动画 —— 修正 scaleX 的计算源头（2026-12-26 第六版）
 *
 * ══════════════════════════════════════════════════════════════
 * 症状（用户实测视频，1080×2376，逐帧量白色填充宽度）
 * ══════════════════════════════════════════════════════════════
 *   一级静止 92 → 按下 100 → 🔴 动画首帧 90（瞬间跳窄）
 *   二级静止 164 → 🔴 收起末帧 84 → 一级静止 93
 *
 *   展开起点 90 而一级按下是 100，收起终点 84 而一级静止是 92。
 *   用户原话：「在动画初始阶段变成窄的系统原生滑条」。
 *
 * ══════════════════════════════════════════════════════════════
 * 根因（本轮定位，唯一问题）
 * ══════════════════════════════════════════════════════════════
 * vivo 用【磁贴宽度】算 scaleX，但一级真正显示的是【滑条 View 宽度】：
 *
 *   mFrom = VivoSuperQSTileCustomViewImpl  224 × 560   s=1.08
 *   mHost = VivoQsBrightnessSeekBar        249 × 560   ← 滑条，比磁贴宽 25px
 *   mBar  = VivoQsBrightnessDetailSeekBar  440 × 1200  ← 二级容器
 *
 *   vivo 原式（VivoQsBarDetail.showWithAnim L2887-2920）：
 *       v9 = mFrom.getWidth() * mHost.getScaleX() / mBar.getWidth()
 *          = 224 * 1.08 / 440 = 0.5498          ← 少算了 25px
 *
 *   应为：
 *       v9 = mHost.getWidth() * mHost.getScaleX() / mBar.getWidth()
 *          = 249 * 1.08 / 440 = 0.6112          ✅
 *
 *   验证：二级填充 328px × 0.5498 = 180px（实测首帧 180 ✅ 即 540 尺度 90）
 *         二级填充 328px × 0.6112 = 200px（实测一级按下 200 ✅）
 *   收起：328px × (249/440)    = 186px（实测一级静止 184 ✅）
 *
 *   ⇒ 高度两边都是 560，scaleY 本来就对，只有 scaleX 错，只改 X。
 *
 * ══════════════════════════════════════════════════════════════
 * ⚠ 为什么不能只改 scaleX —— pivot 补偿
 * ══════════════════════════════════════════════════════════════
 *   mTo 的 pivot = (0,0)（treeTo 实测），缩放是【左缘锚定】。
 *   直接把 scaleX 放大 11% 会让滑条中心右移 13.5px，
 *   把「宽度跳变」换成「横向跳变」，等于没修好。
 *
 *   设一级原值 a、修正后 b、面板宽 W，动画插值：
 *       s_old(t) = a + (1-a)t      s_new(t) = b + (1-b)t
 *   要保持中心不动，需要 pivotX(1 - s_new) = -W(s_new - s_old)/2，
 *   代入得：
 *
 *       pivotX = -W(b-a) / (2(1-b))      ← 与 t 无关的常数！
 *
 *   展开：-440×0.06138/(2×0.38882) = -34.73
 *   收起：-440×0.05682/(2×0.43409) = -28.79
 *
 *   验证 t=0 左缘 = L + 251 - 34.73×(1-0.6112) = L + 237.5
 *        ⇒ 中心 = L + 237.5 + 268.9/2 = L + 372 = 原来 L+251+242/2 ✅
 *        t=1 时 1-s = 0，pivot 自动失效，终点位置不受影响 ✅
 *
 *   ⚠ 只改 pivotX，绝不动 pivotY / translation（translation 的
 *     getByLine(251, 0, t) 原样放行，公式与它无关）。
 *
 * ══════════════════════════════════════════════════════════════
 * 轴判定（必须可靠，改错 scaleY 会让面板高 12%）
 * ══════════════════════════════════════════════════════════════
 *   lambda 里固定先 X 后 Y：
 *     L72  getByLine(1.0f, p1, t) → mTo.setScaleX    ← p1 = scaleX_target
 *     L80  getByLine(1.0f, p2, t) → mTo.setScaleY    ← p2 = scaleY_target
 *   每个 ValueAnimator 回调固定产生 2 次缩放调用（4 个面板同时动画 ⇒ 8 次/帧）。
 *
 *   双重校验，两者一致才改，否则原样放行（宁可不动，不可改错）：
 *     ① 顺序：第奇数个缩放调用 = X，第偶数个 = Y
 *     ② 数值：|a - mFrom.w*s/mBar.w| < 0.02 且比 Y 的候选值更接近
 *
 *   反例（已验证会被挡住）：若 mFrom.getScaleX() 读到旧的 1.0，
 *   Y 值 0.504 会贴近 X 候选 0.509，但此时顺序是「Y」⇒ 放行不动。
 *
 * 🔴 已排除的错误做法（勿重犯）
 *   1. hook initFakeIcon(FF)V —— 空方法（.locals 0 / return-void）
 *   2. 把返回值冻结成 1.0 或 0.5498 —— 面板全程一个尺寸，用户明确要大小不同
 *   3. 单独改 mTo.setScaleX —— 破坏 translation 补偿，面板错位
 *   4. 改 getByLine 的 translation/radius 调用 —— 与本次问题无关
 *   5. 以为自绘滑条 CcIosSliderView 在动画链里 —— 它根本没启用
 */
final class CcAnimScaleFlat {

    private static final String TAG = "CcAnimScaleFlat";

    private static final String CLS_TRANSITION_LAYOUT =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsTransitionLayout";

    private static final String CLS_BAR_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBarDetail";

    /** 缩放动画的满值端点。 */
    private static final float ONE = 1.0f;

    /** 数值匹配容差（X 候选与 Y 候选相差约 0.042，0.02 可干净区分）。 */
    private static final float MATCH_TOL = 0.02f;

    /** 总开关。 */
    private static final boolean ENABLED = true;

    private static int fixCount;
    private static int skipCount;
    private static int showCount;

    private static Class<?> sBarDetailCls;

    /** 顺序计数器：第奇数个缩放调用是 X 轴，第偶数个是 Y 轴。 */
    private static boolean sNextIsX = true;

    private static final java.util.Map<String, java.lang.reflect.Field> FIELD_CACHE =
            new java.util.HashMap<>();

    /** pivot 去重，避免每帧重复 setPivotX 触发多余重绘。 */
    private static final java.util.Map<android.view.View, Float> PIVOT_CACHE =
            new java.util.WeakHashMap<>();

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcAnimScaleFlat() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (!ENABLED) {
            markText("disabled", "ENABLED=false");
            sink.log(Log.INFO, TAG, "disabled");
            return;
        }
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> tlCls = Class.forName(CLS_TRANSITION_LAYOUT, false, pluginCl);
            sBarDetailCls = Class.forName(CLS_BAR_DETAIL, false, pluginCl);

            java.lang.reflect.Method m = tlCls.getDeclaredMethod(
                    "getByLine", float.class, float.class, float.class);
            m.setAccessible(true);

            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        if (!sBarDetailCls.isInstance(self)) {
                            return chain.proceed();
                        }
                        float start = ((Number) chain.getArg(0)).floatValue();
                        float end = ((Number) chain.getArg(1)).floatValue();
                        float t = ((Number) chain.getArg(2)).floatValue();

                        // 缩放插值：一端恰好 1.0，另一端在 (0,2) 且偏离 1.0 超过 0.05
                        boolean startIsOne = Math.abs(start - ONE) <= 1e-4f;
                        boolean endIsOne = Math.abs(end - ONE) <= 1e-4f;
                        boolean startInRange = start > 0f && start < 2f;
                        boolean endInRange = end > 0f && end < 2f;

                        boolean isOpen = endIsOne && startInRange
                                && Math.abs(start - ONE) > 0.05f;
                        boolean isHide = startIsOne && endInRange
                                && Math.abs(end - ONE) > 0.05f;

                        if (!isOpen && !isHide) {
                            return chain.proceed();
                        }

                        // ── 到这里确定是缩放调用，翻转轴计数器 ──
                        boolean orderIsX = sNextIsX;
                        sNextIsX = !sNextIsX;

                        float a = isOpen ? start : end;

                        android.view.View to = readView(self, "mTo");
                        android.view.View from = readView(self, "mFrom");
                        android.view.View host = readView(self, "mHost");
                        android.view.View bar = readView(self, "mBar");
                        if (to == null || from == null || host == null || bar == null) {
                            noteSkip(a, orderIsX, "nullview");
                            return chain.proceed();
                        }
                        int fw = from.getWidth(), fh = from.getHeight();
                        int hw = host.getWidth(), hh = host.getHeight();
                        int bw = bar.getWidth(), bh = bar.getHeight();
                        if (fw <= 0 || fh <= 0 || hw <= 0 || hh <= 0 || bw <= 0 || bh <= 0) {
                            noteSkip(a, orderIsX, "zero fw=" + fw + " hw=" + hw
                                    + " bw=" + bw + " bh=" + bh);
                            return chain.proceed();
                        }

                        // 磁贴按压缩放（实测 1.08，与 vivo 算 scaleX 用的同一个值）
                        float sx = from.getScaleX();
                        float sy = from.getScaleY();

                        // 数值判定：X 候选 = 磁贴宽×s/二级宽，Y 候选 = 磁贴高×s/二级高
                        float expX = fw * sx / bw;
                        float expY = fh * sy / bh;
                        boolean valueIsX = Math.abs(a - expX) <= MATCH_TOL
                                && Math.abs(a - expX) < Math.abs(a - expY);

                        // 双重校验：顺序与数值必须一致，否则放行不动
                        if (orderIsX != valueIsX) {
                            noteSkip(a, orderIsX, "disagree expX=" + expX
                                    + " expY=" + expY + " sx=" + sx + " sy=" + sy);
                            return chain.proceed();
                        }
                        if (!valueIsX) {
                            // 正常路径：Y 轴，高度两边相同，不需要修正
                            return chain.proceed();
                        }

                        // ── X 轴：把 224 换成滑条实宽 249 ──
                        float b = hw * sx / bw;
                        if (b <= 0f || b >= 1f) {
                            noteSkip(a, orderIsX, "b=" + b);
                            return chain.proceed();
                        }
                        int W = to.getWidth();
                        if (W <= 0) {
                            noteSkip(a, orderIsX, "W=" + W);
                            return chain.proceed();
                        }

                        // pivot 补偿：保持横向中心不随放大而漂移
                        float pivot = -W * (b - a) / (2f * (1f - b));
                        applyPivot(to, pivot);

                        float ret = isOpen
                                ? (b + (ONE - b) * t)
                                : (ONE + (b - ONE) * t);

                        if (fixCount < 40) {
                            fixCount++;
                            markText("fix-" + fixCount,
                                    (isOpen ? "open" : "hide")
                                            + " a=" + a + " b=" + b
                                            + " k=" + (hw / (float) fw)
                                            + " pivot=" + pivot
                                            + " t=" + t + " -> " + ret
                                            + " fw=" + fw + " hw=" + hw + " bw=" + bw
                                            + " sx=" + sx
                                            + " self=" + self.getClass().getSimpleName());
                        }
                        return ret;
                    } catch (Throwable e) {
                        Safety.fail("anim-scale-flat", e);
                        return chain.proceed();
                    }
                }
            });

            // 🔍 观察：showWithAnim 返回后三个关键 View 的实际状态（不改值）
            java.lang.reflect.Method showM = sBarDetailCls.getDeclaredMethod("showWithAnim");
            showM.setAccessible(true);
            xposed.hook(showM).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object ret = chain.proceed();
                    try {
                        if (showCount < 3) {
                            showCount++;
                            Object self = chain.getThisObject();
                            markText("show-" + showCount,
                                    "to=" + desc(readView(self, "mTo"))
                                            + " from=" + desc(readView(self, "mFrom"))
                                            + " host=" + desc(readView(self, "mHost"))
                                            + " bar=" + desc(readView(self, "mBar"))
                                            + " self=" + self.getClass().getSimpleName());
                            if (showCount <= 2) {
                                markText("treeTo-" + showCount, dumpTree(readView(self, "mTo"), 0));
                            }
                        }
                    } catch (Throwable e) {
                        Safety.fail("anim-scale-flat-show", e);
                    }
                    return ret;
                }
            });

            markText("installed", "ok FIX_SCALEX pivot-compensated");
            sink.log(Log.INFO, TAG, "installed: 二级动画 scaleX 修正 + pivot 补偿");
        } catch (Throwable e) {
            markText("installfail", String.valueOf(e));
            sink.log(Log.WARN, TAG, "install skip: " + e);
        }
    }

    /** pivot 去重写入。 */
    private static void applyPivot(android.view.View to, float pivot) {
        try {
            Float last = PIVOT_CACHE.get(to);
            if (last != null && Math.abs(last - pivot) < 1e-4f) return;
            to.setPivotX(pivot);
            PIVOT_CACHE.put(to, pivot);
        } catch (Throwable ignored) {
        }
    }

    /** 放行时的诊断记录（限 20 条）。 */
    private static void noteSkip(float a, boolean orderIsX, String why) {
        try {
            if (skipCount < 20) {
                skipCount++;
                markText("skip-" + skipCount,
                        "a=" + a + " orderIsX=" + orderIsX + " " + why);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 只读：递归 dump 视图子树。 */
    private static String dumpTree(android.view.View v, int depth) {
        StringBuilder sb = new StringBuilder();
        int[] loc = new int[2];
        if (v != null) {
            v.getLocationOnScreen(loc);
            sb.append("ROOT@").append(loc[0]).append(',').append(loc[1])
                    .append(" pivot=").append(v.getPivotX()).append(',')
                    .append(v.getPivotY())
                    .append(" trans=").append(v.getTranslationX()).append(',')
                    .append(v.getTranslationY())
                    .append(" alpha=").append(v.getAlpha())
                    .append('\n');
        }
        walk(v, depth, sb);
        return sb.toString();
    }

    private static void walk(android.view.View v, int depth, StringBuilder sb) {
        if (v == null) return;
        for (int i = 0; i < depth; i++) sb.append("  ");
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        sb.append(v.getClass().getSimpleName())
                .append(' ').append(v.getWidth()).append('x').append(v.getHeight())
                .append(" @").append(loc[0]).append(',').append(loc[1])
                .append(" s=").append(v.getScaleX()).append(',').append(v.getScaleY())
                .append(" vis=").append(v.getVisibility())
                .append('\n');
        if (depth > 6) return;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                walk(g.getChildAt(i), depth + 1, sb);
            }
        }
    }

    /** 只读：沿继承链取 View 字段（mTo/mFrom/mHost/mBar）。字段对象缓存复用。 */
    private static android.view.View readView(Object self, String name) {
        if (self == null) return null;
        try {
            java.lang.reflect.Field f = FIELD_CACHE.get(name);
            if (f == null) {
                Class<?> c = self.getClass();
                while (c != null) {
                    try {
                        f = c.getDeclaredField(name);
                        break;
                    } catch (NoSuchFieldException e) {
                        c = c.getSuperclass();
                    }
                }
                if (f == null) return null;
                f.setAccessible(true);
                FIELD_CACHE.put(name, f);
            }
            Object v = f.get(self);
            return v instanceof android.view.View ? (android.view.View) v : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 只读：View 的描述（宽高 + 缩放 + 可见性）。 */
    private static String desc(android.view.View v) {
        if (v == null) return "null";
        return v.getClass().getSimpleName()
                + "(" + v.getWidth() + "x" + v.getHeight()
                + ",s=" + v.getScaleX() + "," + v.getScaleY()
                + ",a=" + v.getAlpha()
                + ",vis=" + v.getVisibility() + ")";
    }

    /** 落盘标记（同包内可复用）。 */
    static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "animflat." + name + ".mark");
            java.io.FileWriter w = new java.io.FileWriter(f);
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
