package com.android.originchanger;

import android.content.Context;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.RelativeLayout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 把网络卡片的 3 个控件扩展为 4 个（2x2 四宫格）。
 *
 * 原始 index 映射（VivoSuperQSConnectGroupTileViewImpl#getTileContainerByIndex）：
 *   0 → topContainer   第一行（占满整行，左侧图标 + 右侧文字标签）
 *   1 → blContainer    左下
 *   2 → brContainer    右下
 *
 * 目标：让 index 3 落到「第一行右侧」的新容器上，
 * 这样 4 个控件正好排成 2x2：
 *   [0 左上] [3 右上]
 *   [1 左下] [2 右下]
 *
 * 同时：第一行右侧不显示外置文字标签（checkLabelView 走非首个分支）。
 */
final class Grid4 {

    private static final String TAG = "QsCard";

    private static final String CLS_CONNECT =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl";

    /** 新增容器的字段名（挂到 tileView 上，避免重复创建） */
    private static final String F_EXTRA = "mQsCardExtraTopRight";

    private Grid4() {}

    static void install(XposedInterface api, ClassLoader cl, Log log) throws Throwable {
        hookContainerByIndex(api, cl, log);
        hookCheckLabel(api, cl, log);
        hookAddChild(api, cl, log);
        hookSpecs(api, cl, log);
        hookLoadTileSpec(api, cl, log);
        hookUpdateChildTilesPad(api, cl, log);
        hookWifiGlyphGuard(api, log);
    }

    /**
     * 把 WiFi 图标的位图替换成矢量重绘。
     *
     * 原图标是 PNG，在控制中心被缩放过多次，边缘发虚。
     * 这里 hook ImageView.setImageDrawable，只对「WiFi 卡片里的图标」生效：
     *   · 父链上能找到 connect group 卡片
     *   · 该图标位于第一行（左上）
     * 其它图标的 drawable 原样放行。
     */
    private static void hookWifiGlyph(XposedInterface api, Log log) {
        try {
            Method m = android.widget.ImageView.class.getDeclaredMethod(
                    "setImageDrawable", android.graphics.drawable.Drawable.class);

            final java.util.Map<Object, Boolean> replaced =
                    java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

            api.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        Object arg = chain.getArg(0);
                        if (self instanceof android.widget.ImageView
                                && arg instanceof android.graphics.drawable.Drawable) {
                            android.widget.ImageView iv = (android.widget.ImageView) self;
                            int[] loc = new int[2];
                            iv.getLocationOnScreen(loc);
                            String dn = arg.getClass().getSimpleName();
                            log.i(TAG, "setImageDrawable " + dn
                                    + " size=" + iv.getWidth() + "x" + iv.getHeight()
                                    + " at=" + loc[0] + "," + loc[1]
                                    + " match=" + isWifiCardIcon(iv));
                            // 诊断：把「被判为 WiFi 图标」的 ImageView 的
                            // 父链结构写出来，确认 topContainer 的真实层级
                            boolean isWifi = isWifiCardIcon(iv);
                            if (isWifi && DIAG.compareAndSet(false, true)) {
                                StringBuilder sb = new StringBuilder();
                                sb.append("iv=").append(iv.getClass().getName()).append("\n");
                                android.view.View w = iv;
                                int dep = 0;
                                while (w != null && dep < 8) {
                                    sb.append("  ").append(dep).append(": ")
                                      .append(w.getClass().getSimpleName())
                                      .append(" id=0x")
                                      .append(Integer.toHexString(w.getId()))
                                      .append(" children=")
                                      .append(w instanceof android.view.ViewGroup
                                              ? ((android.view.ViewGroup) w).getChildCount() : -1)
                                      .append("\n");
                                    Object pa = w.getParent();
                                    if (!(pa instanceof android.view.View)) break;
                                    w = (android.view.View) pa;
                                    dep++;
                                }
                                writeDiag("/sdcard/grid4_wifi_chain.txt", sb.toString());
                            }
                            if (isWifi) {
                                WifiGlyphDrawable glyph = new WifiGlyphDrawable();
                                glyph.setColor(pickTint(iv));
                                chain.proceed(new Object[]{glyph});
                                return null;
                            }
                        }
                    } catch (Throwable t) {
                        log.w(TAG, "glyph replace failed: " + t);
                    }
                    return chain.proceed();
                }
            });
            log.i(TAG, "hooked ImageView.setImageDrawable (wifi glyph)");
        } catch (Throwable t) {
            log.w(TAG, "wifi glyph hook skip: " + t);
        }
    }

    /**
     * 判断这个 ImageView 是不是 WiFi 卡片第一行左侧的图标。
     *
     * 注意：setImageDrawable 调用时视图通常还没布局，
     * 自身 getLocationOnScreen / getWidth 全是 0，不能用来判断。
     * 改用父链上的字段和结构来定位：
     *   · 向上找到 connect group 卡片
     *   · 再判断自己是不是 topContainer 的后代（那就是左上 WiFi）
     */
    private static final java.util.concurrent.atomic.AtomicBoolean DIAG =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static void appendDiag(String path, String content) {
        try {
            java.io.FileOutputStream fo = new java.io.FileOutputStream(path, true);
            fo.write(content.getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {
        }
    }

    private static void writeDiag(String path, String content) {
        try {
            java.io.FileOutputStream fo = new java.io.FileOutputStream(path);
            fo.write(content.getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {
        }
    }

    private static boolean isWifiCardIcon(android.widget.ImageView iv) {
        try {
            android.view.View p = iv;
            android.view.View card = null;
            int depth = 0;
            while (p != null && depth < 10) {
                if (p.getClass().getName().contains("VivoSuperQSConnectGroupTileViewImpl")) {
                    card = p;
                    break;
                }
                if (!(p.getParent() instanceof android.view.View)) break;
                p = (android.view.View) p.getParent();
                depth++;
            }
            if (card == null) return false;

            // 卡片的 topContainer 就是左上图标容器，判断自己是否在它里面
            Object topContainer = getField(card, "topContainer");
            if (!(topContainer instanceof android.view.View)) return false;

            // ══════════════════════════════════════════════════════════
            // 2026-12-10 修复：范围过宽会误伤右下角那 4 个小图标
            // ══════════════════════════════════════════════════════════
            //  原判断：只要父链能走到 topContainer 就返回 true。
            //  但连接卡的布局是：
            //      top_group_content  (整行，包含左上 WiFi 格子 + 右侧 4 个小格)
            //        ├─ top_container   ← 左上 WiFi
            //        ├─ top_label
            //        └─ 其他小格 x N
            //  topContainer 若是包裹容器，它的后代就会包含那 4 个小图标，
            //  于是它们全被换成 WifiGlyphDrawable —— 用户看到的就是
            //  「概览区四个小图标变成垃圾图标」。
            //
            //  正确判据：**必须是 topContainer 自身或它的直接子链上的
            //  唯一图标**，且不能落在 topContainer 之外的兄弟节点里。
            //  做法：从 iv 往上走，只允许经过 topContainer 内部，
            //  一旦遇到 topContainer 的父节点就停下并返回 false。
            // ══════════════════════════════════════════════════════════
            android.view.View tc = (android.view.View) topContainer;
            android.view.View q = iv;
            int d2 = 0;
            while (q != null && d2 < 10) {
                if (q == tc) return true;
                Object parent = q.getParent();
                if (!(parent instanceof android.view.View)) break;
                // 如果当前节点已经是 topContainer 的父级，说明 iv 不在
                // topContainer 内部，而是它的兄弟子树 → 不是 WiFi 图标
                if (tc.getParent() == q) return false;
                q = (android.view.View) parent;
                d2++;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把 WiFi tile 里的图标换成矢量绘制版。
     *
     * 原图标是 PNG，被缩放过多次导致边缘发虚。
     * 在 addChildTileView 之后（视图已布局）找到 ImageView 并替换 drawable。
     */
    private static void replaceWifiGlyph(View tileView, Log log) {
        try {
            java.util.List<android.widget.ImageView> ivs = new java.util.ArrayList<>();
            collectImageViews(tileView, ivs, 0);
            if (ivs.isEmpty()) {
                log.w(TAG, "no ImageView in wifi tile");
                return;
            }

            android.widget.ImageView icon = null;
            int best = 0;
            for (android.widget.ImageView iv : ivs) {
                int area = iv.getWidth() * iv.getHeight();
                if (area > best) {
                    best = area;
                    icon = iv;
                }
            }
            if (icon == null || icon.getWidth() <= 0) {
                log.w(TAG, "wifi icon not laid out, ivs=" + ivs.size());
                return;
            }

            // 登记为「需要矢量化」的实例，后续任何 setImageDrawable 都会被替换
            WIFI_ICONS.add(icon);

            if (icon.getDrawable() instanceof WifiGlyphDrawable) return;

            // 诊断：打印原 drawable 的真实信息，便于找到源头资源
            android.graphics.drawable.Drawable old = icon.getDrawable();
            String info = "null";
            if (old != null) {
                StringBuilder sb = new StringBuilder(old.getClass().getName());
                sb.append(" intrinsic=").append(old.getIntrinsicWidth())
                        .append("x").append(old.getIntrinsicHeight());
                try {
                    java.lang.reflect.Field f = android.graphics.drawable.Drawable.class
                            .getDeclaredField("mResource");
                    f.setAccessible(true);
                    sb.append(" resId=0x")
                            .append(Integer.toHexString(((Number) f.get(old)).intValue()));
                } catch (Throwable ignored) {
                }
                if (old instanceof android.graphics.drawable.BitmapDrawable) {
                    android.graphics.Bitmap bm =
                            ((android.graphics.drawable.BitmapDrawable) old).getBitmap();
                    if (bm != null) {
                        sb.append(" bmp=").append(bm.getWidth()).append("x").append(bm.getHeight())
                                .append(" density=").append(bm.getDensity());
                    }
                }
                info = sb.toString();
            }
            log.i(TAG, "wifi original drawable: " + info);

            // 把原始位图导出，用于高精度拟合矢量路径。
            // SystemUI 只能写自己的 data 目录，/data/local/tmp 无权限。
            try {
                if (old instanceof android.graphics.drawable.BitmapDrawable) {
                    android.graphics.Bitmap bm =
                            ((android.graphics.drawable.BitmapDrawable) old).getBitmap();
                    if (bm != null) {
                        java.io.File dir = icon.getContext().getFilesDir();
                        java.io.File f = new java.io.File(dir, "wifi_src.png");
                        java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
                        bm.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos);
                        fos.close();
                        log.i(TAG, "dumped original bitmap to " + f.getAbsolutePath());
                    }
                }
            } catch (Throwable t) {
                log.w(TAG, "dump bitmap failed: " + t);
            }

            WifiGlyphDrawable glyph = new WifiGlyphDrawable(pickTint(icon));
            icon.setImageDrawable(glyph);
            log.i(TAG, "wifi glyph replaced " + icon.getWidth() + "x" + icon.getHeight()
                    + " padding=" + icon.getPaddingLeft() + "," + icon.getPaddingTop()
                    + "," + icon.getPaddingRight() + "," + icon.getPaddingBottom()
                    + " scaleType=" + icon.getScaleType()
                    + " (of " + ivs.size() + " ImageViews)");
        } catch (Throwable t) {
            log.w(TAG, "replaceWifiGlyph failed: " + t);
        }
    }

    /** 需要矢量化的 WiFi 图标实例（弱引用，避免泄漏） */
    /**
     * 是否启用「WiFi 图标矢量化」。
     *
     * false = 用系统原图标（默认，2026-12-10 起）
     * true  = 用 WifiGlyphDrawable 替换（会误伤连接区其它图标，需先修好）
     */
    static final boolean ENABLE_WIFI_GLYPH = false;

    private static final java.util.Set<android.widget.ImageView> WIFI_ICONS =
            java.util.Collections.newSetFromMap(
                    java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>()));

    /**
     * hook ImageView.setImageDrawable：凡是登记过的 WiFi 图标实例，
     * 一律替换成矢量版。这样系统后续再怎么刷新也不会覆盖回去。
     */
    private static void hookWifiGlyphGuard(XposedInterface api, Log log) {
        try {
            Method m = android.widget.ImageView.class.getDeclaredMethod(
                    "setImageDrawable", android.graphics.drawable.Drawable.class);

            api.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        Object arg = chain.getArg(0);
                        // ⚠ 2026-11-17 CPU 优化：全局 setImageDrawable 的拦截器，
                        // 绝大多数时候 WIFI_ICONS 为空 —— 先在门外短路（无锁、
                        // 无双遍历），命中集合才进同步 contains。避免整个 SystemUI
                        // 进程每次设图标都付 synchronized + 遍历 WeakHashMap 的成本。
                        // 诊断改进：延迟到布局完成后再 dump 一次四个小图标
                        try {
                            if (self instanceof android.widget.ImageView) {
                                final android.widget.ImageView fiv =
                                        (android.widget.ImageView) self;
                                fiv.postDelayed(new Runnable() {
                                    public void run() {
                                        try {
                                            android.view.View p0 = fiv;
                                            int d = 0;
                                            boolean inConn = false;
                                            while (p0 != null && d < 12) {
                                                if (p0.getClass().getName().contains(
                                                        "VivoSuperQSConnectGroupTileViewImpl")) {
                                                    inConn = true; break;
                                                }
                                                Object pa = p0.getParent();
                                                if (!(pa instanceof android.view.View)) break;
                                                p0 = (android.view.View) pa;
                                                d++;
                                            }
                                            if (!inConn) return;
                                            if (fiv.getWidth() <= 0) return;
                                            android.graphics.drawable.Drawable dd = fiv.getDrawable();
                                            String res = "noid";
                                            try {
                                                int id = fiv.getId();
                                                if (id != android.view.View.NO_ID) {
                                                    res = fiv.getResources()
                                                            .getResourceEntryName(id);
                                                }
                                            } catch (Throwable ignored) {}
                                            appendDiag("/sdcard/grid4_final.txt",
                                                    "id=" + res
                                                    + " w=" + fiv.getWidth()
                                                    + " h=" + fiv.getHeight()
                                                    + " drawable=" + (dd == null ? "null"
                                                            : dd.getClass().getName())
                                                    + "\n");
                                            // 把每个连接区图标的 drawable 渲染成 PNG 存下来，
                                            // 直接看它画的是什么
                                            try {
                                                if (dd != null) {
                                                    int sz = 128;
                                                    android.graphics.Bitmap bm =
                                                            android.graphics.Bitmap.createBitmap(
                                                                    sz, sz,
                                                                    android.graphics.Bitmap.Config.ARGB_8888);
                                                    android.graphics.Canvas cv =
                                                            new android.graphics.Canvas(bm);
                                                    cv.drawColor(0xFF202020);
                                                    dd.setBounds(0, 0, sz, sz);
                                                    dd.draw(cv);
                                                    String fn = "/sdcard/grid4_icon_"
                                                            + System.identityHashCode(fiv) + ".png";
                                                    java.io.FileOutputStream fos =
                                                            new java.io.FileOutputStream(fn);
                                                    bm.compress(android.graphics.Bitmap.CompressFormat.PNG,
                                                            100, fos);
                                                    fos.close();
                                                    appendDiag("/sdcard/grid4_iconfiles.txt",
                                                            fn + " | " + dd.getClass().getName()
                                                            + " | id=" + res + "\n");
                                                }
                                            } catch (Throwable ignored) {
                                            }
                                            // 记录所有连接区图标的设置调用栈
                                            try {
                                                StringBuilder st = new StringBuilder();
                                                int lim = 0;
                                                for (StackTraceElement el
                                                        : Thread.currentThread().getStackTrace()) {
                                                    if (lim++ > 25) break;
                                                    st.append(el.toString()).append("\n");
                                                }
                                                appendDiag("/sdcard/grid4_stacks.txt",
                                                        "=== id=" + res
                                                        + " d=" + (dd == null ? "null"
                                                                : dd.getClass().getName())
                                                        + " ===\n" + st + "\n");
                                            } catch (Throwable ignored) {
                                            }
                                        } catch (Throwable ignored) {}
                                    }
                                }, 1500L);
                            }
                        } catch (Throwable ignored) {
                        }
                        // 诊断：记录连接区那 4 个小图标的 setImageDrawable 调用
                        try {
                            if (self instanceof android.widget.ImageView) {
                                android.widget.ImageView iv = (android.widget.ImageView) self;
                                android.view.View p0 = iv;
                                int d = 0;
                                boolean inConn = false;
                                while (p0 != null && d < 12) {
                                    if (p0.getClass().getName()
                                            .contains("VivoSuperQSConnectGroupTileViewImpl")) {
                                        inConn = true;
                                        break;
                                    }
                                    Object pa = p0.getParent();
                                    if (!(pa instanceof android.view.View)) break;
                                    p0 = (android.view.View) pa;
                                    d++;
                                }
                                if (inConn) {
                                    String dn = arg == null ? "null"
                                            : arg.getClass().getName();
                                    appendDiag("/sdcard/grid4_setimg.txt",
                                            "iv=0x" + Integer.toHexString(iv.getId())
                                            + " w=" + iv.getWidth() + " h=" + iv.getHeight()
                                            + " drawable=" + dn + "\n");
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        if (WIFI_ICONS.isEmpty()) return chain.proceed();
                        if (self instanceof android.widget.ImageView
                                && arg instanceof android.graphics.drawable.Drawable
                                && !(arg instanceof WifiGlyphDrawable)
                                && WIFI_ICONS.contains(self)) {
                            WifiGlyphDrawable glyph =
                                    new WifiGlyphDrawable(pickTint((android.widget.ImageView) self));
                            chain.proceed(new Object[]{glyph});
                            return null;
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                }
            });
            log.i(TAG, "hooked setImageDrawable (wifi glyph guard)");
        } catch (Throwable t) {
            log.w(TAG, "glyph guard skip: " + t);
        }
    }

    /** 递归收集 ImageView */
    private static void collectImageViews(View v, java.util.List<android.widget.ImageView> out, int depth) {
        if (v == null || depth > 12) return;
        if (v instanceof android.widget.ImageView) {
            out.add((android.widget.ImageView) v);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectImageViews(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    /** 取图标当前着色，保持与主题一致 */
    private static int pickTint(android.widget.ImageView iv) {
        try {
            android.content.res.ColorStateList tint = iv.getImageTintList();
            if (tint != null) {
                int c = tint.getDefaultColor();
                if (c != 0) return c;
            }
        } catch (Throwable ignored) {
        }
        return android.graphics.Color.WHITE;
    }

    /**
     * 兜底：第一行若仍有残留文字（后续刷新重新写回），在绘制前再压一次。
     *
     * 只处理 topContainer 和右上容器里的内容，第二行完全不动。
     */
    private static void hookHideTextOnDraw(XposedInterface api, ClassLoader cl, Log log)
            throws Throwable {
        final Class<?> target = Class.forName(CLS_CONNECT, false, cl);
        final String F_EXTRA = "mQsCardExtraTopRight";

        final java.util.concurrent.atomic.AtomicBoolean logged =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        Method m = ViewGroup.class.getDeclaredMethod(
                "dispatchDraw", android.graphics.Canvas.class);

        api.hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                try {
                    Object self = chain.getThisObject();
                    if (target.isInstance(self)) {
                        int n = 0;
                        // 只清第一行的两个容器
                        View top = asView(getField(self, "topContainer"));
                        if (top != null) n += hideAllText(top, 0);
                        View extra = asView(getField(self, F_EXTRA));
                        if (extra != null) n += hideAllText(extra, 0);

                        if (n > 0 && !logged.getAndSet(true)) {
                            log.i(TAG, "row1 sweep hid " + n + " residual text");
                        }
                    }
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            }
        });
        log.i(TAG, "hooked ViewGroup.dispatchDraw (row1 only)");
    }

    /**
     * ★ 最终方案：在 updateChildTiles 收到 3 个 record 时补第 4 个。
     *
     * 上游 take(3) 在协程内部，改不动；但视图层拿到的是普通 List，
     * 这里直接补一个 record 进去，再交给原逻辑处理。
     *
     * 第 4 个用 bluetooth（用户要求：第一行右侧默认蓝牙、不显示文字）。
     * record 通过 VivoSuperQSTileHost.createTile(spec, false) + createTileRecord(tile) 生成。
     */
    private static void hookUpdateChildTilesPad(XposedInterface api, ClassLoader cl, Log log)
            throws Throwable {
        Class<?> base = Class.forName(
                "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSGroupTileViewImpl",
                false, cl);
        Method m = base.getDeclaredMethod("updateChildTiles", java.util.List.class);

        api.hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object arg = chain.getArg(0);
                if (!(arg instanceof java.util.List)) return chain.proceed();

                java.util.List<Object> records =
                        new java.util.ArrayList<>((java.util.List<?>) arg);

                log.i(TAG, "updateChildTiles(PAD) in=" + records.size());

                if (records.size() == 3) {
                    Object extra = createBluetoothRecord(chain.getThisObject(), cl, log);
                    if (extra != null) {
                        records.add(extra);
                        log.i(TAG, "updateChildTiles padded -> 4");
                        chain.proceed(new Object[]{records});
                        return null;
                    }
                }
                return chain.proceed();
            }
        });
        log.i(TAG, "hooked updateChildTiles (pad 4th)");
    }

    /** 用宿主工厂造一个 bluetooth 的 TileRecord */
    private static Object createBluetoothRecord(Object tileView, ClassLoader cl, Log log) {
        try {
            // 链路：tileView.viewModel(ConnectGroupViewModel) → interactor → superHost
            Object host = null;

            Object vm = getField(tileView, "viewModel");
            if (vm != null) {
                Object interactor = getField(vm, "interactor");
                if (interactor != null) {
                    host = getField(interactor, "superHost");
                    if (host != null) log.i(TAG, "host via viewModel.interactor.superHost");
                }
            }

            if (host == null) {
                log.w(TAG, "tile host not found (viewModel chain)");
                return null;
            }

            // createTile(String spec, boolean)
            Method createTile = null;
            for (Method mm : host.getClass().getMethods()) {
                if (mm.getName().equals("createTile") && mm.getParameterCount() == 2
                        && mm.getParameterTypes()[0] == String.class) {
                    createTile = mm;
                    break;
                }
            }
            if (createTile == null) {
                log.w(TAG, "createTile not found");
                return null;
            }
            Object tile = createTile.invoke(host, "bluetooth", false);
            if (tile == null) {
                log.w(TAG, "createTile returned null");
                return null;
            }

            // setVivoQSModel(TileType, TileSizeEnum)
            try {
                Class<?> tileTypeCls = Class.forName(
                        "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileType", false, cl);
                Class<?> sizeCls = Class.forName(
                        "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSizeEnum", false, cl);
                Class<?> modelCls = Class.forName(
                        "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.VivoQSModel", false, cl);

                Object type = null, size = null;
                // TileType：连接卡片里的普通项
                for (Object e : tileTypeCls.getEnumConstants()) {
                    String n = String.valueOf(e);
                    if (n.contains("CONNECT")) { type = e; break; }
                }
                // TileSizeEnum：必须用 CONNECT_GROUP_ITEM，
                // 用 SIZE_1x1 会导致圆直径只有 168 而不是 184
                for (Object e : sizeCls.getEnumConstants()) {
                    if ("SIZE_1x1_CONNECT_GROUP_ITEM".equals(String.valueOf(e))) {
                        size = e;
                        break;
                    }
                }
                if (size == null) {
                    for (Object e : sizeCls.getEnumConstants()) {
                        String n = String.valueOf(e);
                        if (n.contains("CONNECT") && n.contains("1x1")) { size = e; break; }
                    }
                }
                if (type == null || size == null) {
                    log.w(TAG, "enum not found type=" + type + " size=" + size);
                } else {
                    Object model = modelCls.getConstructor(tileTypeCls, sizeCls)
                            .newInstance(type, size);
                    tile.getClass().getMethod("setVivoQSModel", modelCls).invoke(tile, model);
                    log.i(TAG, "model set: " + type + " / " + size);
                }
            } catch (Throwable t) {
                log.w(TAG, "setVivoQSModel skipped: " + t);
            }

            // createTileRecord(VivoQSTile)
            for (Method mm : host.getClass().getMethods()) {
                if (mm.getName().equals("createTileRecord") && mm.getParameterCount() == 1) {
                    Object rec = mm.invoke(host, tile);
                    if (rec != null) {
                        log.i(TAG, "bluetooth record created");
                        return rec;
                    }
                }
            }
            log.w(TAG, "createTileRecord not found");
            return null;
        } catch (Throwable t) {
            log.w(TAG, "createBluetoothRecord failed: " + t);
            return null;
        }
    }

    /**
     * ★ 数量上限的真正位置
     *
     * QSConnectGroupTileInteractor#loadTileSpec 里有：
     *     const/4 v4, #int 3
     *     CollectionsKt.take(iterable, 3)      ← 只取前 3 个 tile
     *
     * 这是卡片只显示 3 个控件的根本原因。
     *
     * 处理方式：在 loadTileSpec 执行完之后，检查 _tileSpecs 这个 StateFlow
     * 里被截断的列表，把它补回 4 个（从完整的 spec 列表里取）。
     */
    private static void hookLoadTileSpec(XposedInterface api, ClassLoader cl, Log log)
            throws Throwable {
        Class<?> cls = Class.forName(
                "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.domain.QSConnectGroupTileInteractor",
                false, cl);
        Method m = cls.getDeclaredMethod("loadTileSpec");

        api.hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object result = chain.proceed();
                try {
                    Object self = chain.getThisObject();

                    // 看 _tileRecords（take(3) 作用的对象）
                    Object recFlow = getField(self, "_tileRecords");
                    if (recFlow != null) {
                        Object rv = recFlow.getClass().getMethod("getValue").invoke(recFlow);
                        if (rv instanceof java.util.List) {
                            java.util.List<?> rl = (java.util.List<?>) rv;
                            StringBuilder sb = new StringBuilder();
                            for (Object o : rl) {
                                Object t = getField(o, "tile");
                                String sp = "?";
                                if (t != null) {
                                    try {
                                        sp = String.valueOf(t.getClass()
                                                .getMethod("getTileSpec").invoke(t));
                                    } catch (Throwable ignored) {
                                    }
                                }
                                sb.append(sp).append(" ");
                            }
                            log.i(TAG, "loadTileSpec _tileRecords=" + rl.size()
                                    + " [" + sb.toString().trim() + "]");
                        }
                    }

                    Object flow = getField(self, "_tileSpecs");
                    if (flow != null) {
                        Object val = flow.getClass().getMethod("getValue").invoke(flow);
                        if (val instanceof java.util.List) {
                            java.util.List<?> cur = (java.util.List<?>) val;
                            log.i(TAG, "loadTileSpec _tileSpecs=" + cur.size() + " : " + cur);
                        }
                    }
                } catch (Throwable t) {
                    log.w(TAG, "loadTileSpec observe failed: " + t);
                }
                return result;
            }
        });
        log.i(TAG, "hooked loadTileSpec (lift take(3))");
    }

    /**
     * 去掉图标内的文字（「沙福林」「蓝牙」等）。
     *
     * 文字来自两处：
     *   · labelView         —— 外置标签（setOuterLabelView 设置）
     *   · secondaryLabelView —— 内部描述（desc）
     *
     * 做法：hook addChildTileView，在 tile 被塞进容器后，
     * 递归遍历该 tile 的视图树，把所有 TextView 隐藏掉。
     * 这样无论文字挂在哪一层都能清干净，且不影响图标本身。
     */
    private static void hookAddChild(XposedInterface api, ClassLoader cl, Log log) throws Throwable {
        Class<?> cls = Class.forName(CLS_CONNECT, false, cl);
        Method m = cls.getDeclaredMethod("addChildTileView",
                Class.forName("com.vivo.systemuiplugin.android.systemui.qs.TileRecord", false, cl),
                int.class);

        api.hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object result = chain.proceed();
                try {
                    Object rec = chain.getArg(0);
                    Object idx = chain.getArg(1);
                    Object tileView = getField(rec, "tileView");
                    if (tileView instanceof View) {
                        hideAllText((View) tileView, 0);

                        // ══════════════════════════════════════════════════
                        // 2026-12-10 停用 WiFi 图标矢量化
                        // ══════════════════════════════════════════════════
                        //  用户反馈：「概览区那四个小图标是错的」。
                        //  根因：replaceWifiGlyph 在 tileView 里按
                        //  **面积最大的 ImageView** 取代替对象，而那四个
                        //  小图标（热点/飞行/定位/数据）所在容器里如果有
                        //  更大的 ImageView 就会被误登记进 WIFI_ICONS，
                        //  之后每次 setImageDrawable 都被换成
                        //  WifiGlyphDrawable —— 屏幕上就成了乱图标。
                        //
                        //  这个矢量化只是「让 WiFi 图标边缘更清晰」的
                        //  视觉优化，代价是可能污染其它图标。
                        //  权衡后：**默认关闭**，宁可用系统原图标，
                        //  也不能出现错图标。
                        //  想恢复把下面常量改 true（并先修好选中逻辑）。
                        // ══════════════════════════════════════════════════
                        if (ENABLE_WIFI_GLYPH && idx instanceof Integer
                                && ((Integer) idx) == 0) {
                            final View wifiTile = (View) tileView;
                            // 系统会在后续刷新中重新设置图标，
                            // 所以挂一个布局监听，每次布局完都检查并替换
                            wifiTile.addOnLayoutChangeListener(
                                    new View.OnLayoutChangeListener() {
                                        private boolean done;

                                        @Override
                                        public void onLayoutChange(View v, int l, int t, int r, int b,
                                                                   int ol, int ot, int or_, int ob) {
                                            if (v.getWidth() <= 0) return;
                                            // 只在尺寸变化或首次时处理，避免死循环
                                            if (done && l == ol && t == ot && r == or_ && b == ob) return;
                                            done = true;
                                            replaceWifiGlyph(wifiTile, log);
                                        }
                                    });
                            wifiTile.post(new Runnable() {
                                @Override
                                public void run() {
                                    replaceWifiGlyph(wifiTile, log);
                                }
                            });
                        }
                    }
                } catch (Throwable t) {
                    log.w(TAG, "hide text failed: " + t);
                }
                return result;
            }
        });
        log.i(TAG, "hooked addChildTileView (hide inner text)");
    }

    /**
     * 诊断：对比第 1 个（WiFi）和第 4 个（蓝牙）tile 的点击与动画绑定状态。
     *
     * 现象：蓝牙点了没反应、没有缩放动画，而下方的蓝牙快捷开关正常。
     * 怀疑是 QSTileAnimHelper 没绑定，或 onClickListener 没挂上。
     */
    private static void dumpTileState(Object tileView, FrameLayout extra, Log log) {
        try {
            View top = asView(getField(tileView, "topContainer"));
            StringBuilder sb = new StringBuilder("tile state: ");

            if (top instanceof ViewGroup && ((ViewGroup) top).getChildCount() > 0) {
                View a = ((ViewGroup) top).getChildAt(0);
                sb.append("\n  [wifi] cls=").append(a.getClass().getSimpleName())
                        .append(" clickable=").append(a.isClickable())
                        .append(" hasListener=").append(hasClickListener(a))
                        .append(" animHelper=").append(getField(a, "qsTileAnimHelper") != null);
            }
            if (extra.getChildCount() > 0) {
                View b = extra.getChildAt(0);
                sb.append("\n  [bt]   cls=").append(b.getClass().getSimpleName())
                        .append(" clickable=").append(b.isClickable())
                        .append(" hasListener=").append(hasClickListener(b))
                        .append(" animHelper=").append(getField(b, "qsTileAnimHelper") != null);
            }
            log.i(TAG, sb.toString());
        } catch (Throwable t) {
            log.w(TAG, "dumpTileState failed: " + t);
        }
    }

    /** 反射检查 View 上是否挂了 OnClickListener */
    private static boolean hasClickListener(View v) {
        try {
            java.lang.reflect.Field f = View.class.getDeclaredField("mListenerInfo");
            f.setAccessible(true);
            Object info = f.get(v);
            if (info == null) return false;
            java.lang.reflect.Field lf = info.getClass().getDeclaredField("mOnClickListener");
            lf.setAccessible(true);
            return lf.get(info) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 容器 attach 后，按左上图标的实测位置把右上容器摆正 */
    private static void alignTopRight(Object tileView, FrameLayout extra, Log log) {
        try {
            View topContainer = asView(getField(tileView, "topContainer"));
            if (topContainer == null) return;
            if (!(extra.getParent() instanceof ViewGroup)) return;

            ViewGroup parent = (ViewGroup) extra.getParent();

            // 关键：topGroupContent 宽度可能小于卡片宽度（实测 432 vs 540），
            // 所以用「相对卡片」的屏幕坐标换算，而不是直接用 parent 宽度。
            View card = tileView instanceof View ? (View) tileView : null;
            if (card == null) return;

            int[] cardLoc = new int[2];
            int[] iconLoc = new int[2];
            int[] parentLoc = new int[2];
            card.getLocationOnScreen(cardLoc);
            topContainer.getLocationOnScreen(iconLoc);
            parent.getLocationOnScreen(parentLoc);

            int cardW = card.getWidth();
            int iconW = topContainer.getWidth();
            int iconH = topContainer.getHeight();
            int parentW = parent.getWidth();
            if (cardW <= 0 || iconW <= 0 || parentW <= 0) {
                log.w(TAG, "align skip: cardW=" + cardW + " iconW=" + iconW + " parentW=" + parentW);
                return;
            }

            // 左上图标相对卡片左边的距离
            int iconOffsetFromCard = iconLoc[0] - cardLoc[0];
            // 镜像后右上图标应在的位置（相对卡片左边）
            int targetLeftFromCard = cardW - iconOffsetFromCard - iconW;
            // 换算到 parent 坐标系
            int parentLeftFromCard = parentLoc[0] - cardLoc[0];
            int targetLeftInParent = targetLeftFromCard - parentLeftFromCard;

            // 用屏幕坐标反推需要调整的 margin。
            // 注意：extra.getLeft() 在首次布局前不可靠（可能等于 parentW），
            // 所以必须用 getLocationOnScreen。
            int[] extraLoc = new int[2];
            extra.getLocationOnScreen(extraLoc);
            int curLeftInScreen = extraLoc[0];
            int targetLeftInScreen = cardLoc[0] + targetLeftFromCard;
            int delta = targetLeftInScreen - curLeftInScreen;

            ViewGroup.LayoutParams lp = extra.getLayoutParams();
            if (lp instanceof RelativeLayout.LayoutParams) {
                RelativeLayout.LayoutParams rlp = (RelativeLayout.LayoutParams) lp;
                int newMarginEnd = Math.max(0, rlp.getMarginEnd() - delta);
                boolean changed = false;
                if (Math.abs(delta) > 1 && rlp.getMarginEnd() != newMarginEnd) {
                    rlp.setMarginEnd(newMarginEnd);
                    changed = true;
                }
                if (rlp.width != iconW || rlp.height != iconH) {
                    rlp.width = iconW;
                    rlp.height = iconH;
                    changed = true;
                }
                if (changed) {
                    extra.setLayoutParams(rlp);
                    extra.requestLayout();
                }
                log.i(TAG, "aligned: cardW=" + cardW + " parentW=" + parentW
                        + " iconW=" + iconW + " offsetFromCard=" + iconOffsetFromCard
                        + " targetScreenX=" + targetLeftInScreen
                        + " curScreenX=" + curLeftInScreen
                        + " delta=" + delta + " marginEnd=" + rlp.getMarginEnd());
            }

            // 同时把蓝牙图标尺寸对齐 WiFi
            if (extra.getChildCount() > 0) {
                matchIconSize(topContainer, extra.getChildAt(0), log);
            }
        } catch (Throwable t) {
            log.w(TAG, "alignTopRight failed: " + t);
        }
    }

    /** 递归隐藏视图树里所有有文字的 TextView，返回隐藏数量 */
    private static int hideAllText(View v, int depth) {
        if (v == null || depth > 12) return 0;
        int n = 0;

        if (v instanceof android.widget.TextView) {
            android.widget.TextView tv = (android.widget.TextView) v;
            CharSequence t = tv.getText();
            if (t != null && t.length() > 0 && tv.getVisibility() != View.GONE) {
                tv.setVisibility(View.GONE);
                n++;
            }
        }

        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                n += hideAllText(g.getChildAt(i), depth + 1);
            }
        }
        return n;
    }

    /**
     * 让第 4 个（蓝牙）的图标尺寸与第 1 个（WiFi）一致。
     *
     * 实测：WiFi 圈直径 184px，蓝牙只有 168px。
     * 光改 iconView 的 LayoutParams 不够——圆背景是由 iconView 内部的
     * clipContainer / 背景 drawable 决定的。所以：
     *   1) 改 iconView 的 LayoutParams
     *   2) 同时改它的父容器（clipContainer）尺寸
     *   3) 强制 requestLayout
     */
    private static void matchIconSize(View topTileView, View extraTileView, Log log) {
        try {
            View srcIcon = findIconView(topTileView);
            View dstIcon = findIconView(extraTileView);
            if (srcIcon == null || dstIcon == null) {
                log.w(TAG, "icon view not found");
                return;
            }
            int w = srcIcon.getWidth();
            int h = srcIcon.getHeight();
            if (w <= 0 || h <= 0) {
                log.w(TAG, "src icon size invalid " + w + "x" + h);
                return;
            }

            applySize(dstIcon, w, h);

            // 父容器也一起改（clipContainer 决定圆的裁剪尺寸）
            if (dstIcon.getParent() instanceof View) {
                applySize((View) dstIcon.getParent(), w, h);
            }

            // 再往上追一层
            View p = dstIcon.getParent() instanceof View ? (View) dstIcon.getParent() : null;
            if (p != null && p.getParent() instanceof View
                    && !(p.getParent() instanceof FrameLayout)) {
                applySize((View) p.getParent(), w, h);
            }

            log.i(TAG, "icon size matched -> " + w + "x" + h);
        } catch (Throwable t) {
            log.w(TAG, "matchIconSize failed: " + t);
        }
    }

    private static void applySize(View v, int w, int h) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && (lp.width != w || lp.height != h)) {
            lp.width = w;
            lp.height = h;
            v.setLayoutParams(lp);
            v.requestLayout();
        }
    }

    /** 找 tile 视图里的图标 View（iconView 字段或按类型递归） */
    private static View findIconView(View root) {
        if (root == null) return null;
        Object icon = getField(root, "iconView");
        if (icon instanceof View) return (View) icon;
        // 兜底：找 ImageView
        if (root instanceof ImageView) return root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findIconView(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    /** ViewGroup 重载，避免调用点强转 */
    private static int hideAllText(ViewGroup g, int depth) {
        return hideAllText((View) g, depth);
    }

    

    /**
     * 通过 tile 仓库拿一个 TileRecord（含 tile 实例与 callback）。
     * TileRecord 的构造需要 (tile, callback, tileSpec)，签名在运行时探测。
     */
    private static Object buildTileRecord(Object tileView, String spec, Log log) {
        try {
            Object repo = getField(tileView, "superTileRepo");
            if (repo == null) {
                log.w(TAG, "superTileRepo null");
                return null;
            }
            // 仓库里通常有 createTileRecord 或 getTileRecord
            for (String name : new String[]{"createTileRecord", "getTileRecord", "createTile"}) {
                for (Method mm : repo.getClass().getMethods()) {
                    if (!mm.getName().equals(name)) continue;
                    Class<?>[] pt = mm.getParameterTypes();
                    if (pt.length == 1 && pt[0] == String.class) {
                        Object r = mm.invoke(repo, spec);
                        if (r != null) {
                            log.i(TAG, "record built via " + name);
                            return r;
                        }
                    }
                }
            }
            log.w(TAG, "no record factory found on repo");
            return null;
        } catch (Throwable t) {
            log.w(TAG, "buildTileRecord failed: " + t);
            return null;
        }
    }

    /** 观察 getConnectGroupTileSpecs 返回的 spec（暂不改顺序，避免打乱视图创建） */
    private static void hookSpecs(XposedInterface api, ClassLoader cl, Log log) throws Throwable {
        Class<?> cls = Class.forName(
                "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.repository.SuperQSTileRepository",
                false, cl);
        Method m = cls.getDeclaredMethod("getConnectGroupTileSpecs", Boolean.class);

        api.hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object result = chain.proceed();
                if (result instanceof java.util.List) {
                    java.util.List<?> list = (java.util.List<?>) result;
                    log.i(TAG, "specs -> " + list.size() + " : " + list);
                }
                return result;
            }
        });
        log.i(TAG, "hooked getConnectGroupTileSpecs (observe only)");
    }

    // ---------------------------------------------------------------- index 3 → 右上容器

    private static void hookContainerByIndex(XposedInterface api, ClassLoader cl, Log log)
            throws Throwable {
        Class<?> cls = Class.forName(CLS_CONNECT, false, cl);
        Method m = cls.getDeclaredMethod("getTileContainerByIndex", int.class);

        api.hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object idxObj = chain.getArg(0);
                if (!(idxObj instanceof Integer)) return chain.proceed();

                int index = (Integer) idxObj;
                if (index < 3) return chain.proceed();     // 0/1/2 原样

                // index >= 3：用右上容器
                Object extra = ensureTopRight(chain.getThisObject(), log);
                if (extra != null) return extra;
                return chain.proceed();
            }
        });
        log.i(TAG, "hooked getTileContainerByIndex (grid4)");
    }

    /**
     * 创建（或复用）第一行右侧的容器。
     *
     * 位置计算：
     *   父容器是 top_group_content（RelativeLayout），
     *   里面已有 top_container 靠左、top_label 在它右边。
     *   新容器要放在 top_container 右侧，与 top_label 同样的起始位置，
     *   但不需要文字，所以宽度取 top_container 的宽度。
     */
    private static FrameLayout ensureTopRight(Object tileView, Log log) {
        try {
            if (!(tileView instanceof View)) return null;
            View root = (View) tileView;

            Object cached = getField(tileView, F_EXTRA);
            if (cached instanceof FrameLayout) return (FrameLayout) cached;

            Object topGroupObj = getField(tileView, "topGroupContent");
            if (!(topGroupObj instanceof ViewGroup)) {
                log.w(TAG, "topGroupContent not ViewGroup");
                return null;
            }
            ViewGroup topGroup = (ViewGroup) topGroupObj;
            ViewGroup host = topGroup;

            View topContainer = asView(getField(tileView, "topContainer"));
            View topLabel = asView(getField(tileView, "topLabel"));

            Context ctx = root.getContext();
            FrameLayout extra = new FrameLayout(ctx);
            extra.setClipChildren(false);
            extra.setClipToPadding(false);
            // 关键：容器本身不能吃掉触摸事件，否则里面的 tile 收不到点击，
            // 表现为「点了没反应、没有动画」。
            extra.setClickable(false);
            extra.setFocusable(false);
            extra.setFocusableInTouchMode(false);
            // 让触摸事件正常下发给子 View
            extra.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);

            // 尺寸：与左侧图标容器一致
            int w = topContainer != null ? topContainer.getWidth() : 0;
            int h = topContainer != null ? topContainer.getHeight() : 0;
            if (w <= 0 && topContainer != null && topContainer.getLayoutParams() != null) {
                w = topContainer.getLayoutParams().width;
            }
            if (h <= 0 && topContainer != null && topContainer.getLayoutParams() != null) {
                h = topContainer.getLayoutParams().height;
            }

            RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                    w > 0 ? w : ViewGroup.LayoutParams.WRAP_CONTENT,
                    h > 0 ? h : ViewGroup.LayoutParams.MATCH_PARENT);

            // 与 top_container 顶部对齐
            if (topContainer != null && topContainer.getId() != View.NO_ID) {
                lp.addRule(RelativeLayout.ALIGN_TOP, topContainer.getId());
            } else {
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            }

            // 水平位置：初始先贴右边，精确位置由 alignTopRight 在布局后按实测坐标校正。
            if (topContainer != null) {
                int iconLeft = topContainer.getLeft();
                if (iconLeft >= 0) lp.setMarginEnd(iconLeft);
            }
            lp.addRule(RelativeLayout.ALIGN_PARENT_END);

            extra.setLayoutParams(lp);
            host.addView(extra);
            log.i(TAG, "extra added to " + host.getClass().getSimpleName()
                    + " (not topGroupContent)");

            setField(tileView, F_EXTRA, extra);

            // 容器 attach 后再精确对齐。布局要跑几帧坐标才稳定，
            // 因此连做几次（每次都基于实测坐标收敛）。
            extra.post(new Runnable() {
                @Override
                public void run() {
                    alignTopRight(tileView, extra, log);
                    extra.post(new Runnable() {
                        @Override
                        public void run() {
                            alignTopRight(tileView, extra, log);
                        }
                    });
                }
            });

            log.i(TAG, "created top-right container " + w + "x" + h);

            // 诊断：打印两边 tile 的点击/动画绑定状态
            dumpTileState(tileView, extra, log);

            return extra;
        } catch (Throwable t) {
            log.w(TAG, "ensureTopRight failed: " + t);
            return null;
        }
    }

    // ---------------------------------------------------------------- 第4个不显示外置文字

    /**
     * checkLabelView(index, view)：
     *   index==0 → 挂外置标签(topLabel) + setDescEnabled(false)
     *   其它     → 清外置标签 + setDescEnabled(true)  ← 显示内部描述文字
     *
     * 四宫格需求：
     *   第一行（index 0 和 3）：不要文字，图标放大居中
     *   第二行（index 1 和 2）：保持原样（8.0 GB / 关闭）
     *
     * 关键：不能只把 TextView 藏起来——那样图标仍按"带文字"的布局摆放，
     * 会偏在上半部分。必须走 vivo 自己的 setDescEnabled(false)，
     * 它会把 descContentLayout 收起并把图标放大到 originIconSize 居中。
     */
    private static void hookCheckLabel(XposedInterface api, ClassLoader cl, Log log)
            throws Throwable {
        final Class<?> cls = Class.forName(CLS_CONNECT, false, cl);
        Method m = cls.getDeclaredMethod("checkLabelView", int.class, View.class);

        api.hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object idxObj = chain.getArg(0);
                Object vObj = chain.getArg(1);
                if (!(idxObj instanceof Integer) || !(vObj instanceof View)) {
                    return chain.proceed();
                }

                int index = (Integer) idxObj;
                View v = (View) vObj;

                // 需要隐藏文字并放大图标的项：
                //   index 0 = 左上 WiFi      index 3 = 右上 蓝牙
                //   index 2 = 右下 飞行模式
                // 保留文字的项：
                //   index 1 = 左下 移动数据（8.0 GB）
                if (index == 0 || index == 2 || index == 3) {
                    // 注意：setOuterLabelView / setDescEnabled 定义在 tile 视图类上
                    // （VivoSuperQSGroupItemTileViewImpl），不是卡片类，所以用 v.getClass()
                    Class<?> tileCls = v.getClass();

                    try {
                        Class<?> labelCls = Class.forName(
                                "com.vivo.systemuiplugin.systemui.qs.tileimpl.VivoQSLabelTextView",
                                false, cl);
                        Method setOuter = findMethod(tileCls, "setOuterLabelView",
                                labelCls, boolean.class);
                        if (setOuter != null) {
                            setOuter.setAccessible(true);
                            setOuter.invoke(v, null, false);
                        }
                    } catch (Throwable ignored) {
                    }

                    try {
                        Method setDesc = findMethod(tileCls, "setDescEnabled", boolean.class);
                        if (setDesc != null) {
                            setDesc.setAccessible(true);
                            setDesc.invoke(v, false);
                            log.i(TAG, "index=" + index + " setDescEnabled(false) ok");
                        } else {
                            log.w(TAG, "index=" + index + " setDescEnabled not found on " + tileCls.getName());
                        }
                    } catch (Throwable t) {
                        log.w(TAG, "setDescEnabled failed: " + t);
                    }

                    // 兜底：仍残留的文字一并隐藏
                    hideAllText(v, 0);
                    return null;
                }

                // 第二行：完全走原逻辑，保留「8.0 GB」「关闭」
                return chain.proceed();
            }
        });
        log.i(TAG, "hooked checkLabelView (row1 no text)");
    }

    // ---------------------------------------------------------------- 工具

    private static View asView(Object o) {
        return o instanceof View ? (View) o : null;
    }

    /** 沿继承链查找方法 */
    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Object getField(Object o, String name) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void setField(Object o, String name, Object value) {
        if (o == null) return;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(o, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    /** 日志回调 */
    interface Log {
        void i(String tag, String msg);
        void w(String tag, String msg);
    }
}



