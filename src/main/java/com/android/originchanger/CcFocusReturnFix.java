package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;

import java.io.FileWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 修复「睡眠（专注模式）详情页返回时跳变、用的还是原大小」。
 * 机制：VivoFocusModeDetailLayout.hideWithAnim() 会把一级真实胶囊 mFrom 隐藏，
 * 由 FocusItemListView 里的假胶囊 mFakeItem 播放收起动画；假胶囊终点矩形宽高
 * 是写死的原生资源 VivoFocusDetailItemView.groupWidth / groupHeight
 * （0x77071fb7 / 0x77071fba，经 getFixedDimensionPixelOffset 读取，未经我们的
 * CcGridTuner 定制），而真实胶囊是定制后的尺寸，交接瞬间大小/位置不一致而跳变。
 * 修法：hideWithAnim() 执行前，把 mFakeItem.groupWidth/groupHeight 改成
 * 一级真实胶囊 mFrom（getIconWithBackground() 背景 View）的实测宽高。
 * 因 updateSize(FZ) 的插值是从 coverWidth×measuredHeight 四边对称收到
 * groupWidth×groupHeight，且 ScrollView 位移终点把假胶囊中心对齐到 mFrom 中心，
 * 收尾矩形将与真实胶囊完全重合，零跳变。仅启动/少量诊断写盘，运行期零 IO。
 */
final class CcFocusReturnFix {
    private static final String OUT = "/data/user_de/0/com.android.systemui/originchanger/focus_return_fix.txt";
    private static int logged = 0;

    static void install(XposedInterface xposed, ClassLoader cl) {
        try {
            Class<?> layout = Class.forName("com.vivo.systemuiplugin.systemui.qs.VivoFocusModeDetailLayout", false, cl);
            Method hide = layout.getDeclaredMethod("hideWithAnim");
            hide.setAccessible(true);
            xposed.hook(hide).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    try { fix(self); } catch (Throwable ignored) {}
                    return chain.proceed();
                }
            });
            // updateSize(FZ) 每帧被动画回调调用；打印 measured 与 groupHeight 是否一致
            Class<?> itemView = Class.forName("com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoFocusDetailItemView", false, cl);
            Method upd = itemView.getDeclaredMethod("updateSize", float.class, boolean.class);
            upd.setAccessible(true);
            xposed.hook(upd).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    try { watchUpdate(self, chain.getArg(0)); } catch (Throwable ignored) {}
                    return chain.proceed();
                }
            });
            Class<?> itemView2 = Class.forName("com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoFocusDetailItemView", false, cl);
            Method upd4 = itemView2.getDeclaredMethod("updateSize", float.class, float.class, float.class, float.class, int.class);
            upd4.setAccessible(true);
            xposed.hook(upd4).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    // 注意：VivoFocusModeFake 覆盖了 updateSize(FFFFI)，假胶囊走的是
                    // 子类方法，这里的基类 hook 不负责改参数（dx 修正在子类 hook 里做）。
                    Object r = chain.proceed();
                    try { watchRect(self); } catch (Throwable ignored) {}
                    return r;
                }
            });
            // 假胶囊 VivoFocusModeFake 覆盖了 updateSize(FFFFI)（先 invoke-super 再
            // 用 mFakeTile.setScaleX），基类 hook 不生效 —— 必须在子类上挂，才能把
            // 左右边界一起左移 dxFix。否则终点仍在 cover 居中（偏右 endLeft=272），
            // 用户看到的就是「回来时偏右的小胶囊，然后左跳回原位」。
            Class<?> fakeCls = Class.forName("com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoFocusModeFake", false, cl);
            Method upd4fake = fakeCls.getDeclaredMethod("updateSize", float.class, float.class, float.class, float.class, int.class);
            upd4fake.setAccessible(true);
            xposed.hook(upd4fake).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    try {
                        float pp = curP;
                        if (pp >= 0f && fromLeft > 0) {
                            // rect 保持系统居中公式不动（mFakeTile 以同中心 pivot 做
                            // scaleX，rect 一旦离开中心，内容就跟着 tile 中心跑位 →
                            // 就是 build83/84 的「往右缩」）。改为平移整个 fake view：
                            //   Δ(p) = (fromLeft - v4) * (1-p),  v4 = (cov-gw)/2 = 272.5
                            // p=1 → 0（满宽 0..1096 不动）；p=0 → -132 → 窗口 140..692
                            // 与真胶囊重合。rect 与 tile 一起平移 → 内容不跑位。
                            // 只在窗口位置确实偏离目标时才 set（避免每帧无谓 invalidate）。
                            int gw = gwOfUnsafe(self);
                            float cov = 1096f;
                            try {
                                Field fc = findField(self.getClass(), "coverWidth");
                                if (fc != null) { float c = fc.getFloat(self); if (c > 1f) cov = c; }
                            } catch (Throwable ignored) {}
                            float v4 = (cov - gw) * 0.5f;
                            float wantWx = (fromLeft - v4) * (1f - pp);
                            float baseX = layoutXof(self);
                            float wantTx = wantWx - baseX;
                            View vv = (View) self;
                            if (Math.abs(vv.getTranslationX() - wantTx) > 0.5f) {
                                vv.setTranslationX(wantTx);
                            }
                            Object r = chain.proceed();
                            try { watchRect(self); } catch (Throwable ignored) {}
                            return r;
                        }
                    } catch (Throwable ignored) {}
                    Object r = chain.proceed();
                    try { watchRect(self); } catch (Throwable ignored) {}
                    return r;
                }
            });
            append("CcFocusReturnFix installed\n");
        } catch (Throwable t) {
            append("CcFocusReturnFix install err " + t + "\n");
        }
    }


    private static void fix(Object layout) throws Throwable {
        // 每次返回重新对齐一次（位置/尺寸可能因横竖屏或面板变化）
        tyInit = false;
        Object fromObj = fieldUp(layout, "mFrom");
        if (!(fromObj instanceof View)) return;
        View from = (View) fromObj;
        Object itemGroup = fieldUp(layout, "mItemGroup");
        if (itemGroup == null) return;
        int w = from.getWidth();
        int h = from.getHeight();
        if (w <= 0 || h <= 0) return;
        Object fake = fieldUp(itemGroup, "mFakeItem");
        if (fake == null) return;
        Field fw = findField(fake.getClass(), "groupWidth");
        Field fh = findField(fake.getClass(), "groupHeight");
        if (fw == null || fh == null) return;
        int oldW = fw.getInt(fake);
        int oldH = fh.getInt(fake);
        boolean changed = oldW != w || oldH != h;
        if (changed) {
            fw.setInt(fake, w);
            fh.setInt(fake, h);
        }
        // 注意：不要改 coverWidth —— mFakeTile（画真正内容的那层）在 view 内的
        // 布局位置是固定的，不随 rect 变；改 coverWidth 只挪 rect 不挪 tile →
        // 内容（床图标/文字）与背景不同步，实测终点偏右 102px（build86 的 276）。
        // 正确做法是移动整个 fake view（rect 与 tile 一起动），见 updateSize hook。
        // 关键：VivoFocusDetailItemView.updateSize(FZ) 用 getMeasuredHeight() 与
        // groupHeight 算上下边（(measH - groupH)/2）；两者不相等时胶囊会超出自身
        // View 边界 → 上下被裁（实测返回后 168px vs 正常 186px）。必须让假胶囊的
        // measured 高度也等于 groupHeight，否则「下半被裁切」。
        View fakeView = (View) fake;
        boolean sizeFixed = false;
        if (fakeView.getHeight() != h || fakeView.getMeasuredHeight() != h) {
            try {
                ViewGroup.LayoutParams lp = fakeView.getLayoutParams();
                if (lp != null && lp.height != h) {
                    lp.height = h;
                    fakeView.setLayoutParams(lp);
                }
                fakeView.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
                // 光 measure 不够：View 的实际高度 getHeight() 仍是旧的 224，
                // 绘制会被 View 边界裁掉底部（实测返回后 168px vs 正常 186px）。
                // 同步 layout 把 getHeight() 也变成 248。
                int l = fakeView.getLeft(), t = fakeView.getTop();
                fakeView.layout(l, t, l + w, t + h);
                // 假胶囊内部 mFakeTile（FakeView）是独立子 View，高度沿用小尺寸；
                // mRectF 变 248 后它只画 224 高 → 底部 24px 空白（「下半被裁切」）。
                // 把子 View 也拉到同高。
                Object tile = fieldUp(fake, "mFakeTile");
                if (tile instanceof View) {
                    View tv = (View) tile;
                    ViewGroup.LayoutParams tlp = tv.getLayoutParams();
                    boolean lpc = false;
                    if (tlp != null && tlp.height != h) { tlp.height = h; lpc = true; }
                    if (tlp != null && tlp.width != w) { tlp.width = w; lpc = true; }
                    if (lpc) tv.setLayoutParams(tlp);
                    int tl = tv.getLeft(), tt = tv.getTop();
                    // 宽度也必须拉到 w：VivoFocusModeFake.updateSize 里
                    //   scaleX = |R-L| / mFakeTile.getWidth()
                    // 若 tile 宽度还是原生小尺寸（≈517），p=0 时 R-L=551 →
                    // scaleX≈1.065 → 内容（文字/图标）被放大 6.5%，交接时真胶囊的
                    // 图标略小 → 用户看到「最后阶段文字和图标跳变」（实测床图标
                    // 宽 65 → 61 一帧跳）。tile 宽 = w 时 scaleX=1，逐帧一致。
                    tv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                               View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
                    tv.layout(tl, tt, tl + w, tt + h);
                }
                sizeFixed = true;
            } catch (Throwable ignored) {}
        }
        try {
            int[] fy = new int[2];
            fakeView.getLocationInWindow(fy);
            int[] fyy = new int[2];
            ((View) from).getLocationInWindow(fyy);
            // 假胶囊 rect 的终点（单位：fakeView 自身坐标）是
            //   (coverWidth - groupWidth) / 2
            // 要让它与真实胶囊重合，需要：
            //   fakeWin.x + rect.left_end == fromWin.x
            // 故 delta = (fromWin.x - fakeWin.x) - (coverWidth - groupWidth)/2
            int coverW = 0;
            try {
                Field fc = findField(fake.getClass(), "coverWidth");
                if (fc != null) coverW = fc.getInt(fake);
            } catch (Throwable ignored) {}
            int endLeft = coverW > 0 ? (coverW - w) / 2 : 0;
            // 终端位置：fakeWin.x + endLeft，真实胶囊在 fromWin.x
            // 两段修正：
            //   ① rect 左右各减去 endLeft（胶囊在 fakeView 内从 0 开始，不被 View 左边界裁）
            //   ② fakeView.setTranslationX 到 fromWin.x - fakeWin.x - 0 = 差
            int shift = endLeft;                       // rect 左移量
            // getLocationInWindow 已含 translation，先扣掉才是布局原位
            int fakeBaseX = fy[0] - Math.round(fakeView.getTranslationX());
            int tx = fyy[0] - fakeBaseX;               // View 平移到真实胶囊位置
            int fakeBaseY = fy[1] - Math.round(fakeView.getTranslationY());
            int ty = fyy[1] - fakeBaseY;               // 垂直也要对齐（否则结束时跳）
            if (!tyInit) {
                // translation 会改变 getLocationInWindow → 只能定一次，否则自振荡
                tyInit = true;
                dxFix = shift; txFix = tx; tyFix = ty;
                fromLeft = Math.round(fyy[0]); fromY = Math.round(fyy[1]);
                append("dxFix=" + dxFix + " txFix=" + txFix + " tyFix=" + tyFix
                    + " (fake=" + fy[0] + "," + fy[1] + " from=" + fyy[0] + "," + fyy[1]
                    + " coverW=" + coverW + " endLeft=" + endLeft + ")\n");
                // 直接写 mItemState.translationX/Y：applyState / updateScroll 会把
                // 这两个字段设回 view；每帧覆盖会和它们打架（动画被拖慢 4 倍 + 回弹）。
                // 改源头后所有设置都对位，不需要每帧干预。
                try {
                    Object st = fieldUp(fake, "mItemState");
                    if (st != null) {
                        float curTx = 0f, curTy = 0f;
                        Field ftx = findField(st.getClass(), "translationX");
                        Field fty = findField(st.getClass(), "translationY");
                        if (ftx != null) curTx = ftx.getFloat(st);
                        if (fty != null) curTy = fty.getFloat(st);
                        float ntx = curTx + (fyy[0] - fy[0]);
                        float nty = curTy + (fyy[1] - fy[1]);
                        if (ftx != null) ftx.setFloat(st, ntx);
                        if (fty != null) fty.setFloat(st, nty);
                        append("state tx " + curTx + "->" + ntx + " ty " + curTy + "->" + nty + "\n");
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        if (changed || sizeFixed) {
            if (logged < 8) {
                logged++;
                int[] fy = new int[2];
                fakeView.getLocationInWindow(fy);
                int[] fyy = new int[2];
                ((View) from).getLocationInWindow(fyy);
                append("hideWithAnim from=" + from.getClass().getSimpleName()
                    + " group " + oldW + "x" + oldH + " -> " + w + "x" + h
                    + " measH=" + fakeView.getMeasuredHeight()
                    + " lp.h=" + (fakeView.getLayoutParams() == null ? -9 : fakeView.getLayoutParams().height)
                    + " fakeWin=" + fy[0] + "," + fy[1] + " fakeW=" + fakeView.getWidth()
                    + " fromWin=" + fyy[0] + "," + fyy[1] + " fromW=" + ((View) from).getWidth()
                    + " fromH=" + ((View) from).getHeight()
                    + " fromMeasH=" + ((View) from).getMeasuredHeight()
                    + " fromCls=" + from.getClass().getName()
                    + " fromVis=" + ((View) from).getVisibility() + "\n");
            }
        }
    }

    private static int updLogged = 0;
    private static volatile int dxFix = 0;
    private static volatile int txFix = 0;
    private static volatile int tyFix = 0;
    private static volatile boolean tyInit = false;
    private static volatile float curShift = 0f;
    private static volatile float curP = -1f;
    private static volatile int fromLeft = 0;   // 真胶囊窗口 x（=140）
    private static volatile int fromY = 0;      // 真胶囊窗口 y（=1432）
    private static void watchUpdate(Object self, Object pArg) {
        try {
            // 平移量必须随进度变化：p=1（满宽卡片）时不能移，p=0（小胶囊）时要移到
            // 与真胶囊对齐。常数平移会把 p=1 的矩形推到 view 左外被裁 → 看着像「往右缩」。
            if (pArg instanceof Number) {
                float pp = ((Number) pArg).floatValue();
                curP = pp;
                curShift = dxFix * (1f - pp);
            }
            View v = (View) self;
            Field fw = findField(self.getClass(), "groupWidth");
            Field fh = findField(self.getClass(), "groupHeight");
            if (fw == null || fh == null) return;
            int gw = fw.getInt(self), gh = fh.getInt(self);
            int mh = v.getMeasuredHeight(), h = v.getHeight();
            boolean isFake = self.getClass().getSimpleName().contains("Fake");
            if (isFake && gh > 224 && pArg instanceof Number && ((Number) pArg).floatValue() < 0.06f) {
                try {
                    Object rect = fieldUp(self, "mRectF");
                    if (rect != null) {
                        Field fl = findField(rect.getClass(), "left");
                        Field fr = findField(rect.getClass(), "right");
                        if (fl != null && fr != null) {
                            append("late p=" + pArg + " L=" + fl.getFloat(rect) + " R=" + fr.getFloat(rect)
                                + " tx=" + v.getTranslationX() + " ty=" + v.getTranslationY()
                                + " vw=" + v.getWidth() + " win=" + locX(v) + "," + locY(v) + "\n");
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (isFake && gh > 224 && updLogged < 20) {
                updLogged++;
                append("updSize " + self.getClass().getSimpleName() + " p=" + pArg
                    + " gw=" + gw + " gh=" + gh + " measH=" + mh + " h=" + h + "\n");
            }
            // 若 measured 高度又被布局覆盖回原生值，这里兜底对齐到 groupHeight
            if (gh > 224) {
                try {
                    if (mh != gh) {
                        Field f = findField(View.class, "mMeasuredHeight");
                        if (f != null) f.setInt(v, gh);
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static int rectLogged = 0;
    private static void watchRect(Object self) {
        try {
            if (!self.getClass().getSimpleName().contains("Fake")) return;
            Field fh = findField(self.getClass(), "groupHeight");
            if (fh == null) return;
            int gh = fh.getInt(self);
            if (gh <= 224) return;
            Object rect = fieldUp(self, "mRectF");
            if (rect == null) return;
            Field ft = findField(rect.getClass(), "top");
            Field fb = findField(rect.getClass(), "bottom");
            Field fl = findField(rect.getClass(), "left");
            Field fr = findField(rect.getClass(), "right");
            if (ft == null || fb == null) return;
            float top = ft.getFloat(rect), bottom = fb.getFloat(rect);
            float left = fl != null ? fl.getFloat(rect) : -1, right = fr != null ? fr.getFloat(rect) : -1;

            if (rectLogged < 60) {
                rectLogged++;
                Object cw = fieldUp(self, "coverWidth");
                append("rect " + self.getClass().getSimpleName() + " L=" + left + " T=" + top
                    + " R=" + right + " B=" + bottom + " H=" + (bottom - top)
                    + " covW=" + cw + " gw=" + gwOf(self) + " vw=" + ((View) self).getWidth()
                    + " vh=" + ((View) self).getHeight() + "\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void reapplyT(Object listView) {
        try {
            if (!tyInit) return;      // 还没有算过对齐值
            Object fake = fieldUp(listView, "mFakeItem");
            if (!(fake instanceof View)) return;
            View fv = (View) fake;
            if (Math.abs(fv.getTranslationX() - txFix) > 0.5f) fv.setTranslationX(txFix);
            if (Math.abs(fv.getTranslationY() - tyFix) > 0.5f) fv.setTranslationY(tyFix);
        } catch (Throwable ignored) {}
    }

    private static float layoutXof(Object self) {
        try {
            View v = (View) self;
            int[] a = new int[2];
            // getLocationInWindow 会算上 translation，减掉即可
            v.getLocationInWindow(a);
            return a[0] - v.getTranslationX();
        } catch (Throwable ignored) {}
        return -32f;
    }

    private static int gwOfUnsafe(Object self) {
        try {
            Field f = findField(self.getClass(), "groupWidth");
            if (f != null) return f.getInt(self);
        } catch (Throwable ignored) {}
        return 551;
    }

    private static int locX(View v) { int[] a = new int[2]; v.getLocationInWindow(a); return a[0]; }
    private static int locY(View v) { int[] a = new int[2]; v.getLocationInWindow(a); return a[1]; }

    private static int gwOf(Object self) {
        try {
            Field f = findField(self.getClass(), "groupWidth");
            return f == null ? -1 : f.getInt(self);
        } catch (Throwable t) { return -1; }
    }

    private static Object fieldUp(Object o, String name) throws Throwable {
        Field f = findField(o.getClass(), name);
        if (f == null) return null;
        return f.get(o);
    }

    private static Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static void append(String s) {
        try (FileWriter fw = new FileWriter(OUT, true)) { fw.write(s); } catch (Throwable ignored) {}
    }
}
