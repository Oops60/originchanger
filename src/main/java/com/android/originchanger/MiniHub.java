package com.android.originchanger;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 二级菜单「常用磁贴，一组收好」—— 长按连接组右下角那枚格子触发。
 *
 * ══════════════════════════════════════════════════════════════════
 * 需求（用户 2026-12-06 明确）
 * ══════════════════════════════════════════════════════════════════
 *   ① 尺寸序列**固定**为 7 个位置：
 *        位置 1  4x1
 *        位置 2  2x2
 *        位置 3  2x2
 *        位置 4  2x2
 *        位置 5  2x2
 *        位置 6  4x1
 *        位置 7  4x1
 *
 *   ② 内容可以随意拖拽调换，但**尺寸跟位置走**：
 *        把位置 1 的内容拖到位置 2 → 它变 2x2；
 *        原位置 2 的内容顶上位置 1 → 它变 4x1。
 *      即「内容不重要，顺序始终是 4x1 2x2 2x2 2x2 2x2 4x1 4x1」。
 *
 *   ③ 前三个位置（1/2/3）就是一级菜单里显示的那三个；
 *      位置 4~7 的内容显示在一级菜单右下角的**四个小磁贴**里。
 *
 *   ④ 四个小磁贴**不能**在一级菜单开关，只能在这个二级菜单里开关。
 *
 *   ⑤ 排序结果要**持久化**，重开控制中心保留。
 *
 * ══════════════════════════════════════════════════════════════════
 * 页面形式
 * ══════════════════════════════════════════════════════════════════
 *   和「长按滑条」一样展开一个全新界面 —— 这里做成盖在 QS 上方的
 *   全屏 FrameLayout，自己处理返回。
 */
final class MiniHub {

    private static final String TAG = "MiniHub";

    // ── 位置规格 ────────────────────────────────────────────────
    /**
     * 每个位置的尺寸类型：true = 4x1（通栏 PILL），false = 2x2（半宽 SQUARE）。
     *
     * 用户指定的顺序（2026-12-06）：
     *   4x1  2x2  2x2  2x2  2x2  4x1  4x1
     *
     * ⚠ 注意这与 HyperChanger 的默认不同：
     *   HyperChanger 是 位置1~4 = 2x2、其余 = 4x1；
     *   这里按用户要求配置成 1=4x1、2~5=2x2、6~7=4x1。
     *   算法（expandedRows）复用，样式表按需求配。
     */
    private static final boolean[] WIDE = {
            true,   // 位置 1: 4x1
            false,  // 位置 2: 2x2
            false,  // 位置 3: 2x2
            false,  // 位置 4: 2x2
            false,  // 位置 5: 2x2
            true,   // 位置 6: 4x1
            true    // 位置 7: 4x1
    };

    static final int SLOT_COUNT = WIDE.length;

    /** 一级菜单里直接显示的位置数（前三个）。 */
    static final int VISIBLE_IN_LEVEL1 = 3;

    // ── 磁贴目录（内容池）──────────────────────────────────────
    /**
     * 可选磁贴清单。id 用于持久化，name 用于显示。
     * ⚠ 顺序就是默认顺序；实际顺序由用户拖拽决定并持久化。
     */
    static final String[] TILE_IDS = {
            "airplane", "wifi", "bluetooth", "cellular",
            "hotspot", "location", "vibrate", "silent",
            "sleep", "dnd", "flashlight", "screenrecord",
            "eyecare", "rotation", "interconnect"
    };

    static final String[] TILE_NAMES = {
            "飞行模式", "WLAN", "蓝牙", "移动数据",
            "个人热点", "定位服务", "振动模式", "静音模式",
            "睡眠", "免打扰", "手电筒", "录屏",
            "护眼模式", "竖屏锁定", "vivo互传"
    };

    // ── 运行时状态 ──────────────────────────────────────────────
    /** 每个位置放哪个磁贴（存 TILE_IDS 的下标）。长度 = SLOT_COUNT。 */
    private static int[] sOrder;
    /** 每个位置是否开启。长度 = SLOT_COUNT。 */
    private static boolean[] sEnabled;

    /** 当前弹出的二级页面（null = 未展开）。 */
    private static View sSheet;
    /** 预测性返回回调（手势返回用）。 */
    private static Object sBackCallback;
    private static Object sBackDispatcher;
    private static boolean sOpen;

    /**
     * 探测 vivo 的磁贴详情对话框 API（一次性）。
     *
     * 目的：找到「用自定义 View 展开详情页」的入口。
     * dex 字符串里已确认存在：
     *   VivoQsTileDetailDialog
     *   VivoQsTileDetailDialogManager
     *   showDetailWithView / showDetailAdapter / showDetailDialog
     * 但拿不到签名，只能运行时反射枚举。
     */
    static void probeDetailApi(ClassLoader pluginCl) {
        try {
            StringBuilder sb = new StringBuilder();
            String[] names = {
                    "com.vivo.systemuiplugin.systemui.qs.utils.QSVLiquidSpringAnimationHelper",
                    "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.QSVLiquidSpringAnimationConfig"
            };
            for (String n : names) {
                sb.append("=== ").append(n).append(" ===\n");
                try {
                    Class<?> c = Class.forName(n, false, pluginCl);
                    sb.append("  super=").append(c.getSuperclass()).append('\n');
                    for (java.lang.reflect.Constructor<?> ct : c.getDeclaredConstructors()) {
                        sb.append("  ctor ").append(ct.toGenericString()).append('\n');
                    }
                    for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                        String mn = m.getName();
                        if (true) {
                            sb.append("  m ").append(m.toGenericString()).append('\n');
                        }
                    }
                    for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                        sb.append("  f ").append(f.toGenericString()).append('\n');
                    }
                } catch (Throwable t) {
                    sb.append("  FAIL: ").append(t).append('\n');
                }
            }
            CcGroupExpand.writeFileStatic("/sdcard/spring_api.txt", sb.toString());
            CcGroupExpand.debugMarkStatic("spring-api-probed");
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("spring-api-fail");
        }
    }

    /**
     * 方案一（第二版）：走 vivo 完整的 show(tileId) 流程。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么第一版失败（2026-12-06 实测堆栈）
     * ══════════════════════════════════════════════════════════════
     *   new Dialog(ctx).show() 直接崩在 vivo 的 onStart():
     *     NPE at VivoQsTileDetailDialog.onStart(:103)
     *   因为 onStart 依赖 show(tileId) 流程里预置的 mTile 等状态。
     *
     * ══════════════════════════════════════════════════════════════
     * 正确入口（反射确认）
     * ══════════════════════════════════════════════════════════════
     *   VivoQsTileDetailDialogManager$Holder.INSTANCE   单例，无需 init
     *   VivoQsTileDetailDialogManager.showDetailDialog(String tileId)
     *   VivoQsTileDetailDialog.show(String tileId)
     *   VivoQsTileDetailDialog.getRootView() : ViewGroup
     *   VivoQsTileDetailDialog.mTile : String（public 字段）
     *
     *   策略：先用一个 vivo 认识的 tileId 走完整流程弹出，
     *   成功后再往 getRootView() 里注入我们的磁贴网格。
     *
     * @param probeTile 用来触发弹出的磁贴 id（先试 "wifi"）
     */
    static boolean openWithNativeDialog(Context ctx, ClassLoader pluginCl, String probeTile) {
        try {
            Class<?> holderCls = Class.forName(
                    "com.vivo.systemuiplugin.systemui.qs.VivoQsTileDetailDialogManager$Holder",
                    false, pluginCl);
            Object mgr = holderCls.getField("INSTANCE").get(null);
            if (mgr == null) {
                CcGroupExpand.debugMarkStatic("native-no-holder");
                return false;
            }

            // ⚠ showDetailDialog 内部用 mContext 构造 Dialog，
            //   实测 Holder.INSTANCE 的 mContext 可能是 null
            //   （NPE at Dialog.<init> from showDetailDialog）。
            //   直接给字段赋值。
            try {
                java.lang.reflect.Field fCtx = mgr.getClass().getField("mContext");
                Object cur = fCtx.get(mgr);
                if (cur == null) {
                    fCtx.set(mgr, ctx);
                    CcGroupExpand.debugMarkStatic("native-ctx-injected");
                }
            } catch (Throwable ignored) {
            }
            // 再调 init 确保其它状态就绪
            try {
                mgr.getClass().getMethod("init", Context.class).invoke(mgr, ctx);
            } catch (Throwable ignored) {
            }
            // init 可能覆盖 mContext，再补一次
            try {
                java.lang.reflect.Field fCtx = mgr.getClass().getField("mContext");
                if (fCtx.get(mgr) == null) fCtx.set(mgr, ctx);
            } catch (Throwable ignored) {
            }

            // 走完整流程弹出
            mgr.getClass().getMethod("showDetailDialog", String.class)
                    .invoke(mgr, probeTile);
            CcGroupExpand.debugMarkStatic("native-shown-" + probeTile);

            // 拿到 dialog 实例
            Object dlg = null;
            try {
                dlg = mgr.getClass().getField("mVivoQsTileDetailDialog").get(mgr);
            } catch (Throwable ignored) {
            }
            if (dlg == null) {
                CcGroupExpand.debugMarkStatic("native-no-dialog");
                return true;    // vivo 自己的面板已经弹出来了
            }

            // ══════════════════════════════════════════════════════════
            // 延迟注入
            //
            // 实测（2026-12-06）：
            //   hostWH=0x0  hostChildren=0  hostKind=rootView
            //   → showDetailDialog 返回时 Dialog 还没完成 onStart，
            //     mDetailLayout 尚未创建，rootView 也还没测量。
            //
            //   所以推迟到宿主 View 完成布局后再注入（post 到消息队列 +
            //   等 attach/尺寸就绪）。
            // ══════════════════════════════════════════════════════════
            final Object fDlg = dlg;
            final Context fCtx = ctx;
            final android.os.Handler h = new android.os.Handler(
                    android.os.Looper.getMainLooper());
            final int[] tries = new int[]{0};
            Runnable injector = new Runnable() {
                public void run() {
                    tries[0]++;
                    try {
                        if (tryInject(fDlg, fCtx)) {
                            CcGroupExpand.debugMarkStatic("native-injected-ok");
                            return;
                        }
                    } catch (Throwable t) {
                        CcGroupExpand.debugMarkStatic("inject-throw");
                    }
                    if (tries[0] < 40) {
                        h.postDelayed(this, 80L);
                    } else {
                        CcGroupExpand.debugMarkStatic("inject-timeout");
                    }
                }
            };
            h.postDelayed(injector, 120L);

            // Dialog 关闭时恢复一级菜单内容
            try {
                final Class<?> fDlgCls = dlg.getClass();
                // android.app.Dialog.OnDismissListener
                android.content.DialogInterface.OnDismissListener od =
                        new android.content.DialogInterface.OnDismissListener() {
                            public void onDismiss(android.content.DialogInterface d) {
                                restoreQsContent();
                                CcGroupExpand.debugMarkStatic("native-dismissed");
                            }
                        };
                ((android.app.Dialog) dlg).setOnDismissListener(od);
            } catch (Throwable ignored) {
            }
            CcGroupExpand.debugMarkStatic("native-injected");
            return true;
        } catch (Throwable t) {
            java.io.StringWriter sw = new java.io.StringWriter();
            java.io.PrintWriter pw = new java.io.PrintWriter(sw);
            // 展开 cause 链，reflection 包了一层要看内层
            Throwable cur = t;
            int depth = 0;
            while (cur != null && depth < 6) {
                sw.append("\n[level ").append(String.valueOf(depth)).append("] ")
                  .append(cur.getClass().getName()).append(": ").append(cur.getMessage())
                  .append('\n');
                StackTraceElement[] st = cur.getStackTrace();
                for (int i = 0; i < Math.min(6, st.length); i++) {
                    sw.append("    at ").append(st[i].toString()).append('\n');
                }
                cur = cur.getCause();
                depth++;
            }
            CcGroupExpand.writeFileStatic("/sdcard/native_dialog_err.txt", sw.toString());
            CcGroupExpand.debugMarkStatic("native-fail-"
                    + (t.getCause() != null ? t.getCause().getClass().getSimpleName()
                                            : t.getClass().getSimpleName()));
            return false;
        }
    }

    private static ViewGroup sNativeHost;



    private MiniHub() {
    }

    // ══════════════════════════════════════════════════════════════
    // 顺序状态
    // ══════════════════════════════════════════════════════════════

    /** 默认顺序：前三个给一级菜单，后四个给小磁贴。 */
    private static int[] defaultOrder() {
        // ══════════════════════════════════════════════════════════
        // 默认布局（2026-12-08 用户最终要求）
        // ══════════════════════════════════════════════════════════
        //  连接区结构（一级控制中心 2x2 卡片）：
        //    ├ 大圆1 WiFi      ┐
        //    ├ 大圆2 蓝牙      ├→ 对应二级菜单**前三个位置**
        //    ├ 大圆3 移动数据  ┘
        //    └ 概览区（4 个小圆）← 由二级菜单**后四个位置**决定
        //
        //  位置序列 4x1, 2x2, 2x2, 2x2, 2x2, 4x1, 4x1：
        //    [0] 4x1  WiFi       (1)  ← 连接区大圆1
        //    [1] 2x2  蓝牙       (2)  ← 连接区大圆2
        //    [2] 2x2  移动数据   (3)  ← 连接区大圆3
        //    [3] 2x2  热点       (4)  ┐
        //    [4] 2x2  定位       (5)  ├ 概览区（MINI_SLOTS）
        //    [5] 4x1  互传      (14)  │
        //    [6] 4x1  飞行模式   (0)  ┘
        // ══════════════════════════════════════════════════════════
        return new int[]{1, 2, 3, 4, 5, 14, 0};
    }

    private static boolean[] defaultEnabled() {
        boolean[] e = new boolean[SLOT_COUNT];
        Arrays.fill(e, true);
        return e;
    }

    /** 确保状态已初始化（首次加载时读盘）。 */
    static synchronized void ensureLoaded(Context ctx) {
        if (sOrder != null && sEnabled != null) return;
        sOrder = defaultOrder();
        sEnabled = defaultEnabled();
        load(ctx);
    }

    static synchronized int tileIdAt(int slot) {
        if (slot < 0 || slot >= SLOT_COUNT) return -1;
        if (sOrder == null) return -1;
        return sOrder[slot];
    }

    static synchronized boolean enabledAt(int slot) {
        if (slot < 0 || slot >= SLOT_COUNT) return false;
        if (sEnabled == null) return false;
        return sEnabled[slot];
    }

    /** 位置是否是通栏（4x1）。 */
    static boolean isWide(int slot) {
        return slot >= 0 && slot < SLOT_COUNT && WIDE[slot];
    }

    /**
     * 后台预热 MiniHub 用到的类，减少长按时的主线程耗时。
     * （2026-12-08 修「长按卡死」）
     */
    static void prewarmMiniHubClasses() {
        try {
            Class.forName("android.view.GestureDetector", false,
                    MiniHub.class.getClassLoader());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 构建单个磁贴 View（供原生详情容器 NativeDetailContent 使用）。
     *
     * 与旧的 makeTile 是同一个实现 —— 只是把访问权限放开，
     * 让原生容器路径能复用，不必重复写一套磁贴样式。
     */
    static View buildTileView(Context ctx, int slot) {
        try {
            return makeTile(ctx, slot);
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("buildtile-fail-" + slot);
            return null;
        }
    }

    // ══════════════════════════════════════════════════════════════
    // 从 vivo 原生磁贴抓取真实图标
    // ══════════════════════════════════════════════════════════════
    //  用户要求：「里面的图标采用系统原生的」。
    //  方案：二级菜单打开**之前**（一级内容还没被隐藏），
    //  遍历 QS 面板里的原生磁贴 View，按 content-desc 匹配，
    //  把它们的 ImageView.getDrawable() 缓存下来复用。
    // ══════════════════════════════════════════════════════════════
    private static final java.util.Map<String, android.graphics.drawable.Drawable> sIconCache =
            new java.util.HashMap<>();

    /** 从 root 子树里抓取所有原生磁贴图标，按 content-desc 关键字归类。 */
    // ══════════════════════════════════════════════════════════════
    // 从 vivo 原生磁贴抓取图标（2026-12-08 重写）
    // ══════════════════════════════════════════════════════════════
    //  实测 QS 控件树（/sdcard/qs_tree.txt）：
    //    VivoEffectSimpleView            ← 磁贴卡片 w=553 h=562
    //      └ VivoEffectRelativeLayout #root_view
    //          ├ #top_group_content    ← 左上组
    //          │   └ VivoQSIconViewImpl #vivo_icon_view w=203
    //          │       └ SlashImageView #icon [WifiGlyphDrawable]   ← 图标本体
    //          ├ #bottom_layout
    //          │   └ ... #icon [BitmapDrawable 267x267]            ← 移动数据
    //          └ #br_container
    //              └ ... #icon [VectorDrawable 224x224]            ← 蓝牙
    //
    //  → 图标 = `#icon`（SlashImageView），统一 203x203。
    //  抓取策略：找所有 #icon，按其在磁贴里的位置（左上/左下/右上/右下）
    //  映射到对应磁贴类型。
    // ══════════════════════════════════════════════════════════════
    private static final java.util.List<android.graphics.drawable.Drawable> sCapturedIcons =
            new java.util.ArrayList<>();
    private static final java.util.List<String> sCapturedPos = new java.util.ArrayList<>();

    static void captureNativeIcons(View root) {
        if (root == null) return;
        try {
            sCapturedIcons.clear();
            sCapturedPos.clear();
            sIconCache.clear();
            sEffectViews = 0;

            // 找磁贴卡片：所有 VivoEffectSimpleView 且子里有 #root_view
            collectTiles(root, 0);

            StringBuilder sb = new StringBuilder();
            sb.append("effectViews=").append(sEffectViews).append(" tiles=").append(sCapturedIcons.size()).append('\n');
            for (int i = 0; i < sCapturedIcons.size(); i++) {
                android.graphics.drawable.Drawable d = sCapturedIcons.get(i);
                sb.append("  ").append(i).append(": ").append(sCapturedPos.get(i))
                  .append(" cls=").append(d == null ? "null" : d.getClass().getSimpleName())
                  .append(" intrinsic=").append(d == null ? "-" : d.getIntrinsicWidth() + "x" + d.getIntrinsicHeight())
                  .append('\n');
            }
            try {
                java.io.FileOutputStream fo = new java.io.FileOutputStream("/sdcard/icon_capture.txt");
                fo.write(sb.toString().getBytes("UTF-8"));
                fo.close();
            } catch (Throwable ignored) {
            }
            CcGroupExpand.debugMarkStatic("icons-cap-" + sIconCache.size());
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("icons-fail");
        }
    }

    private static int sEffectViews;

    /** 递归找磁贴卡片里的图标。 */
    private static void collectTiles(View v, int depth) {
        if (v == null || depth > 60) return;
        String cn = v.getClass().getSimpleName();
        // 类名可能带后缀，用 contains 匹配
        if (cn.contains("VivoEffectSimpleView")) {
            sEffectViews++;
            if (v.getWidth() > 300 && v.getHeight() > 300) {
                captureGridIcons(v, depth + 1);
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectTiles(g.getChildAt(i), depth + 1);
            }
        }
    }

    /** 在磁贴内按位置分区抓 #icon。 */
    private static void captureGridIcons(View tile, int depth) {
        captureZone(tile, "top", "W");
        captureZone(tile, "bottom", "S");
        captureZone(tile, "br_container", "E");
    }

    private static void captureZone(View v, String zoneIdName, String tag) {
        View zone = findById(v, zoneIdName, 0);
        if (zone == null) return;
        android.graphics.drawable.Drawable d = findIconDrawable(zone, 0);
        if (d != null) {
            sCapturedIcons.add(d);
            sCapturedPos.add(tag);
        }
    }

    /** 找子树里的 #icon（SlashImageView）。 */
    private static android.graphics.drawable.Drawable findIconDrawable(View v, int depth) {
        if (v == null || depth > 12) return null;
        if (v instanceof android.widget.ImageView) {
            try {
                int id = v.getId();
                String name = "";
                if (id != View.NO_ID) {
                    String rn = v.getResources().getResourceName(id);
                    if (rn != null) name = rn.substring(rn.indexOf('/') + 1);
                }
                if ("icon".equals(name)) {
                    android.graphics.drawable.Drawable d = ((android.widget.ImageView) v).getDrawable();
                    if (d != null) return d;
                }
            } catch (Throwable ignored) {
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                android.graphics.drawable.Drawable d = findIconDrawable(g.getChildAt(i), depth + 1);
                if (d != null) return d;
            }
        }
        return null;
    }

    /** 按 id 名找 View。 */
    private static View findById(View v, String idName, int depth) {
        if (v == null || depth > 12) return null;
        try {
            int id = v.getId();
            if (id != View.NO_ID) {
                String rn = v.getResources().getResourceName(id);
                if (rn != null && rn.endsWith("/" + idName)) return v;
            }
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findById(g.getChildAt(i), idName, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 取缓存的图标（按抓取顺序）。 */
    static android.graphics.drawable.Drawable capturedIcon(int index) {
        if (index >= 0 && index < sCapturedIcons.size()) return sCapturedIcons.get(index);
        return null;
    }

    /**
     * 磁贴类型 → 抓取到的图标索引。
     *   抓取顺序由 captureZone 决定：W(0), S(1), E(2)
     *   vivo 2x2 连接组布局：左上 WLAN、左下 移动数据、右上 蓝牙
     */
    static int iconIndexFor(int tileId) {
        switch (tileId) {
            case 1: return 0;   // WLAN   ← W 区
            case 3: return 1;   // 移动数据 ← S 区
            case 2: return 2;   // 蓝牙   ← E 区
            default: return -1;
        }
    }

    static int capturedCount() {
        return sCapturedIcons.size();
    }


    /**
     * 磁贴类型 → 图标资源名。
     *
     * ══════════════════════════════════════════════════════════════
     * 全部为**矢量图**（VectorDrawable），由用户提供的高精度位图
     * 经 OpenCV findContours + approxPolyDP 描迹生成
     * （2026-12-08，viewport 24x24，路径点 34~251）。
     * ══════════════════════════════════════════════════════════════
     */
    static String tileIconRes(int tileId, boolean on) {
        switch (tileId) {
            case 0:  return "ic_airplane";    // 飞行模式
            case 1:  return "ic_wifi";        // WLAN
            case 2:  return "ic_bluetooth";   // 蓝牙
            case 3:  return "ic_signal";      // 移动数据
            case 4:  return on ? "ic_hotspot_on" : "ic_hotspot_off";
            case 5:  return "ic_location";    // 定位服务
            // ── 以下暂无矢量资源，回退自绘 ──────────────
            case 6:  return null;             // 振动模式
            case 7:  return null;             // 静音模式
            case 8:  return null;             // 睡眠
            case 9:  return null;             // 免打扰
            case 10: return null;             // 手电筒
            case 11: return null;             // 录屏
            case 12: return null;             // 护眼模式
            case 13: return null;             // 竖屏锁定
            case 14: return "ic_interconnect";// vivo 互传
            default: return null;
        }
    }

    /**
     * 磁贴 id → drawable 资源 id（直接引用，保证不被资源压缩删掉）。
     *
     * 与 {@link #tileIconRes} 一一对应；新增图标时两处同步。
     */
    static int tileDrawableId(int tileId, boolean on) {
        switch (tileId) {
            case 0:  return R.drawable.ic_airplane;
            case 1:  return R.drawable.ic_wifi;
            // ══════════════════════════════════════════════════════
            // 2026-12-10 用户要求：**蓝牙用系统原生图标，模块不自绘**
            // ══════════════════════════════════════════════════════
            //  返回 0 → IconView 会走「拿系统原生 drawable」的分支。
            //  实现在 nativeBluetoothIcon()（下面）。
            // ══════════════════════════════════════════════════════
            case 2:  return 0;
            case 3:  return R.drawable.ic_signal;
            case 4:  return on ? R.drawable.ic_hotspot_on : R.drawable.ic_hotspot_off;
            case 5:  return R.drawable.ic_location;
            case 14: return R.drawable.ic_interconnect;
            default: return 0;
        }
    }

    static String tileName(int id) {
        return (id >= 0 && id < TILE_NAMES.length) ? TILE_NAMES[id] : "?";
    }

    static String tileId(int id) {
        return (id >= 0 && id < TILE_IDS.length) ? TILE_IDS[id] : "";
    }

    /**
     * 交换两个位置的内容。
     *
     * 这就是「拖拽调换」的核心：内容互换，但**位置尺寸不变** ——
     * 所以调到通栏位的磁贴自动变 4x1，调到半宽位的自动变 2x2。
     */
    static synchronized boolean swap(int a, int b) {
        if (sOrder == null || a < 0 || b < 0 || a >= SLOT_COUNT || b >= SLOT_COUNT) {
            return false;
        }
        if (a == b) return false;
        int t = sOrder[a];
        sOrder[a] = sOrder[b];
        sOrder[b] = t;
        // 开启状态也跟着内容走
        boolean e = sEnabled[a];
        sEnabled[a] = sEnabled[b];
        sEnabled[b] = e;
        return true;
    }

    /** 把 from 位置移动到 to 位置（中间顺位顶替）。 */
    static synchronized boolean move(int from, int to) {
        if (sOrder == null || from == to
                || from < 0 || to < 0 || from >= SLOT_COUNT || to >= SLOT_COUNT) {
            return false;
        }
        int movingId = sOrder[from];
        boolean movingOn = sEnabled[from];
        if (from < to) {
            // 后面的依次前移
            for (int i = from; i < to; i++) {
                sOrder[i] = sOrder[i + 1];
                sEnabled[i] = sEnabled[i + 1];
            }
        } else {
            for (int i = from; i > to; i--) {
                sOrder[i] = sOrder[i - 1];
                sEnabled[i] = sEnabled[i - 1];
            }
        }
        sOrder[to] = movingId;
        sEnabled[to] = movingOn;
        return true;
    }

    static synchronized void setEnabled(int slot, boolean on) {
        if (sEnabled == null || slot < 0 || slot >= SLOT_COUNT) return;
        sEnabled[slot] = on;
    }

    // ══════════════════════════════════════════════════════════════
    // 持久化
    // ══════════════════════════════════════════════════════════════

    /** 设置页（app 进程）与 SystemUI 之间的约定文件名。 */
    private static final String FILE_NAME = "minihub.txt";

    /** 注册包名，同时是 app 私有目录的路径片段。 */
    private static final String PKG = "com.android.originchanger";

    /**
     * SystemUI 侧读取用的绝对路径。
     *
     * 为什么是这里：模块寄生在 SystemUI 里，**不该为了同步几十字节的布局配置
     * 去向用户申请 MANAGE_EXTERNAL_STORAGE**（所有文件访问权限）。
     * 正确的方向是反过来 —— 让宿主进程来读属于本模块自己的配置：
     *
     *   · app 进程把文件写成 0644（见 save() 的 setReadable）
     *   · SystemUI 是 system uid，读 0644 没问题
     *   · 全程不需要任何存储权限
     *
     * 这也和模块里 SelfHeal 用 `chmod 644` 放开诊断文件的做法一致。
     * 注意用 /data/user/0 而不是 /data/data（后者是符号链接，早期启动阶段可能不可用）。
     */
    static final String APP_STATE_PATH =
            "/data/user/0/" + PKG + "/files/" + FILE_NAME;

    /**
     * 读取顺序：先看 app 写的（设置页改的就是这份），
     * 再回落到 SystemUI 自己的旧位置（兼容老数据）。
     *
     * 写入只写 app 私有目录 —— 那是设置页唯一保证可写的地方。
     */
    private static String[] statePaths(Context ctx) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>(2);
        try {
            java.io.File own = ctx.getFilesDir();
            if (own != null) {
                out.add(new java.io.File(own, FILE_NAME).getAbsolutePath());
            }
        } catch (Throwable ignored) {
        }
        out.add(APP_STATE_PATH);
        out.add("/data/user_de/0/com.android.systemui/batteryhollow/minihub.txt");
        return out.toArray(new String[0]);
    }

    /**
     * 存盘格式（纯文本，两行）：
     *   order=0,1,2,3,4,5,6
     *   enabled=1,1,1,1,1,1,1
     *
     * 写到 app 私有目录，**然后把权限放成 0644**，这样 SystemUI（system uid）
     * 能直接读 —— 全程不需要任何存储权限。
     *
     * 依次尝试每个候选路径，只要有一个写成功就返回 true，
     * 全失败才返回 false —— 调用方据此给用户提示。
     */
    static synchronized boolean save(Context ctx) {
        String body;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("order=");
            for (int i = 0; i < SLOT_COUNT; i++) {
                if (i > 0) sb.append(',');
                sb.append(sOrder[i]);
            }
            sb.append("\nenabled=");
            for (int i = 0; i < SLOT_COUNT; i++) {
                if (i > 0) sb.append(',');
                sb.append(sEnabled[i] ? 1 : 0);
            }
            body = sb.toString();
        } catch (Throwable t) {
            return false;
        }

        boolean any = false;
        for (String path : statePaths(ctx)) {
            try {
                File f = new File(path);
                File dir = f.getParentFile();
                if (dir != null && !dir.exists()) dir.mkdirs();
                FileOutputStream out = new FileOutputStream(f, false);
                try {
                    out.write(body.getBytes("UTF-8"));
                } finally {
                    out.close();
                }
                // 让 SystemUI / system uid 可读。setReadable(true, false)
                // 等价于 chmod 644：owner 可读写、group 和 other 只读。
                // app 进程对自己 files 下的文件有这个权限，不需要 root。
                f.setReadable(true, false);
                any = true;
            } catch (Throwable ignored) {
                // 这个路径写不了，换下一个
            }
        }
        return any;
    }

    private static void load(Context ctx) {
        for (String path : statePaths(ctx)) {
            if (loadFrom(path)) return;
        }
    }

    /** 从给定路径读一次；读到有效内容返回 true。 */
    private static boolean loadFrom(String path) {
        try {
            File f = new File(path);
            if (!f.exists() || !f.canRead()) return false;
            byte[] buf = new byte[(int) Math.min(f.length(), 4096)];
            FileInputStream in = new FileInputStream(f);
            int n;
            try {
                n = in.read(buf);
            } finally {
                in.close();
            }
            if (n <= 0) return false;
            String txt = new String(buf, 0, n, "UTF-8");
            boolean got = false;
            for (String line : txt.split("\n")) {
                line = line.trim();
                if (line.startsWith("order=")) {
                    String[] parts = line.substring(6).split(",");
                    if (parts.length != SLOT_COUNT) continue;
                    int[] ord = new int[SLOT_COUNT];
                    boolean ok = true;
                    for (int i = 0; i < SLOT_COUNT; i++) {
                        try {
                            int v = Integer.parseInt(parts[i].trim());
                            if (v < 0 || v >= TILE_IDS.length) { ok = false; break; }
                            ord[i] = v;
                        } catch (NumberFormatException e) {
                            ok = false;
                            break;
                        }
                    }
                    if (ok) { sOrder = ord; got = true; }
                } else if (line.startsWith("enabled=")) {
                    String[] parts = line.substring(8).split(",");
                    if (parts.length != SLOT_COUNT) continue;
                    boolean[] en = new boolean[SLOT_COUNT];
                    for (int i = 0; i < SLOT_COUNT; i++) {
                        en[i] = "1".equals(parts[i].trim());
                    }
                    sEnabled = en;
                    got = true;
                }
            }
            return got;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ══════════════════════════════════════════════════════════════
    // 二级页面 UI
    // ══════════════════════════════════════════════════════════════

    static boolean isOpen() {
        return sOpen;
    }

    /**
     * 弹出二级页面（盖在控制中心之上）。
     *
     * @param host QS 的根 View（用于取尺寸与挂载）
     */
    static void open(final View host, final Context ctx) {
        if (host == null || sOpen) return;
        ensureLoaded(ctx);
        try {
            // ⚠ 先真正隐藏一级控制中心内容（不是盖住），
            //   背景虚化保留 —— 用户明确要求「不要让我看见一级页面」。
            // 先抓原生图标（此时一级内容还在），再隐藏
            captureNativeIcons(host);
            hideQsContentForDetail(ctx);

            final FrameLayout root = new FrameLayout(ctx);
            // ⚠ 背景透明 —— 用户要求「不要盖住，也不要看见一级页面」：
            //   一级内容由 hideQsContentForDetail 真正隐藏（alpha=0 + INVISIBLE），
            //   这里不能再铺不透明底，否则就变成"盖住"了。
            root.setBackgroundColor(0x00000000);
            root.setClickable(true);                    // 吃掉下层的触摸
            root.setFocusable(true);
            root.setFocusableInTouchMode(true);
            // 拦截返回键：优先关闭二级页面，而不是收起整个控制中心
            // 返回键拦截：
            //   ⚠ 手势返回走预测性返回动画，不一定触发 View 的 onKey。
            //     必须同时注册 OnBackInvokedCallback（API 33+）+ onKey 兜底。
            root.setOnKeyListener(new View.OnKeyListener() {
                public boolean onKey(View v, int keyCode, android.view.KeyEvent e) {
                    if (keyCode == android.view.KeyEvent.KEYCODE_BACK
                            && e.getAction() == android.view.KeyEvent.ACTION_UP) {
                        close();
                        return true;
                    }
                    return false;
                }
            });
            root.requestFocus();

            // 返回手势：靠 CcGroupExpand 里的全局 hook 拦截
            //（见 MiniHub.handleBack()），这里不用自己注册。
            CcGroupExpand.debugMarkStatic("openfor-hook-back");

            FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            root.setLayoutParams(rlp);

            // ── 顶部栏：返回 + 标题
            LinearLayout header = new LinearLayout(ctx);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(dp(ctx, 20), dp(ctx, 44), dp(ctx, 20), dp(ctx, 12));

            TextView back = new TextView(ctx);
            back.setText("‹");
            back.setTextSize(30);
            back.setTextColor(0xFFFFFFFF);
            back.setPadding(dp(ctx, 8), 0, dp(ctx, 16), 0);
            back.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    close();
                }
            });
            header.addView(back);

            TextView title = new TextView(ctx);
            title.setText("常用磁贴，一组收好");
            title.setTextSize(20);
            title.setTextColor(0xFFFFFFFF);
            header.addView(title);

            FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.gravity = Gravity.TOP;
            root.addView(header, hlp);

            // ── 磁贴区（按固定尺寸序列排布）
            final LinearLayout body = new LinearLayout(ctx);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 24));

            buildSlots(ctx, body);

            android.widget.ScrollView scroll = new android.widget.ScrollView(ctx);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.addView(body);

            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            blp.topMargin = dp(ctx, 340);   // 避开状态栏与隐私提示
            root.addView(scroll, blp);

            // 加到 QS 根上
            if (!(host instanceof ViewGroup)) {
                CcGroupExpand.debugMarkStatic("minihub-host-not-vg");
                return;
            }
            ViewGroup hostVg = (ViewGroup) host;
            if (hostVg.getWidth() <= 0 || hostVg.getHeight() <= 0) {
                CcGroupExpand.debugMarkStatic("minihub-host-zero");
                return;
            }
            hostVg.addView(root);
            sSheet = root;
            sOpen = true;
            CcGroupExpand.debugMarkStatic("minihub-open");
        } catch (Throwable t) {
            sOpen = false;
            sSheet = null;
            CcGroupExpand.debugMarkStatic("minihub-open-fail");
        }
    }

    /**
     * 从指定起点 View 展开二级页面（带变形动画）。
     *
     * ① 连接中心整块 2x2 玻璃卡（实测 [152,492] 528x562）
     *    位移+变形 → 顶部 4x1（[139,340] 721x84），四条曲线同步插值。
     * ② 其余 6 枚磁贴从各自目标位置 scale 0.6→1.0、alpha 0→1，
     *    按 40ms 错开依次进场。
     */
    static void openFrom(final View origin, final View host, final Context ctx) {
        if (host == null || sOpen) return;
        ensureLoaded(ctx);
        // ⚠ 打开前先把所有磁贴同步成系统真实状态（用户：不要摆设）
        //   ⚠⚠ 必须在**任何绘制之前**完成，否则概览区会先画出旧图标、
        //   过一会儿才变成正确的（用户反馈的时序问题）。
        try {
            syncRealStates(ctx);
            // 同步完立即刷新概览区的绘制缓存
            invalidateMiniCluster();
        } catch (Throwable ignored) {
        }
        try {
            final int[] oLoc = new int[2];
            int oW = 0, oH = 0;
            if (origin != null && origin.getWidth() > 0) {
                origin.getLocationOnScreen(oLoc);
                oW = origin.getWidth();
                oH = origin.getHeight();
            }
            CcGroupExpand.writeFileStatic("/sdcard/origin.txt",
                    "origin=" + (origin == null ? "null" : origin.getClass().getSimpleName())
                    + " loc=" + oLoc[0] + "," + oLoc[1]
                    + " wh=" + oW + "x" + oH);
            CcGroupExpand.debugMarkStatic("openfrom-" + oLoc[0] + "x" + oLoc[1]
                    + "-" + oW + "x" + oH);

            // ⚠ 先抓原生图标（此时一级内容还在），再隐藏
            //   openFrom() 才是实际入口（CcGroupExpand:1398 调用它）
            captureNativeIcons(host);
            hideQsContentForDetail(ctx);

            final FrameLayout root = new FrameLayout(ctx);
            root.setBackgroundColor(0x00000000);
            root.setClickable(true);
            root.setFocusable(true);
            root.setFocusableInTouchMode(true);

            // ══════════════════════════════════════════════════════════
            // 退出机制一：点击任何空白处立即关闭（2026-12-08 重构）
            // ══════════════════════════════════════════════════════════
            //  ⚠ 不用 setOnClickListener：它只在「没有任何子 View 消费」时触发，
            //    磁贴之间的间隙常被上层 View 吃掉，导致「点了没反应」。
            //
            //  改用 dispatchTouchEvent 在**根节点**判定：
            //    按下 → 记坐标；抬起 → 若没移动超过阈值，且落点不在任何磁贴上
            //    → 立即关闭。
            //
            //  判定用「磁贴矩形 + 容差」：
            //    touchDown 落在磁贴外扩 6dp 的矩形之外 → 算空白 → 关闭。
            //    间隙很小（< 6dp）时不误触。
            // ══════════════════════════════════════════════════════════
            // ══════════════════════════════════════════════════════════
            // 返回手势（2026-12-08 阶段A：单一化）
            // ══════════════════════════════════════════════════════════
            //  ⚠ 之前这里注册 OnBackInvokedCallback，同时 CcGroupExpand
            //    又 hook 了 ViewRootImpl.handleOnBackPressed —— 两套拦截
            //    互相打架，导致返回手势行为混乱（有时退出了控制中心）。
            //  现在只保留 CcGroupExpand 的 ViewRootImpl hook（所有返回
            //  的汇聚点，最可靠），这里不再注册。
            // ══════════════════════════════════════════════════════════
            root.setOnKeyListener(new View.OnKeyListener() {
                public boolean onKey(View v, int keyCode, android.view.KeyEvent e) {
                    if (keyCode == android.view.KeyEvent.KEYCODE_BACK
                            && e.getAction() == android.view.KeyEvent.ACTION_UP) {
                        CcGroupExpand.debugMarkStatic("close-backkey");
                        close();
                        return true;
                    }
                    return false;
                }
            });
            final float[] downPt = new float[2];
            // ══════════════════════════════════════════════════════════
            // 长按关闭（2026-12-08 阶段A：开/关对称）
            // ══════════════════════════════════════════════════════════
            //  br_container 长按 → 打开（CcGroupExpand 里）
            //  二级菜单内长按 → 关闭（这里）
            //  ⚠ 和 root 的 onTouchListener 共存：
            //    长按由 GestureDetector 判定，短按空白仍由 onTouch 关闭。
            final android.view.GestureDetector closeDetector =
                    new android.view.GestureDetector(ctx,
                            new android.view.GestureDetector.SimpleOnGestureListener() {
                                @Override
                                public void onLongPress(android.view.MotionEvent e) {
                                    CcGroupExpand.debugMarkStatic("close-longpress");
                                    close();
                                }
                            });
            root.setOnTouchListener(new View.OnTouchListener() {
                public boolean onTouch(View v, android.view.MotionEvent e) {
                    // 长按检测优先
                    closeDetector.onTouchEvent(e);
                    // ↓ 原有的点击空白关闭逻辑
                    switch (e.getActionMasked()) {
                        case android.view.MotionEvent.ACTION_DOWN:
                            downPt[0] = e.getX();
                            downPt[1] = e.getY();
                            return false;
                        case android.view.MotionEvent.ACTION_UP:
                            float dx = e.getX() - downPt[0];
                            float dy = e.getY() - downPt[1];
                            float touchSlop = dp(ctx, 12);
                            if (dx * dx + dy * dy > touchSlop * touchSlop) return false;
                            if (isPointOnAnyTile(e.getX(), e.getY(), dp(ctx, 6))) {
                                return false;
                            }
                            CcGroupExpand.debugMarkStatic("close-blank");
                            close();
                            return true;
                        default:
                            return false;
                    }
                }
            });

            root.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));

            final FrameLayout stage = new FrameLayout(ctx);
            root.addView(stage, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));

            final int[][] rects = computeSlotRects(ctx, host);
            final View[] tiles = new View[SLOT_COUNT];
            for (int slot = 0; slot < SLOT_COUNT; slot++) {
                View t = makeTile(ctx, slot);
                int[] r = rects[slot];
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(r[2], r[3]);
                lp.leftMargin = r[0];
                lp.topMargin = r[1];
                stage.addView(t, lp);
                tiles[slot] = t;
            }

            final View first = tiles[0];
            final int[] r0 = rects[0];
            final int fW = oW;
            final int fH = oH;
            if (oW > 0 && oH > 0) {
                final int[] hLoc = new int[2];
                host.getLocationOnScreen(hLoc);
                final int sx = oLoc[0] - hLoc[0];
                final int sy = oLoc[1] - hLoc[1];

                FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) first.getLayoutParams();
                flp.leftMargin = sx;
                flp.topMargin = sy;
                flp.width = oW;
                flp.height = oH;
                first.setLayoutParams(flp);
                setGlassRadius(first, dp(ctx, 40));

                for (int i = 1; i < SLOT_COUNT; i++) {
                    tiles[i].setAlpha(0f);
                    tiles[i].setScaleX(0.6f);
                    tiles[i].setScaleY(0.6f);
                }

                android.animation.ValueAnimator va =
                        android.animation.ValueAnimator.ofFloat(0f, 1f);
                // ⚠ 2026-12-08 用户：「呼出动画太拖沓」→ 320ms 压到 180ms
                va.setDuration(180L);
                va.setInterpolator(new android.view.animation.DecelerateInterpolator());
                final int fDp = dp(ctx, 1);
                va.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                    public void onAnimationUpdate(android.animation.ValueAnimator a) {
                        float p = (Float) a.getAnimatedValue();
                        FrameLayout.LayoutParams lp =
                                (FrameLayout.LayoutParams) first.getLayoutParams();
                        lp.leftMargin = (int) (sx + (r0[0] - sx) * p);
                        lp.topMargin = (int) (sy + (r0[1] - sy) * p);
                        lp.width = (int) (fW + (r0[2] - fW) * p);
                        lp.height = (int) (fH + (r0[3] - fH) * p);
                        first.setLayoutParams(lp);
                        setGlassRadius(first, (40 + (26 - 40) * p) * fDp);
                    }
                });
                va.start();

                // ══════════════════════════════════════════════════════
                // 入场动画：**从上往下、一行一行**出现
                // （2026-12-08 用户：原来「一格一个」，改为逐行）
                // ══════════════════════════════════════════════════════
                //  行结构（WIDE 序列 4x1,2x2,2x2,2x2,2x2,4x1,4x1）：
                //    行0: slot 0
                //    行1: slot 1, 2
                //    行2: slot 3, 4
                //    行3: slot 5
                //    行4: slot 6
                //  同一行的磁贴**同时**出现，行间延迟 70ms。
                // ⚠ 2026-12-08 用户：「呼出动画太拖沓」
                //   原参数：起始 120ms + 每行 70ms + 时长 280ms
                //          → 最后一行 400+280 = 680ms 才结束，太慢。
                //   新参数：起始 40ms + 每行 28ms + 时长 150ms
                //          → 最后一行 152+150 = 302ms 结束，接近原生手感。
                final int[] ROW_OF = {0, 1, 1, 2, 2, 3, 4};
                final long ROW_DELAY = 28L;
                for (int i = 1; i < SLOT_COUNT; i++) {
                    int row = (i < ROW_OF.length) ? ROW_OF[i] : i;
                    tiles[i].animate().alpha(1f).scaleX(1f).scaleY(1f)
                            .setStartDelay(40L + row * ROW_DELAY)
                            .setDuration(150L)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator())
                            .start();
                }
            } else {
                for (View t : tiles) t.setAlpha(1f);
            }

            if (host instanceof ViewGroup && host.getWidth() > 0) {
                ((ViewGroup) host).addView(root);
                // 布局完成后记录每个磁贴的屏幕矩形（给「点空白关闭」判定用）
                root.post(new Runnable() {
                    public void run() {
                        clearTileRects();
                        setHitTestRoot(root);
                        // 位置 0 要等形变动画结束才到最终矩形，先记一次、
                        // 动画后再记一次
                        for (View t : tiles) recordTileRect(t);
                        CcGroupExpand.debugMarkStatic("tile-rects-" + sTileRects.size());
                        // 诊断：把每个磁贴矩形写到文件
                        StringBuilder rectSb = new StringBuilder();
                        for (android.graphics.Rect rr : sTileRects) {
                            rectSb.append(rr.left).append(',').append(rr.top)
                                  .append(',').append(rr.right).append(',').append(rr.bottom).append('\n');
                        }
                        rectSb.append("rootLoc=").append(sRootLoc[0]).append(',').append(sRootLoc[1]);
                        CcGroupExpand.writeFileStatic("/sdcard/tile_rects.txt", rectSb.toString());
                    }
                });
                root.postDelayed(new Runnable() {
                    public void run() {
                        clearTileRects();
                        setHitTestRoot(root);
                        for (View t : tiles) recordTileRect(t);
                    }
                }, 450L);
            } else {
                CcGroupExpand.debugMarkStatic("openfrom-host-zero");
                return;
            }
            sSheet = root;
            sOpen = true;
            CcGroupExpand.debugMarkStatic("minihub-open");
        } catch (Throwable t) {
            sOpen = false;
            sSheet = null;
            CcGroupExpand.writeFileStatic("/sdcard/openfrom_err.txt", String.valueOf(t));
            CcGroupExpand.debugMarkStatic("openfrom-fail-"
                    + t.getClass().getSimpleName());
        }
    }

    /**
     * 量出一级控制中心里各组件的位置和尺寸（作为二级页的基准）。
     *
     * 用户要求：二级页的 2x2 以一级连接中心的实际尺寸为准，
     * 4x1 按同比例推算。
     */
    static void measureOnly(View root) {
        try {
            StringBuilder sb = new StringBuilder();
            java.util.List<String> names = java.util.Arrays.asList(
                    "mix_iot_container",
                    "rv_first_container",
                    "vivo_super_qs_container");
            for (String n : names) {
                View v = findByIdNameStatic(root, n, 0);
                if (v == null) {
                    sb.append(n).append(" = NOT FOUND\n");
                    continue;
                }
                int[] loc = new int[2];
                v.getLocationOnScreen(loc);
                sb.append(n).append(" = [").append(loc[0]).append(',').append(loc[1])
                  .append("] w=").append(v.getWidth()).append(" h=").append(v.getHeight())
                  .append('\n');
            }
            // 量所有 2x2 尺寸的磁贴（500~620 宽）
            sb.append("\n-- 2x2 候选 --\n");
            collectTiles(root, sb, 0);
            CcGroupExpand.writeFileStatic("/sdcard/measure.txt", sb.toString());
            CcGroupExpand.debugMarkStatic("measure-done");
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("measure-fail");
        }
    }

    private static void collectTiles(View v, StringBuilder sb, int depth) {
        if (v == null || depth > 30) return;
        int w = v.getWidth(), h = v.getHeight();
        if (w >= 500 && w <= 620 && h >= 480 && h <= 700) {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            sb.append("  [").append(loc[0]).append(',').append(loc[1]).append("] ")
              .append(w).append('x').append(h).append("  ")
              .append(v.getClass().getSimpleName()).append('\n');
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectTiles(g.getChildAt(i), sb, depth + 1);
            }
        }
    }

    /** 设置玻璃圆角（尽力而为）。 */
    private static void setGlassRadius(View glass, float r) {
        try {
            glass.getClass().getMethod("setCustomRadius", float.class, float.class)
                    .invoke(glass, r, r);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 计算 7 个位置的矩形（相对 host）。
     * 磁贴区左右边缘 139/1300，间距 20。
     */
    /**
     * 计算 7 个位置的屏幕矩形（相对 host）。
     *
     * ══════════════════════════════════════════════════════════════
     * 尺寸全部来自一级控制中心的**实测值**（2026-12-07 /sdcard/mm.xml）
     * ══════════════════════════════════════════════════════════════
     *   2x2 磁贴   528 x 562      [152,492] / [760,492]
     *   4x1 磁贴  1136 x 216      [152,1804]
     *   磁贴左边界 152，右边界 1288
     *   两列间距   760 - (152+528) = 80
     *
     *   用户要求：「展开中心的 2x2 组件大小以一级控制中心的连接中心为准，
     *              其他的 4x1 再根据这个比例算」
     *   → 这里直接用实测值，不做任何缩放。
     * ══════════════════════════════════════════════════════════════
     *
     * 垂直排布（7 个位置）：
     *   位置1 4x1   216 高
     *   位置2/3 2x2 562 高（并排）
     *   位置4/5 2x2 562 高（并排）
     *   位置6 4x1   216 高
     *   位置7 4x1   216 高
     *   间距 40（与一级菜单一致）
     */
    private static int[][] computeSlotRects(Context ctx, View host) {
        int[] hLoc = new int[2];
        host.getLocationOnScreen(hLoc);

        // ══════════════════════════════════════════════════════════════
        // 尺寸按用户提供的参考图换算（2026-12-07）
        //
        // 参考图 711x1354，手机内容区 x=60..650（590 宽）对应实际 1440
        //   比例 = 1440 / 590 = 2.441
        //
        // 图上量得：
        //   磁贴左边界 x=100，右边界 x=592  →  宽 492 图px → 1201 实际
        //   两列分界   x=335               →  单列 235 图px → 574 实际
        //   2x2 高 155 图px → 378 实际
        //   4x1 高 82 图px  → 200 实际
        //   磁贴间距 22 图px → 54 实际
        //
        // 垂直起点要避开状态栏（状态栏保留不动，控件下移）
        //   状态栏底 ≈ 316，隐私提示 ≈ 400，磁贴从 440 开始
        // ══════════════════════════════════════════════════════════════
        // ══════════════════════════════════════════════════════════════
        // 铺满屏幕（2026-12-07 用户反馈「整体没填满屏幕」）
        // ══════════════════════════════════════════════════════════════
        //  可用区域：TOP=560 起，到底部导航条上方 ≈3078
        //           总高 = 2518
        //
        //  2x2 受**宽度**限制：两列并排 = W4，所以
        //     W2 = (W4 - COL_GAP) / 2 = (1161-55)/2 = 553  ← 已是最大
        //  因此只能靠**加大 4x1 高度**和**行间距**来填满。
        //
        //  新分配（总高 ≈ 2400，占可用区 95%）：
        //     4x1 高 320 × 3 = 960
        //     2x2 高 553 × 2 = 1106
        //     行距 84 × 4    = 336
        //     ──────────────────
        //     合计            = 2402
        // ══════════════════════════════════════════════════════════════
        // ══════════════════════════════════════════════════════════════
        // 按参考图实测比例重算（2026-12-07 高精度扫描）
        // ══════════════════════════════════════════════════════════════
        //  参考图（屏幕宽 533px）实测：
        //    磁贴区宽 493.8  = 92.6% 屏宽
        //    单列宽   235.6  = 44.2% 屏宽
        //    列间距   17.5   =  3.3% 屏宽
        //    4x1 高   104.4  = 19.6% 屏宽
        //    2x2 高   240    = 45.0% 屏宽（正方形，= 列宽）
        //    行间距   18.1   =  3.4% 屏宽
        //
        //  换算到 1440 屏宽：
        //    列宽   = 1440 × 0.442 = 636
        //    列间距 = 1440 × 0.033 =  48
        //    磁贴区 = 636×2 + 48   = 1320
        //    左边距 = (1440-1320)/2 = 60
        //    4x1 高 = 1440 × 0.196 = 282
        //    2x2 边 = 636（正方形）
        //    行间距 = 1440 × 0.034 =  49
        //
        //  总高 = 282 + 49 + 636 + 49 + 636 + 49 + 282 + 49 + 282 = 2314
        //  从 TOP=560 起 → 到 2874（屏幕 3168，底部导航约 90，够）
        // ══════════════════════════════════════════════════════════════
        // ⚠ 2026-12-07 用户：「整体大了点，缩小一点点」
        //   按参考图实测值 × 0.96 微调：
        //     列宽   636 → 610
        //     4x1 高 282 → 271
        //     间距   48/49 → 46/47
        //     磁贴区 = 610×2+46 = 1266，左边距 = (1440-1266)/2 = 87
        // ⚠ 2026-12-07 用户：「再小」→ 再 ×0.93
        //     列宽   610 → 567
        //     4x1 高 271 → 252
        //     间距   46/47 → 43/44
        //     磁贴区 = 567×2+43 = 1177，左边距 = (1440-1177)/2 = 131
        final int LEFT = 131;
        final int W2 = 567, H2 = 567;      // 正方形
        final int W4 = 1177, H4 = 252;
        final int COL_GAP = 43;
        final int ROW_GAP = 44;
        final int TOP = 560;

        // ══════════════════════════════════════════════════════════════
        // ⚠⚠ 2026-12-08 严重 bug 修复：坐标系混用
        // ══════════════════════════════════════════════════════════════
        //   LEFT / TOP 是**屏幕绝对坐标**（LEFT=131 是屏幕左边缘算起），
        //   但之前写成了 `LEFT - hLoc[0]` / `y - hLoc[1]`，
        //   把 host 的屏幕偏移（br_container 在 [442,803]）**又扣了一遍**：
        //     位置6 的 y = 2078 - 803 = 1275（相对）
        //     实际渲染在 root 里 → 屏幕 y = 1275 + 803 = 2078 ✓ 但尺寸被裁
        //     位置7 的 y = 2374 - 803 = 1571 → 超出可视区，被切掉
        //   所以屏幕上只看到前 5 个磁贴，后两个不见了。
        //
        //   正确做法：**统一用 root（全屏）坐标系**，不做任何 host 偏移。
        //   root 是 NotificationShadeWindowView，坐标原点就是屏幕左上角。
        // ══════════════════════════════════════════════════════════════
        int[][] r = new int[SLOT_COUNT][];
        final int left = LEFT;
        int y = TOP;

        // 位置 1：4x1
        r[0] = new int[]{left, y, W4, H4};
        y += H4 + ROW_GAP;

        // 位置 2/3：2x2 正方形并排
        r[1] = new int[]{left, y, W2, H2};
        r[2] = new int[]{left + W2 + COL_GAP, y, W2, H2};
        y += H2 + ROW_GAP;

        // 位置 4/5：2x2 正方形并排
        r[3] = new int[]{left, y, W2, H2};
        r[4] = new int[]{left + W2 + COL_GAP, y, W2, H2};
        y += H2 + ROW_GAP;

        // 位置 6：4x1
        r[5] = new int[]{left, y, W4, H4};
        y += H4 + ROW_GAP;

        // 位置 7：4x1
        r[6] = new int[]{left, y, W4, H4};

        // 底部越界保护：如果总高超出屏幕，整体上移
        int bottom = y + H4;
        int screenH = (host != null && host.getRootView() != null)
                ? host.getRootView().getHeight() : 3168;
        int maxBottom = screenH - dp(ctx, 24);
        if (bottom > maxBottom) {
            int shift = bottom - maxBottom;
            for (int[] rect : r) {
                if (rect != null) rect[1] -= shift;
            }
        }

        return r;
    }


    /** 关闭二级页面，并恢复一级控制中心内容。 */
    static void close() {
        try {
            if (sSheet != null && sSheet.getParent() instanceof ViewGroup) {
                ((ViewGroup) sSheet.getParent()).removeView(sSheet);
            }
        } catch (Throwable ignored) {
        }
        sSheet = null;
        sOpen = false;

        // ⚠ 必须恢复一级内容（之前的版本漏了这一步，
        //   导致退出后控制中心一直不可见）
        restoreQsContent();

        // vivo 可能在移除页面后重建视图树，补几次恢复
        final View qs = sQsRootForHub;
        if (qs != null) {
            qs.postDelayed(new Runnable() {
                public void run() {
                    forceRestore(qs, 0);
                }
            }, 120L);
            qs.postDelayed(new Runnable() {
                public void run() {
                    forceRestore(qs, 0);
                }
            }, 400L);
        }
        CcGroupExpand.debugMarkStatic("minihub-close");
    }

    /**
     * 按固定尺寸序列构建 7 个位置。
     *
     * 复用 HyperChanger 的 expandedRows() 配对算法（ControlCenterTileGroupSettings.kt）：
     *   · 遇到通栏（PILL/4x1）→ 自成一行，若前面有落单的半宽则先补一行
     *   · 遇到半宽（SQUARE/2x2）→ 先占左半，下一个半宽补右半凑成一行
     *   · 结尾落单的半宽 → 单独成行
     *
     * 这样「尺寸跟位置走、内容可任意调换」的语义自然成立。
     */
    private static void buildSlots(Context ctx, LinearLayout body) {
        List<List<Integer>> rows = expandedRows();
        for (List<Integer> rowSlots : rows) {
            if (rowSlots.size() == 1) {
                int slot = rowSlots.get(0);
                View tile = makeTile(ctx, slot);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(ctx, WIDE[slot] ? 84 : 150));
                lp.bottomMargin = dp(ctx, 10);
                body.addView(tile, lp);
            } else {
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = dp(ctx, 10);
                body.addView(row, rlp);
                for (int i = 0; i < rowSlots.size(); i++) {
                    int slot = rowSlots.get(i);
                    View tile = makeTile(ctx, slot);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            0, dp(ctx, 150), 1f);
                    if (i == 0) lp.rightMargin = dp(ctx, 5);
                    else lp.leftMargin = dp(ctx, 5);
                    row.addView(tile, lp);
                }
            }
        }
    }

    /**
     * 按尺寸序列把位置配对成行 —— 移植自 HyperChanger
     * ControlCenterTileGroupSettings.kt 的 CcTileGroup.expandedRows()。
     *
     * 原算法（Kotlin）：
     *   var half: Int? = null
     *   expandedOrder.forEach { index ->
     *     if (styles[index] == PILL) {
     *       if (previous != null) rows.add(listOf(previous))
     *       rows.add(listOf(index)); half = null
     *     } else if (previous == null) half = index
     *     else { rows.add(listOf(previous, index)); half = null }
     *   }
     *   half?.let { rows.add(listOf(it)) }
     */
    static List<List<Integer>> expandedRows() {
        List<List<Integer>> rows = new ArrayList<>();
        Integer half = null;
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            if (WIDE[slot]) {
                // 通栏：自成一行；前面落单的半宽先补掉
                if (half != null) {
                    rows.add(Collections.singletonList(half));
                    half = null;
                }
                rows.add(Collections.singletonList(slot));
            } else {
                if (half == null) {
                    half = slot;
                } else {
                    rows.add(Arrays.asList(half, slot));
                    half = null;
                }
            }
        }
        if (half != null) {
            rows.add(Collections.singletonList(half));
        }
        return rows;
    }

    /** 造一枚磁贴卡片。 */
    /**
     * 造一枚磁贴卡片，背景用 vivo 的液态玻璃。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么用 VivoEffectLinearLayout 而不是 VivoEffectSimpleView
     * ══════════════════════════════════════════════════════════════
     *   VivoEffectSimpleView 直接 new 会黑屏（2026-12-06 实测）：
     *   它没有 init()/applyGlass() 这些显式初始化方法，
     *   依赖 vivo 磁贴的 initBgView 流程注入材质数据。
     *
     *   VivoEffectLinearLayout 才是可用的入口（反射确认）：
     *     super = android.widget.LinearLayout
     *     ctor(Context, AttributeSet)
     *     init()                      ← 初始化材质引擎
     *     applyGlass()                ← 应用玻璃
     *     setCustomRadius(float,float)
     *     setEffectBackgroundColor(int)
     * ══════════════════════════════════════════════════════════════
     */
    /**
     * 造一枚磁贴。
     *
     * 布局参照一级控制中心的磁贴：
     *   4x1  ：图标左 + 标题右（横向排列）
     *   2x2  ：图标左上大号 + 标题 + 状态文字（竖向）
     */
    /**
     * 造一枚磁贴（按用户参考图设计）。
     *
     * 4x1: [图标]  标题
     *              状态
     * 2x2: [图标]
     *
     *      标题
     *      状态 ▾
     *
     * 图标是白色线条图标（用文字符号模拟，后续可换真实图标）。
     */
    private static View makeTile(final Context ctx, final int slot) {
        FrameLayout card = new FrameLayout(ctx);
        card.setClickable(true);

        boolean wide = WIDE[slot];

        // 背景：半透明 + 圆角 + 描边
        //
        // ⚠ 不再用 VivoEffectLinearLayout 做玻璃：
        //   实测（2026-12-07）init()/applyGlass() 都成功返回，
        //   但脱离 vivo 的 VivoBackground 渲染管线后**完全透明**，
        //   导致圆角看不见、文字被背景干扰。
        //   改为自绘半透明圆角矩形，视觉上接近参考图。
        // ── 圆角背景 ────────────────────────────────────────
        // 半径按参考图比例算（2026-12-07）：
        //   4x1 高 200 → 胶囊半径 100（高度一半）
        //   2x2 高 378 → iOS 圆角 55（参考图 38/259 的比例）
        // 4x1：胶囊 → 半径 = 高度/2 = 135（h=271）
        // 2x2：正方形 → iOS 26 圆角 122（边长 610，约 20%）
        final float radius = wide ? 126f : 113f;

        // 玻璃质感：竖向渐变（上亮下暗）+ 半透明 + 细描边
        //
        // vivo 原生玻璃走不通（材质引擎要 vivo 自己的父层），
        // Glassmio 是 Compose 库、当前 javac 构建引不进来。
        // 这里用渐变模拟 iOS 26 的玻璃质感，比纯色更接近。
        int topColor = sEnabled[slot] ? 0x66FFFFFF : 0x40FFFFFF;
        int bottomColor = sEnabled[slot] ? 0x22FFFFFF : 0x14FFFFFF;
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{topColor, bottomColor});
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(radius);
        g.setStroke(dp(ctx, 1), 0x33FFFFFF);
        card.setBackground(g);

        // ══════════════════════════════════════════════════════════
        // vivo 原生液态玻璃：attach + 尺寸确定后挂材质
        // ══════════════════════════════════════════════════════════
        //  ⚠ 必须在 attach 到窗口之后（native 要 ViewRootImpl）
        //  ⚠ 必须等尺寸 > 0（材质要按尺寸建蒙层）
        //  挂成功后把自绘的渐变背景清掉，让 native 玻璃透出来。
        card.addOnAttachStateChangeListener(
                new View.OnAttachStateChangeListener() {
                    public void onViewAttachedToWindow(View v) {
                        v.post(new Runnable() {
                            public void run() {
                                applyVivoGlass(v, radius);
                            }
                        });
                    }
                    public void onViewDetachedFromWindow(View v) {
                    }
                });

        // ⚠ 必须同时裁剪轮廓，否则子 View 会溢出圆角边界。
        //   但 outline 在布局前调用时拿不到尺寸（w/h=0），
        //   所以用 addOnLayoutChangeListener 在尺寸确定后刷新。
        card.setClipToOutline(true);
        card.setOutlineProvider(new android.view.ViewOutlineProvider() {
            public void getOutline(View v, android.graphics.Outline o) {
                int w = v.getWidth(), h = v.getHeight();
                if (w <= 0 || h <= 0) {
                    o.setEmpty();
                    return;
                }
                // 半径不能超过短边一半
                float r = Math.min(radius, Math.min(w, h) / 2f);
                o.setRoundRect(0, 0, w, h, r);
            }
        });
        card.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                if (r - l != or - ol || b - t != ob - ot) {
                    v.invalidateOutline();
                }
            }
        });

        // ══════════════════════════════════════════════════════════════
        // ══════════════════════════════════════════════════════════════
        // 同心圆对齐法则（2026-12-08 第三版）
        // ══════════════════════════════════════════════════════════════
        //  用户要求：
        //    · 4x1 → 沿用**第一版（内切几何）**：pad = 65px
        //    · 2x2 → 用**比例法则**（第一版太贴角，要远一点）
        //
        //  ── 4x1（内切几何）────────────────────────────────────────
        //      O2 = O1 + (R−r)/√2 · (1,1)
        //      pad = R + (R−r)×0.7071 − r
        //          = 126 + 38×0.7071 − 88 = 64.9 → 65px
        //
        //  ── 2x2（比例法则）────────────────────────────────────────
        //      圆心距 = R × K，pad = R×K − r
        //      K = 1.55 → 113×1.55 − 88 = 87px
        //
        //  图标 44dp = 176px，r = 88。
        // ══════════════════════════════════════════════════════════════
        final float radiusForPad = wide ? 126f : 113f;
        final float iconR = dp(ctx, 44) / 2f;
        final int concentricPad;
        if (wide) {
            // 4x1：内切几何（第一版）
            concentricPad = Math.round(
                    radiusForPad + (radiusForPad - iconR) * 0.70711f - iconR);
        } else {
            // 2x2：比例法则
            final float K = 1.55f;
            concentricPad = Math.round(radiusForPad * K - iconR);
        }
        int pad = Math.max(dp(ctx, 10), concentricPad);

        if (wide) {
            // 4x1：横排
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(pad, 0, pad, 0);

            row.addView(makeIconView(ctx, slot, WIDE[slot]));

            LinearLayout texts = new LinearLayout(ctx);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = dp(ctx, 22);
            row.addView(texts, tlp);

            TextView name = new TextView(ctx);
            name.setText(tileName(sOrder[slot]));
            // 参考图实测：4x1 主文字字高 34px/1.6=21.9 → 57px @1440 → 14sp
            name.setTextSize(14);
            name.setTextColor(0xFFFFFFFF);
            texts.addView(name);

            TextView status = new TextView(ctx);
            status.setText(statusText(slot));
            status.setTextSize(12);
            status.setTextColor(0xB0FFFFFF);
            texts.addView(status);

            card.addView(row, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            // 2x2：竖排，图标在**左上**，标题/状态在底部
            // 参考图（2026-12-07）：图标不居中，贴左上角，
            //   标题和状态两行贴底，中间大片留白。
            LinearLayout col = new LinearLayout(ctx);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.START);           // ← 水平靠左
            col.setPadding(pad, pad, pad, pad);

            // 顶部图标（靠左）
            // ⚠ 不要在这里硬写尺寸 —— makeIconView 已经设了 40dp，
            //   之前写死 52dp 把它覆盖了，导致图标一直偏大。
            View iv = makeIconView(ctx, slot, false);
            col.addView(iv);

            // 中间留白把标题推到底部
            View spacer = new View(ctx);
            col.addView(spacer, new LinearLayout.LayoutParams(
                    1, 0, 1f));

            TextView name = new TextView(ctx);
            name.setText(tileName(sOrder[slot]));
            name.setTextSize(18);
            name.setTextColor(0xFFFFFFFF);
            col.addView(name);

            TextView status = new TextView(ctx);
            status.setText(statusText(slot) + "  \u2304");
            status.setTextSize(12);
            status.setTextColor(0xB0FFFFFF);
            col.addView(status);

            card.addView(col, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }

        final FrameLayout fcard = card;
        final int fslot = slot;

        // ── 点按：打开/关闭（原生交互）──────────────────────
        card.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final int tid = sOrder[fslot];
                final boolean target = !sEnabled[fslot];
                // ══════════════════════════════════════════════════
                // 真实切换系统状态（2026-12-08 用户：不要摆设）
                // ══════════════════════════════════════════════════
                boolean ok = toggleRealState(ctx, tid, target);
                // 按下反馈
                v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(80)
                        .withEndAction(new Runnable() {
                            public void run() {
                                v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                            }
                        }).start();
                CcGroupExpand.debugMarkStatic("minihub-toggle-t" + tid
                        + "-" + (target ? 1 : 0) + "-" + (ok ? "ok" : "fail"));
                // 200ms 后回读真实状态（系统切换有延迟）
                v.postDelayed(new Runnable() {
                    public void run() {
                        syncRealStates(ctx);
                        refresh();
                        save(ctx);
                    }
                }, 250L);
            }
        });

        // ── 按下放大（用户要求：和 vivo 原生一样「按下立即响应」）────
        //
        // ⚠ 不能用 onLongClick：那要等系统判定 500ms，
        //   用户反馈「要按很久才放大」就是这个原因。
        //   改为 ACTION_DOWN 立即放大，ACTION_UP/CANCEL 回弹。
        //
        // 参数对齐 vivo 的 QSVLiquidSpringAnimationHelper：
        //   按下 1.06 / 120ms Decelerate，回弹 Overshoot
        // ══════════════════════════════════════════════════════════════
        // 按下反馈（2026-12-08 阶段A：消除点击打架）
        // ══════════════════════════════════════════════════════════════
        //  旧实现在 ACTION_UP 时 cancel()+重新 animate()，
        //  和 OnClickListener 的按压判定打架 → 点击没反应。
        //  新实现：只在 ACTION_DOWN 放大；ACTION_UP/CANCEL **只做回弹**，
        //  不 cancel，让 View 的 pressed 状态和 click 正常完成。
        card.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, android.view.MotionEvent e) {
                int a = e.getActionMasked();
                if (a == android.view.MotionEvent.ACTION_DOWN) {
                    v.animate().cancel();
                    v.animate().scaleX(1.05f).scaleY(1.05f)
                            .setDuration(90L)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator())
                            .start();
                    // ⚠ 不 return true —— 让 click 能收到后续 UP
                } else if (a == android.view.MotionEvent.ACTION_UP
                        || a == android.view.MotionEvent.ACTION_CANCEL) {
                    // 只回弹，不 cancel（cancel 会破坏 click 判定）
                    v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(140L)
                            .setInterpolator(new android.view.animation.OvershootInterpolator(1.1f))
                            .start();
                }
                return false;   // 不拦截，click 正常触发
            }
        });
        return card;
    }

    /** 状态文字。 */
    private static String statusText(int slot) {
        return sEnabled[slot] ? "已开启" : "已关闭";
    }

    /**
     * 图标：用自绘矢量绘制（不用 Unicode 字符 —— 字形千奇百怪、无法统一）。
     *
     * 与 CcMiniCluster 一致的绘制思路：几何路径区分，不依赖图片资源。
     */
    private static View makeIconView(Context ctx, int slot, boolean small) {
        // ⚠ 2026-12-08 用户：「感觉现在小了」→ 40dp 放大到 44dp（176px）
        //   两种磁贴统一尺寸，不区分 2x2 / 4x1。
        int size = dp(ctx, 44);
        IconView iv = new IconView(ctx);
        iv.tileId = sOrder[slot];
        iv.isOn = sEnabled[slot];
        // ══════════════════════════════════════════════════════════
        // 图标：优先用 SF Symbols（Apple 官方矢量，已编译进 APK）
        //      没有对应 SF 图标的磁贴再回退到自绘
        // ══════════════════════════════════════════════════════════
        try {
            String sf = tileIconRes(sOrder[slot], sEnabled[slot]);
            if (sf == null) return iv;
            // ⚠ 关键：SystemUI 的 Context 里没有我们的资源，
            //   必须用 createPackageContext 建一个属于模块自己的 Context。
            android.content.Context mctx = null;
            try {
                mctx = ctx.createPackageContext("com.android.originchanger",
                        android.content.Context.CONTEXT_IGNORE_SECURITY
                                | android.content.Context.CONTEXT_INCLUDE_CODE);
            } catch (Throwable ignored) {
            }
            if (mctx == null) {
                CcGroupExpand.debugMarkStatic("res-ctx-null-" + sf);
                return iv;
            }
            // ══════════════════════════════════════════════════════
            // 2026-12-10：改为直接按 tileId 取 R.drawable.*
            // ══════════════════════════════════════════════════════
            //  原来用 getIdentifier(sf, "drawable", PKG) 按名字查，
            //  isShrinkResources=true 时静态分析看不到引用，
            //  ic_bluetooth 就曾被删掉（实测 res-notfound-ic_bluetooth）。
            //  改成 R.drawable 后编译器登记引用，压缩器不会删。
            // ══════════════════════════════════════════════════════
            int resId = tileDrawableId(sOrder[slot], sEnabled[slot]);
            if (resId != 0) {
                android.graphics.drawable.Drawable d =
                        mctx.getResources().getDrawable(resId, mctx.getTheme());
                if (d != null) {
                    // ⚠ 关键：VectorDrawable 可能继承主题 tint（深色主题下被染黑）。
                    //   显式清掉 tint，保证填充色就是 XML 里写的白色。
                    try {
                        if (d instanceof android.graphics.drawable.VectorDrawable) {
                            android.graphics.drawable.VectorDrawable vd =
                                    (android.graphics.drawable.VectorDrawable) d;
                            vd.setTintList(null);
                            if (android.os.Build.VERSION.SDK_INT >= 29) {
                                vd.setTintBlendMode(android.graphics.BlendMode.SRC_IN);
                            }
                        }
                        d.mutate();
                    } catch (Throwable ignored) {
                    }
                    iv.nativeIcon = d;
                    // 诊断：记录拿到的 drawable 类型和 intrinsic 尺寸，
                    // 便于排查「大圆图标为空/被裁切」
                    android.graphics.drawable.Drawable dd = d;
                    CcGroupExpand.debugMarkStatic("res-info-" + sf + "-"
                            + dd.getClass().getSimpleName() + "-"
                            + dd.getIntrinsicWidth() + "x" + dd.getIntrinsicHeight());
                    CcGroupExpand.debugMarkStatic("res-ok-" + sf);
                } else {
                    CcGroupExpand.debugMarkStatic("res-null-" + sf);
                }
            } else {
                CcGroupExpand.debugMarkStatic("res-notfound-" + sf);
            }
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("res-err");
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        iv.setLayoutParams(lp);
        // 诊断：记录实际测量到的图标尺寸
        final int wantSize = size;
        iv.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                CcGroupExpand.debugMarkStatic("icon-" + (r - l) + "x" + (b - t)
                        + "-want" + wantSize);
            }
        });
        return iv;
    }

    /**
     * 磁贴图标圆底的强调色（参考 vivo 原生配色）。
     *   移动数据 0 → 绿   #4CAF50
     *   蓝牙     2 → 蓝   #2196F3
     *   热点     4 → 绿   #4CAF50
     *   WLAN     1 → 灰白 #B0BEC5
     *   其他      → 灰白
     */
    /**
     * 磁贴开启态的圆底颜色。
     *
     * ══════════════════════════════════════════════════════════════
     * 2026-12-08 修复（用户：WLAN 开启了却不是蓝底、颜色跟系统不一致）
     * ══════════════════════════════════════════════════════════════
     *  旧实现有两个错误：
     *   1. `case 5` 标成「热点」，但 tileId=5 实际是**定位服务**，
     *      热点是 4 → 定位被染成绿色。
     *   2. `default` 返回**灰色** 0xFFB0BEC5
     *      → WLAN(1) / 互传(14) / 飞行(0) 开启时全显示灰底。
     *
     *  新配色对齐一级控制中心连接卡：
     *    WiFi / 蓝牙 / 热点 / 互传 → 蓝  #0A84FF
     *    移动数据                   → 绿  #34C759
     *    定位服务                   → 蓝  #0A84FF
     *    飞行模式                   → 橙  #FF9F0A
     * ══════════════════════════════════════════════════════════════
     */
    private static int tileAccent(int tileId) {
        switch (tileId) {
            case 3:   return 0xFF34C759;   // 移动数据 → 绿
            case 0:   return 0xFFFF9F0A;   // 飞行模式 → 橙
            case 1:   // WLAN
            case 2:   // 蓝牙
            case 4:   // 个人热点
            case 5:   // 定位服务
            case 14:  // vivo 互传
                return 0xFF0A84FF;         // 蓝
            default:  return 0xFF0A84FF;
        }
    }

    /** 自绘图标 View。 */
    static final class IconView extends View {
        int tileId;
        boolean isOn;
        /** 原生图标（抓到就优先画它，否则回退自绘）。 */
        android.graphics.drawable.Drawable nativeIcon;

        /**
         * 蓝牙专用：从 SystemUI 资源里取到的系统原生蓝牙图标。
         *
         * 2026-12-10 用户要求「蓝牙回归系统图标，不要动他」。
         * 模块不再自绘蓝牙，改为运行时向 SystemUI 的 Resources 要。
         */
        android.graphics.drawable.Drawable systemIcon;
        boolean systemIconTried;

        /**
         * 从 SystemUI 的资源里找蓝牙图标。
         *
         * 依次尝试若干常见资源名；找到就用 mutate() 拿到独立副本，
         * 避免和 SystemUI 共用同一个实例被它改 tint。
         */
        private android.graphics.drawable.Drawable requestSystemBluetoothIcon() {
            String[] names = {
                    "ic_qs_bluetooth_on", "ic_qs_bluetooth",
                    "ic_bluetooth_on", "ic_bluetooth",
                    "quick_settings_bluetooth", "vivo_ic_qs_bluetooth",
            };
            try {
                android.content.res.Resources res = getResources();
                for (String n : names) {
                    int id = res.getIdentifier(n, "drawable", "com.android.systemui");
                    if (id == 0) {
                        id = res.getIdentifier(n, "drawable",
                                "com.vivo.systemuiplugin");
                    }
                    if (id == 0) continue;
                    android.graphics.drawable.Drawable d = res.getDrawable(id, null);
                    if (d != null) {
                        try {
                            d = d.mutate();
                            d.setTintList(null);
                        } catch (Throwable ignored) {
                        }
                        CcGroupExpand.debugMarkStatic("bt-sys-icon-" + n);
                        return d;
                    }
                }
                CcGroupExpand.debugMarkStatic("bt-sys-icon-none");
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("bt-sys-icon-err");
            }
            return null;
        }
        private final android.graphics.Paint p =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        IconView(Context c) {
            super(c);
            p.setColor(0xFFFFFFFF);
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            p.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            // ══════════════════════════════════════════════════════
            // 蓝牙：用**系统 SystemUI 自己的蓝牙图标**（用户要求）
            // ══════════════════════════════════════════════════════
            //  2026-12-10：用户要求「蓝牙回归系统图标，不要动他」。
            //  模块不再自绘蓝牙（剪掉了手绘路径），改为运行时从
            //  SystemUI 的资源里取那个图标。
            //  requestSystemBluetoothIcon() 见下方。
            if (tileId == 2 && systemIcon == null && !systemIconTried) {
                systemIconTried = true;
                systemIcon = requestSystemBluetoothIcon();
            }
            android.graphics.drawable.Drawable icon = systemIcon != null
                    ? systemIcon : nativeIcon;

            // ══════════════════════════════════════════════════════
            // 优先画**原生图标**（用户要求：图标采用系统原生的）
            // ══════════════════════════════════════════════════════
            if (icon != null) {
                // 圆底（开启时彩色）
                p.setStyle(android.graphics.Paint.Style.FILL);
                p.setColor(isOn ? tileAccent(tileId) : 0x38FFFFFF);
                canvas.drawCircle(w / 2f, h / 2f, w / 2f, p);

                // 原生 drawable 居中。
                // 2026-12-10：0.55 → 0.72。用户反馈「图标太小」。
                //   圆底直径 = w，图标 0.55w 只有半径的一半多一点，
                //   视觉上缩在圆里很空。0.72w 与 iOS 观感一致。
                float sz = w * 0.72f;
                int left = Math.round((w - sz) / 2f);
                int top = Math.round((h - sz) / 2f);
                icon.setBounds(left, top, left + Math.round(sz), top + Math.round(sz));
                int save = canvas.save();
                icon.draw(canvas);
                canvas.restoreToCount(save);
                return;
            }

            float cx = w / 2f, cy = h / 2f;
            float r = Math.min(w, h) / 2f * 0.62f;

            // 圆底：开启时用彩色（参考图：移动数据绿、蓝牙蓝、WLAN 灰白），
            //      关闭时用半透明白。
            p.setStyle(android.graphics.Paint.Style.FILL);
            if (isOn) {
                p.setColor(tileAccent(tileId));
            } else {
                p.setColor(0x38FFFFFF);
            }
            canvas.drawCircle(cx, cy, w / 2f, p);

            p.setColor(0xFFFFFFFF);
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(2f, r * 0.20f));

            android.graphics.Path path = new android.graphics.Path();
            android.graphics.RectF rect = new android.graphics.RectF();

            switch (tileId) {
                case 0: {   // 飞行：三角翼
                    path.reset();
                    path.moveTo(cx, cy - r * 0.85f);
                    path.lineTo(cx + r * 0.20f, cy - r * 0.10f);
                    path.lineTo(cx + r * 0.90f, cy + r * 0.28f);
                    path.lineTo(cx + r * 0.90f, cy + r * 0.52f);
                    path.lineTo(cx + r * 0.20f, cy + r * 0.32f);
                    path.lineTo(cx + r * 0.20f, cy + r * 0.80f);
                    path.lineTo(cx + r * 0.42f, cy + r * 0.95f);
                    path.lineTo(cx + r * 0.42f, cy + r * 1.10f);
                    path.lineTo(cx, cy + r * 0.98f);
                    path.lineTo(cx - r * 0.42f, cy + r * 1.10f);
                    path.lineTo(cx - r * 0.42f, cy + r * 0.95f);
                    path.lineTo(cx - r * 0.20f, cy + r * 0.80f);
                    path.lineTo(cx - r * 0.20f, cy + r * 0.32f);
                    path.lineTo(cx - r * 0.90f, cy + r * 0.52f);
                    path.lineTo(cx - r * 0.90f, cy + r * 0.28f);
                    path.lineTo(cx - r * 0.20f, cy - r * 0.10f);
                    path.close();
                    canvas.drawPath(path, p);
                    break;
                }
                case 1: {   // WLAN：三段弧 + 点
                    float arcCy = cy + r * 0.50f;
                    for (int i = 0; i < 3; i++) {
                        float rr = r * (0.42f + i * 0.30f);
                        rect.set(cx - rr, arcCy - rr, cx + rr, arcCy + rr);
                        canvas.drawArc(rect, 216f, 108f, false, p);
                    }
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    canvas.drawCircle(cx, cy + r * 0.48f, Math.max(1.5f, r * 0.11f), p);
                    break;
                }
                case 2: {   // 蓝牙
                    float a = r * 0.92f;
                    float k = a * 0.55f;
                    path.reset();
                    path.moveTo(cx, cy - a);
                    path.lineTo(cx, cy + a);
                    path.moveTo(cx, cy - a);
                    path.lineTo(cx + k, cy - a * 0.45f);
                    path.lineTo(cx - k, cy + a * 0.45f);
                    path.moveTo(cx, cy + a);
                    path.lineTo(cx + k, cy + a * 0.45f);
                    path.lineTo(cx - k, cy - a * 0.45f);
                    canvas.drawPath(path, p);
                    break;
                }
                case 3: {   // 移动数据：信号柱
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    int bars = 4;
                    float bw = r * 0.16f, sp = r * 0.13f;
                    float totalW = bars * bw + (bars - 1) * sp;
                    float x0 = cx - totalW / 2f;
                    float bottom = cy + r * 0.62f;
                    for (int i = 0; i < bars; i++) {
                        float bh = r * (0.40f + i * 0.20f);
                        float x = x0 + i * (bw + sp);
                        rect.set(x, bottom - bh, x + bw, bottom);
                        canvas.drawRoundRect(rect, bw / 2f, bw / 2f, p);
                    }
                    break;
                }
                case 4: {   // 热点：两层弧
                    float arcCy = cy + r * 0.28f;
                    for (int i = 0; i < 2; i++) {
                        float rr = r * (0.38f + i * 0.32f);
                        rect.set(cx - rr, arcCy - rr, cx + rr, arcCy + rr);
                        canvas.drawArc(rect, 214f, 112f, false, p);
                    }
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    canvas.drawCircle(cx, cy + r * 0.26f, Math.max(1.5f, r * 0.12f), p);
                    break;
                }
                case 5: {   // 定位：水滴
                    path.reset();
                    path.moveTo(cx, cy - r * 0.88f);
                    path.cubicTo(cx + r * 0.80f, cy - r * 0.20f,
                                 cx + r * 0.72f, cy + r * 0.80f, cx, cy + r * 0.88f);
                    path.cubicTo(cx - r * 0.72f, cy + r * 0.80f,
                                 cx - r * 0.80f, cy - r * 0.20f, cx, cy - r * 0.88f);
                    path.close();
                    canvas.drawPath(path, p);
                    break;
                }
                case 6: {   // 振动：两道竖线 + 两侧弧形
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    rect.set(cx - r * 0.18f, cy - r * 0.70f, cx + r * 0.18f, cy + r * 0.70f);
                    canvas.drawRoundRect(rect, r * 0.18f, r * 0.18f, p);
                    p.setStyle(android.graphics.Paint.Style.STROKE);
                    for (int i = 0; i < 2; i++) {
                        float off = r * (0.52f + i * 0.38f);
                        rect.set(cx - off, cy - r * 0.55f, cx - off + r * 0.30f, cy + r * 0.55f);
                        canvas.drawRoundRect(rect, r * 0.15f, r * 0.15f, p);
                        rect.set(cx + off - r * 0.30f, cy - r * 0.55f, cx + off, cy + r * 0.55f);
                        canvas.drawRoundRect(rect, r * 0.15f, r * 0.15f, p);
                    }
                    break;
                }
                default: {  // 通用圆点
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    canvas.drawCircle(cx, cy, r * 0.30f, p);
                    break;
                }
            }
        }
    }

    /** 各磁贴的符号。 */
    private static String iconGlyph(int tileId) {
        switch (tileId) {
            case 0: return "\u2708";   // 飞行
            case 1: return "\u1F6DC";  // wifi
            case 2: return "\u2702";   // 蓝牙（近似）
            case 3: return "\u21C5";   // 移动数据
            case 4: return "\u221E";   // 热点
            case 5: return "\u25C6";   // 定位
            case 6: return "\u25CE";   // 振动
            case 7: return "\u266A";   // 静音
            case 8: return "\u263E";   // 睡眠
            case 9: return "\u26A0";   // 免打扰
            case 10: return "\u2600";  // 手电筒
            case 11: return "\u25CF";
            default: return "\u25CB";
        }
    }

    /** 造一个圆形图标（不同磁贴不同颜色）。 */
    private static View makeIcon(Context ctx, int slot, int sizeDp) {
        int size = dp(ctx, sizeDp);
        View icon = new View(ctx);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(iconColor(sOrder[slot]));
        icon.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        icon.setLayoutParams(lp);
        return icon;
    }

    /** 各磁贴的图标颜色（参考一级菜单）。 */
    private static int iconColor(int tileId) {
        switch (tileId) {
            case 0: return 0xFFF5A623;   // 飞行
            case 1: return 0xFF0A84FF;   // wifi
            case 2: return 0xFF0A84FF;   // 蓝牙
            case 3: return 0xFF30D158;   // 移动数据
            case 4: return 0xFF30D158;   // 热点
            case 5: return 0xFF0A84FF;   // 定位
            case 6: return 0xFFFF9F0A;   // 振动
            case 7: return 0xFFFF453A;   // 静音
            case 8: return 0xFF5E5CE6;   // 睡眠
            case 9: return 0xFFBF5AF2;   // 免打扰
            case 10: return 0xFFFFD60A;  // 手电筒
            case 11: return 0xFFFF453A;  // 录屏
            default: return 0xFF64D2FF;
        }
    }

    // ══════════════════════════════════════════════════════════════
    // 前 3 / 后 4 映射（用户要求，2026-12-07）
    // ══════════════════════════════════════════════════════════════
    //   位置 1~3  → 一级菜单「连接中心」里的大圆显示
    //   位置 4~7  → 连接中心右下角的四个小圆显示
    //
    // 一级菜单的四个大圆对应连接组里的 4 个格子（WiFi/蓝牙/移动数据/，
    // 右下角那格画 4 个小圆）。
    // ══════════════════════════════════════════════════════════════

    /** 一级菜单大圆显示哪几个位置（前 3 个）。 */
    private static final int[] BIG_SLOTS = {0, 1, 2};

    /** 右下角四个小圆显示哪几个位置（后 4 个）。 */
    private static final int[] MINI_SLOTS = {3, 4, 5, 6};

    /** 取某个大圆位置对应的磁贴 id（-1 表示该位置空）。 */
    static int bigTileId(int idx) {
        if (idx < 0 || idx >= BIG_SLOTS.length) return -1;
        if (sOrder == null) return -1;
        return sOrder[BIG_SLOTS[idx]];
    }

    /** 取某个小圆位置对应的磁贴 id。 */
    static int miniTileId(int idx) {
        if (idx < 0 || idx >= MINI_SLOTS.length) return -1;
        if (sOrder == null) return -1;
        return sOrder[MINI_SLOTS[idx]];
    }

    /** 大圆的名字（给 CcMiniCluster 用）。 */
    static String bigName(int idx) {
        int id = bigTileId(idx);
        return id < 0 ? "" : tileName(id);
    }

    /** 小圆的名字。 */
    static String miniName(int idx) {
        int id = miniTileId(idx);
        return id < 0 ? "" : tileName(id);
    }

    /** 大圆的开关状态。 */
    static boolean bigEnabled(int idx) {
        if (idx < 0 || idx >= BIG_SLOTS.length) return false;
        return sEnabled != null && sEnabled[BIG_SLOTS[idx]];
    }

    /** 小圆的开关状态。 */
    static boolean miniEnabled(int idx) {
        if (idx < 0 || idx >= MINI_SLOTS.length) return false;
        return sEnabled != null && sEnabled[MINI_SLOTS[idx]];
    }

    private static boolean sGlassOkMarked;

    private static void markGlassOk() {
        if (sGlassOkMarked) return;
        sGlassOkMarked = true;
        CcGroupExpand.debugMarkStatic("glass-ok");
    }

    /**
     * 造一个 vivo 液态玻璃容器，并显式初始化材质。
     *
     * 反射 API（/sdcard/glass_api.txt，2026-12-07）：
     *   VivoEffectLinearLayout(Context, AttributeSet)
     *   init() / applyGlass() / setCustomRadius(F,F) / setEffectBackgroundColor(int)
     */
    private static View makeGlassContainer(Context ctx, boolean wide) {
        try {
            ClassLoader cl = CcGroupExpand.pluginClassLoaderForHub();
            if (cl == null) return null;
            Class<?> c = Class.forName(
                    "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectLinearLayout",
                    false, cl);
            View v = (View) c.getConstructor(Context.class, android.util.AttributeSet.class)
                    .newInstance(ctx, null);

            // ⚠ 关键：设置材质父视图（HwlayParentView）。
            //   vivo 的玻璃需要知道"我是画在谁上面"才能取到背景数据。
            //   不设的话 applyGlass 会静默返回、画成透明（实测）。
            try {
                View qsRoot = sQsRootForHub;
                if (qsRoot != null) {
                    c.getMethod("setHwlayParentView", View.class).invoke(v, qsRoot);
                    CcGroupExpand.debugMarkStatic("glass-hwlay-set");
                }
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("glass-hwlay-fail-"
                        + t.getClass().getSimpleName());
            }

            // 初始化材质引擎（必须先 init 再 applyGlass）
            // ⚠ 每步单独记标记，才能定位到底哪一步失败
            try {
                c.getMethod("init").invoke(v);
                CcGroupExpand.debugMarkStatic("glass-init-ok");
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("glass-init-fail-"
                        + t.getClass().getSimpleName());
            }
            try {
                c.getMethod("applyGlass").invoke(v);
                CcGroupExpand.debugMarkStatic("glass-apply-ok");
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("glass-apply-fail-"
                        + t.getClass().getSimpleName());
            }
            // 圆角：
            //   4x1 → 胶囊（高度的一半，让两端成半圆）
            //   2x2 → iOS 大圆角（38dp）
            try {
                float r = wide ? 100f : 110f;
                c.getMethod("setCustomRadius", float.class, float.class).invoke(v, r, r);
                CcGroupExpand.debugMarkStatic("radius-ok-" + (int) r);
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("radius-fail-"
                        + (t.getCause() != null ? t.getCause().getClass().getSimpleName()
                                                : t.getClass().getSimpleName()));
            }
            // 轻微底色，保证白色文字可读
            try {
                c.getMethod("setEffectBackgroundColor", int.class)
                        .invoke(v, sEnabled != null ? 0x33FFFFFF : 0x33FFFFFF);
            } catch (Throwable ignored) {
            }
            markGlassOk();
            return v;
        } catch (Throwable t) {
            markGlassFail(t);
            return null;
        }
    }

    private static boolean sGlassFailMarked;

    private static void markGlassFail(Throwable t) {
        if (sGlassFailMarked) return;
        sGlassFailMarked = true;
        CcGroupExpand.debugMarkStatic("glass-fail-" + t.getClass().getSimpleName());
        CcGroupExpand.writeFileStatic("/sdcard/glass_err.txt", String.valueOf(t));
    }

    // ── 一级内容隐藏 / 恢复 ────────────────────────────────────
    /** 进入二级页面时被隐藏的 QS 内容层。 */
    private static final java.util.List<View> sFaded = new java.util.ArrayList<>();
    private static View sQsContentRoot;

    /** 由 CcGroupExpand 在挂长按时设置。 */
    private static View sQsRootForHub;

    static void setQsRoot(View root) {
        sQsRootForHub = root;
    }

    /**
     * 把控制中心**所有内容**隐藏起来 —— 状态栏图标、隐私提示、
     * 设置/编辑按钮、磁贴全部隐藏，只留背景虚化。
     *
     * ══════════════════════════════════════════════════════════════
     * 实测定位（/sdcard/mm.xml，2026-12-07）
     * ══════════════════════════════════════════════════════════════
     *   qs_footer_actions_container            [152,88]    设置/编辑按钮
     *   first_line_qs_status_icon              [152,306]   状态栏图标行
     *   vivo_split_qs_status_icons_container   [152,168]   以上全部 + 磁贴
     *   rv_container                           [0,0]       磁贴区
     *
     * 光隐藏 rv_container 不够（用户实测：状态栏、隐私、按钮还在），
     * 必须把这些层一起隐藏。
     * ══════════════════════════════════════════════════════════════
     */
    private static void hideQsContentForDetail(Context ctx) {
        try {
            if (sQsContentRoot != null) return;
            View qs = sQsRootForHub;
            if (qs == null) {
                CcGroupExpand.debugMarkStatic("hide-no-qsroot");
                return;
            }
            sQsContentRoot = qs;
            sFaded.clear();

            // 隐藏一级内容层 —— **状态栏保留**（用户要求）。
            //
            // ⚠ 不能隐藏 vivo_split_qs_status_icons_container：
            //   它的子节点包含 first_line_qs_status_icon（状态栏图标行），
            //   藏了它状态栏就没了。
            //   只藏磁贴区和设置/编辑按钮。
            String[] names = {
                    "rv_container",                          // 磁贴区
                    "qs_footer_actions_container"            // 设置/编辑按钮
            };
            StringBuilder log = new StringBuilder();
            for (String n : names) {
                View v = findByIdNameStatic(qs, n, 0);
                if (v == null) {
                    log.append(n).append("=MISS ");
                    continue;
                }
                if (!sFaded.contains(v)) {
                    sFaded.add(v);
                }
                v.setAlpha(0f);
                v.setVisibility(View.INVISIBLE);
                log.append(n).append("=OK ");
            }
            // 隐私提示单独找（可能没有 id）
            hidePrivacyNotice(qs, log);

            CcGroupExpand.writeFileStatic("/sdcard/hide_what.txt", log.toString());
            CcGroupExpand.debugMarkStatic("hide-qs-content-" + sFaded.size());
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("hide-fail");
        }
    }

    /** 隐藏隐私提示（按 content-desc 或类名定位）。 */
    private static void hidePrivacyNotice(View v, StringBuilder log) {
        try {
            java.util.List<View> found = new java.util.ArrayList<>();
            collectPrivacy(v, found, 0);
            for (View pv : found) {
                if (!sFaded.contains(pv)) sFaded.add(pv);
                pv.setAlpha(0f);
                pv.setVisibility(View.INVISIBLE);
            }
            log.append("privacy=").append(found.size());
        } catch (Throwable ignored) {
        }
    }

    private static void collectPrivacy(View v, java.util.List<View> out, int depth) {
        if (v == null || depth > 40) return;
        String cn = v.getClass().getSimpleName();
        if (cn.contains("VivoFrontServiceLayout") || cn.contains("PrivacyChip")
                || cn.contains("privacy_chip")) {
            out.add(v);
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectPrivacy(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    /**
     * 恢复被隐藏的一级内容。
     *
     * ⚠ 不能只依赖 sFaded 里存的 View 引用 ——
     *   vivo 会重建 QS 的视图树，旧引用可能已 detach（实测：退出后没恢复）。
     *   改为：遍历整棵树，把所有 alpha<1 或 INVISIBLE 的 rv_container 恢复。
     */
    static void restoreQsContent() {
        try {
            // ① 先恢复保存的引用（如果还 attached）
            for (View v : sFaded) {
                if (v != null) {
                    v.setVisibility(View.VISIBLE);
                    v.setAlpha(1f);
                }
            }
            sFaded.clear();

            // ② 再从根节点重新查找，强制恢复
            View qs = sQsRootForHub;
            if (qs != null) {
                View content = findByIdNameStatic(qs, "rv_container", 0);
                if (content != null) {
                    content.setVisibility(View.VISIBLE);
                    content.setAlpha(1f);
                }
                // 兜底：递归把隐藏掉的子层恢复
                forceRestore(qs, 0);
            }
            sQsContentRoot = null;
            CcGroupExpand.debugMarkStatic("restored");
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("restore-fail");
        }
    }

    /** 递归恢复被我们改过的可见性（只处理 rv 系容器）。 */
    private static void forceRestore(View v, int depth) {
        if (v == null || depth > 40) return;
        if (v.getId() != View.NO_ID) {
            try {
                String n = v.getResources().getResourceName(v.getId());
                if (n != null && (n.endsWith("/rv_container")
                        || n.endsWith("/rv_first_container")
                        || n.endsWith("/vivo_super_qs_container"))) {
                    v.setVisibility(View.VISIBLE);
                    v.setAlpha(1f);
                }
            } catch (Throwable ignored) {
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                forceRestore(g.getChildAt(i), depth + 1);
            }
        }
    }

    /** 简版 findViewById（按资源名匹配）。 */
    private static View findByIdNameStatic(View v, String idName, int depth) {
        if (v == null || depth > 40) return null;
        try {
            int id = v.getId();
            if (id != View.NO_ID) {
                String n = v.getResources().getResourceName(id);
                if (n != null) {
                    int s = n.indexOf('/');
                    if (s >= 0 && idName.equals(n.substring(s + 1))) return v;
                }
            }
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByIdNameStatic(g.getChildAt(i), idName, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 尝试注入（供原生 Dialog 路径用）。 */
    static boolean tryInject(Object dlg, Context ctx) {
        return false;
    }

    private static void applyCardStyle(Context ctx, FrameLayout card, int slot) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(sEnabled[slot] ? 0x33FFFFFF : 0x1AFFFFFF);
        bg.setCornerRadius(dp(ctx, 26));
        card.setBackground(bg);
    }

    /**
     * 长按后显示「移动到第几位」的选择面板。
     *
     * ⚠ 不能用 android.app.Dialog：SystemUI 进程没有 Activity 上下文，
     *   实测 new Dialog(ctx) 会失败（标记 minihub-dialog-fail）。
     *   改为在二级页面内部叠一层浮层，用同一套 View 体系实现。
     */
    /** 重绘当前页面（顺序变了之后）。 */
    private static void refresh() {
        try {
            if (sSheet == null) return;
            ViewGroup root = (ViewGroup) sSheet;
            if (root.getChildCount() >= 2 && root.getChildAt(1)
                    instanceof android.widget.ScrollView) {
                android.widget.ScrollView sv = (android.widget.ScrollView) root.getChildAt(1);
                View inner = sv.getChildAt(0);
                if (inner instanceof LinearLayout) {
                    LinearLayout body = (LinearLayout) inner;
                    body.removeAllViews();
                    if (sSheet != null && sSheet.getContext() != null) {
                        buildSlots(sSheet.getContext(), body);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ══════════════════════════════════════════════════════════════
    // 真实系统状态读取（2026-12-08）
    // ══════════════════════════════════════════════════════════════
    //  用户要求：「接入真实系统状态，而不是摆设」。
    //  每条状态都用系统 API / Settings 读，不用本地布尔值。
    // ══════════════════════════════════════════════════════════════

    /** 读真实状态；读不到保持原值。 */
    static boolean readRealState(Context ctx, int tileId) {
        try {
            switch (tileId) {
                case 0: return isAirplaneOn(ctx);
                case 1: return isWifiOn(ctx);
                case 2: return isBluetoothOn(ctx);
                case 3: return isMobileDataOn(ctx);
                case 4: return isHotspotOn(ctx);
                case 5: return isLocationOn(ctx);
                // ⚠⚠ 2026-12-08 紧急禁用：读互传状态会触发 binder/transact，
                //   导致整机软重启。直接返回 false，彻底不碰互传。
                case 14: return false;
                default: return false;
            }
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isWifiOn(Context ctx) {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            return wm != null && wm.isWifiEnabled();
        } catch (Throwable t) {
            return intSetting(ctx, "global", "wifi_on", 0) == 1;
        }
    }

    private static boolean isBluetoothOn(Context ctx) {
        return intSetting(ctx, "global", "bluetooth_on", 0) == 1;
    }

    private static boolean isMobileDataOn(Context ctx) {
        return intSetting(ctx, "global", "mobile_data", 0) == 1;
    }

    private static boolean isAirplaneOn(Context ctx) {
        return intSetting(ctx, "global", "airplane_mode_on", 0) == 1;
    }

    private static boolean isLocationOn(Context ctx) {
        try {
            android.location.LocationManager lm = (android.location.LocationManager)
                    ctx.getApplicationContext().getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return false;
            return lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
                    || lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER);
        } catch (Throwable t) {
            return intSetting(ctx, "secure", "location_mode", 0) != 0;
        }
    }

    private static boolean isHotspotOn(Context ctx) {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                java.lang.reflect.Method m = wm.getClass().getMethod("isWifiApEnabled");
                Object r = m.invoke(wm);
                if (r instanceof Boolean) return (Boolean) r;
            }
        } catch (Throwable ignored) {
        }
        return intSetting(ctx, "global", "soft_ap_enabled", 0) == 1;
    }

    /** 直接读 Settings（避开 SystemUI 权限差异，用 ContentResolver）。 */
    private static int intSetting(Context ctx, String ns, String key, int def) {
        try {
            android.content.ContentResolver cr = ctx.getContentResolver();
            android.net.Uri uri = "secure".equals(ns)
                    ? android.provider.Settings.Secure.getUriFor(key)
                    : ("system".equals(ns)
                        ? android.provider.Settings.System.getUriFor(key)
                        : android.provider.Settings.Global.getUriFor(key));
            android.database.Cursor c = cr.query(uri, new String[]{"value"}, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        String v = c.getString(0);
                        if (v != null) return Integer.parseInt(v.trim());
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    /**
     * 把所有磁贴状态同步成系统真实状态。
     * 打开二级菜单前调用。
     */
    static void syncRealStates(Context ctx) {
        if (sOrder == null || sEnabled == null) return;
        int changed = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < SLOT_COUNT; i++) {
            int tid = sOrder[i];
            if (tid < 0 || tid >= TILE_IDS.length) continue;
            boolean real = readRealState(ctx, tid);
            if (sEnabled[i] != real) {
                sEnabled[i] = real;
                changed++;
            }
            sb.append(tid).append('=').append(real ? 1 : 0).append(' ');
        }
        CcGroupExpand.debugMarkStatic("real-sync-chg" + changed + "-" + sb.toString().trim());
    }

    /**
     * 真实切换系统开关（2026-12-08）。
     * 返回 true 表示调用成功（不代表状态已立即生效，系统有延迟）。
     */
    static boolean toggleRealState(Context ctx, int tileId, boolean on) {
        try {
            switch (tileId) {
                case 0: return setAirplane(ctx, on);
                case 1: return setWifi(ctx, on);
                case 2: return setBluetooth(ctx, on);
                case 3: return setMobileData(ctx, on);
                case 4: return setHotspot(ctx, on);
                case 5: return setLocation(ctx, on);
                // ⚠⚠ 2026-12-08 紧急禁用：切换互传导致软重启。
                case 14: return false;
                default: return false;
            }
        } catch (Throwable t) {
            return false;
        }
    }

    // ══════════════════════════════════════════════════════════════
    // vivo 互传（tileId=14）— 真实控制（2026-12-08）
    // ══════════════════════════════════════════════════════════════
    //  dexdump 实证（SystemUIPlugin classes.dex）：
    //    VivoShareControllerImpl.handleBindServices():
    //      Intent("com.vivo.share.action.VIVO_SHARE_SERVICE")
    //        .setPackage("com.vivo.share")
    //      ctx.bindServiceAsUser(i, conn, BIND_AUTO_CREATE, UserHandle.CURRENT)
    //
    //    IVivoShareBasicService（com.vivo/share/service/）：
    //      getVivoShareState() : I   // 200 = 开
    //      openVivoShare(int)
    //      closeVivoShare()
    //      isVivoShareAvailable() : Z
    // ══════════════════════════════════════════════════════════════

    private static final String VIVO_SHARE_ACTION =
            "com.vivo.share.action.VIVO_SHARE_SERVICE";
    private static final String VIVO_SHARE_PKG = "com.vivo.share";

    /** 同步拿到 IVivoShareBasicService（短超时）。 */
    // ══════════════════════════════════════════════════════════════
    // 互传服务缓存（2026-12-08 修复卡顿）
    // ══════════════════════════════════════════════════════════════
    //  ⚠⚠ 上一版每次 isVivoShareOn 都 bindService + await(2s)，
    //     打开二级菜单时 syncRealStates 遍历 7 个磁贴 → 阻塞 UI 最多 2 秒，
    //     用户反馈「呼出二级菜单特别卡」。
    //  ⚠ 修法：
    //     1. 服务实例缓存，只 bind 一次
    //     2. 超时 2s → 250ms
    //     3. 绑定失败后 5 秒内不再重试（避免每次打开都卡）
    // ══════════════════════════════════════════════════════════════
    private static Object sVivoShareSvc;
    private static android.os.IBinder sVivoShareBinder;
    private static long sVsLastTry;

    /** 同步获取原始 IBinder（点击时用，缓存优先）。 */
    private static android.os.IBinder obtainVivoShareBinder(Context ctx) {
        if (sVivoShareBinder != null) return sVivoShareBinder;
        obtainVivoShareService(ctx);   // 它内部会设置 sVivoShareBinder
        return sVivoShareBinder;
    }

    private static Object obtainVivoShareService(Context ctx) {
        // 1) 命中缓存，直接返回（零阻塞）
        if (sVivoShareBinder != null) return sVivoShareBinder;
        long now = System.currentTimeMillis();
        // 2) 上次失败后 5 秒内不再重试
        if (now - sVsLastTry < 5000L) return null;
        sVsLastTry = now;

        try {
            final java.util.concurrent.CountDownLatch latch =
                    new java.util.concurrent.CountDownLatch(1);
            android.content.ServiceConnection conn =
                    new android.content.ServiceConnection() {
                        public void onServiceConnected(android.content.ComponentName n,
                                                       android.os.IBinder b) {
                            sVivoShareBinder = b;            // 直接缓存原始 Binder
                            latch.countDown();
                        }
                        public void onServiceDisconnected(android.content.ComponentName n) {
                            sVivoShareBinder = null;         // 失效，下次重绑
                            latch.countDown();
                        }
                    };
            android.content.Intent i = new android.content.Intent(VIVO_SHARE_ACTION);
            i.setPackage(VIVO_SHARE_PKG);
            boolean bound = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);
            if (!bound) {
                CcGroupExpand.debugMarkStatic("vs-bind-fail");
                return null;
            }
            // ⚠ 250ms 短超时，不再卡 UI
            boolean got = latch.await(250, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!got) {
                CcGroupExpand.debugMarkStatic("vs-bind-timeout");
            }
            return sVivoShareBinder;
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("vs-obtain-err-"
                    + t.getClass().getSimpleName());
            return null;
        }
    }

    // ══════════════════════════════════════════════════════════════
    // 用 Binder.transact() 直调（2026-12-08）
    // ══════════════════════════════════════════════════════════════
    //  dexdump 实测事务码：
    //    1 isVivoShareAvailable / 2 getVivoShareState /
    //    3 openVivoShare(int) / 4 closeVivoShare
    //  ⚠ 不用反射 AIDL 接口：插件 CL 和 VivoShare.apk 的 CL
    //    不是同一个类，Binder 会抛
    //    `SecurityException: Binder invocation to an incorrect interface`。
    //    transact() 绕开类型检查，直接走 Binder 协议。
    // ══════════════════════════════════════════════════════════════
    private static final int TX_VS_GET_STATE = 2;
    private static final int TX_VS_OPEN = 3;
    private static final int TX_VS_CLOSE = 4;

    /** 从 AIDL proxy 拿到 mRemote（Binder）。 */
    private static Object callVs(Object svc, String method, Object... args) {
        android.os.IBinder b = null;
        if (svc instanceof android.os.IBinder) {
            b = (android.os.IBinder) svc;
        } else {
            try {
                java.lang.reflect.Field f = svc.getClass().getField("mRemote");
                f.setAccessible(true);
                b = (android.os.IBinder) f.get(svc);
            } catch (Throwable ignored) {
            }
        }
        if (b == null) {
            CcGroupExpand.debugMarkStatic("vs-nobinder");
            return null;
        }
        int code;
        if ("getVivoShareState".equals(method)) code = TX_VS_GET_STATE;
        else if ("openVivoShare".equals(method)) code = TX_VS_OPEN;
        else if ("closeVivoShare".equals(method)) code = TX_VS_CLOSE;
        else return null;
        try {
            android.os.Parcel data = android.os.Parcel.obtain();
            android.os.Parcel reply = android.os.Parcel.obtain();
            try {
                data.writeInterfaceToken("com.vivo.share.service.IVivoShareBasicService");
                if (code == TX_VS_OPEN) {
                    data.writeInt(args.length > 0 ? ((Integer) args[0]) : 0);
                }
                b.transact(code, data, reply, 0);
                reply.enforceInterface("com.vivo.share.service.IVivoShareBasicService");
                if (code == TX_VS_GET_STATE) {
                    return reply.readInt();
                }
                return Boolean.TRUE;
            } finally {
                data.recycle();
                reply.recycle();
            }
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("vs-tx-" + method + "-err-"
                    + t.getClass().getSimpleName());
            return null;
        }
    }

    static boolean isVivoShareOn(Context ctx) {
        // ⚠ 互传 hook 已禁用（会导致软重启），不再读取
        // 兜底：binder（BINDER 权限通常也失败，仅诊断用）
        try {
            if (sVivoShareBinder == null) {
                prewarmVivoShare(ctx);
                return false;
            }
            Object r = callVs(sVivoShareBinder, "getVivoShareState");
            return r instanceof Integer && (Integer) r == 200;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 后台预热互传服务（不阻塞 UI）。 */
    private static void prewarmVivoShare(Context ctx) {
        long now = System.currentTimeMillis();
        if (now - sVsLastTry < 5000L) return;
        sVsLastTry = now;
        // ⚠ getApplicationContext() 在部分 Context（如 overlays）返回 null
        final Context c = (ctx.getApplicationContext() != null)
                ? ctx.getApplicationContext() : ctx;
        new Thread(new Runnable() {
            public void run() {
                try {
                    // ⚠ 直接缓存原始 IBinder！
                    //   之前用插件 CL 的 asInterface 包一层，
                    //   得到的是错误接口类型的 proxy → SecurityException。
                    final java.util.concurrent.CountDownLatch latch =
                            new java.util.concurrent.CountDownLatch(1);
                    android.content.ServiceConnection conn =
                            new android.content.ServiceConnection() {
                                public void onServiceConnected(android.content.ComponentName n,
                                                               android.os.IBinder b) {
                                    sVivoShareBinder = b;   // 原始 Binder
                                    latch.countDown();
                                }
                                public void onServiceDisconnected(android.content.ComponentName n) {
                                    sVivoShareBinder = null;
                                    latch.countDown();
                                }
                            };
                    android.content.Intent i = new android.content.Intent(VIVO_SHARE_ACTION);
                    i.setPackage(VIVO_SHARE_PKG);
                    boolean bound = c.bindService(i, conn, Context.BIND_AUTO_CREATE);
                    CcGroupExpand.debugMarkStatic("vs-prewarm-bind-" + bound);
                    if (bound) latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
                    CcGroupExpand.debugMarkStatic("vs-prewarm-"
                            + (sVivoShareSvc != null ? "ok" : "fail"));
                } catch (Throwable t) {
                    CcGroupExpand.debugMarkStatic("vs-prewarm-err-"
                            + t.getClass().getSimpleName());
                }
            }
        }, "bh-vs-prewarm").start();
    }

    static boolean setVivoShare(Context ctx, boolean on) {
        // ⚠⚠ 2026-12-08 紧急：hook 系统 controller 会导致软重启，已禁用。
        //   互传恢复成「切换无效」的安全状态（不崩溃）。
        CcGroupExpand.debugMarkStatic("vs-toggle-disabled");
        return false;
    }

    /**
     * 开关 WiFi。
     *
     * ══════════════════════════════════════════════════════════════
     * 2026-12-08 修复（用户：「点击了也没有反应」）
     * ══════════════════════════════════════════════════════════════
     *  原来只调 WifiManager.setWifiEnabled()，标记实证
     *  `toggle-t1-0-fail` —— Android 10+ 起该 API 对非系统签名 caller
     *  一律返回 false（即使 SystemUI 是 system uid 也不行，
     *  因为需要 CHANGE_WIFI_STATE + 平台签名）。
     *
     *  改为**三级回退**：
     *   1. shell 命令 `svc wifi enable|disable`
     *      （SystemUI 有 root，可直接 Runtime.exec）
     *   2. 反射 WifiManager.setWifiEnabled
     *   3. 直接写 settings（最后兜底，不保证生效）
     * ══════════════════════════════════════════════════════════════
     */
    private static boolean setWifi(Context ctx, boolean on) {
        // 1) shell（root 下最可靠）
        if (runAsRoot((on ? "svc wifi enable" : "svc wifi disable"))) {
            CcGroupExpand.debugMarkStatic("wifi-shell-ok-" + (on ? 1 : 0));
            return true;
        }
        // 2) 反射
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                java.lang.reflect.Method m = wm.getClass()
                        .getMethod("setWifiEnabled", boolean.class);
                m.setAccessible(true);
                Object r = m.invoke(wm, on);
                if (r instanceof Boolean && (Boolean) r) {
                    CcGroupExpand.debugMarkStatic("wifi-reflect-ok");
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        // 3) settings 兜底
        try {
            android.provider.Settings.Global.putInt(ctx.getContentResolver(), "wifi_on", on ? 1 : 0);
            CcGroupExpand.debugMarkStatic("wifi-settings-fallback");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 以 root 执行 shell 命令（SystemUI 跑在 system uid，ksu 给了 root）。
     * 返回 true 表示命令执行且退出码为 0。
     */
    static boolean runAsRoot(String cmd) {
        try {
            java.lang.Process p = Runtime.getRuntime().exec(
                    new String[]{"sh", "-c", "su -c " + quote(cmd)});
            int code = p.waitFor();
            return code == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static boolean setBluetooth(Context ctx, boolean on) {
        // BluetoothAdapter.enable() 在 Android 13+ 对非系统 app 返回 false
        // → 走 root shell 最可靠
        if (runAsRoot(on ? "svc bluetooth enable" : "svc bluetooth disable")) {
            CcGroupExpand.debugMarkStatic("bt-shell-ok-" + (on ? 1 : 0));
            return true;
        }
        try {
            android.bluetooth.BluetoothAdapter ba =
                    android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (ba == null) return false;
            boolean ok = on ? ba.enable() : ba.disable();
            CcGroupExpand.debugMarkStatic("bt-reflect-" + (ok ? "ok" : "fail"));
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean setAirplane(Context ctx, boolean on) {
        if (runAsRoot("cmd connectivity airplane-mode " + (on ? "enable" : "disable"))) {
            CcGroupExpand.debugMarkStatic("air-shell-ok-" + (on ? 1 : 0));
            return true;
        }
        try {
            android.provider.Settings.Global.putInt(ctx.getContentResolver(),
                    android.provider.Settings.Global.AIRPLANE_MODE_ON, on ? 1 : 0);
            android.content.Intent i = new android.content.Intent(
                    android.content.Intent.ACTION_AIRPLANE_MODE_CHANGED);
            i.putExtra("state", on);
            ctx.sendBroadcast(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean setMobileData(Context ctx, boolean on) {
        if (runAsRoot(on ? "svc data enable" : "svc data disable")) {
            CcGroupExpand.debugMarkStatic("data-shell-ok-" + (on ? 1 : 0));
            return true;
        }
        try {
            android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager)
                    ctx.getApplicationContext().getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null) {
                java.lang.reflect.Method m = tm.getClass()
                        .getMethod("setDataEnabled", boolean.class);
                m.invoke(tm, on);
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            android.provider.Settings.Global.putInt(ctx.getContentResolver(),
                    "mobile_data", on ? 1 : 0);
            return true;
        } catch (Throwable t2) {
            return false;
        }
    }

    /**
     * 开关个人热点。
     *
     * ══════════════════════════════════════════════════════════════
     * 2026-12-08 修复（用户：「个人热点也同理」，要真的能切）
     * ══════════════════════════════════════════════════════════════
     *  原实现 `cmd wifi start-softap` **没带参数**，实测该命令要求：
     *    start-softap <ssid> (open|wpa2|wpa3|...) <passphrase>
     *  所以必然失败 → 标记 `toggle-t4-1-fail`。
     *
     *  修法（三级回退）：
     *   1. 读系统已保存的软 AP 配置（SSID/密码），用完整命令启动；
     *      关闭用 `cmd wifi stop-softap`。
     *   2. 反射 WifiManager.setWifiApEnabled(config, boolean)
     *   3. 直接调 WifiManager 的 hidden API
     * ══════════════════════════════════════════════════════════════
     */
    private static boolean setHotspot(Context ctx, boolean on) {
        if (!on) {
            // 关闭：命令不需要参数
            if (runAsRoot("cmd wifi stop-softap")) {
                CcGroupExpand.debugMarkStatic("ap-stop-ok");
                return true;
            }
        } else {
            // 开启：先读系统保存的热点配置
            String ssid = readSetting(ctx, "global", "soft_ap_ssid", null);
            String pass = readSetting(ctx, "global", "soft_ap_password", null);
            if (ssid == null || ssid.isEmpty()) ssid = "AndroidAP";
            if (pass == null || pass.length() < 8) pass = "12345678";
            // 用 wpa2 + 完整参数启动
            String cmd = "cmd wifi start-softap " + shellQuote(ssid)
                    + " wpa2 " + shellQuote(pass);
            if (runAsRoot(cmd)) {
                CcGroupExpand.debugMarkStatic("ap-start-ok");
                return true;
            }
            CcGroupExpand.debugMarkStatic("ap-start-fail");
        }
        // 回退：反射 setWifiApEnabled
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return false;
            java.lang.reflect.Method m = wm.getClass().getMethod(
                    "setWifiApEnabled", android.net.wifi.WifiConfiguration.class, boolean.class);
            Object r = m.invoke(wm, null, on);
            boolean ok = (r instanceof Boolean) && (Boolean) r;
            CcGroupExpand.debugMarkStatic("ap-reflect-" + (ok ? "ok" : "fail"));
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 读 Settings 字符串（支持 global/secure/system）。 */
    private static String readSetting(Context ctx, String ns, String key, String def) {
        try {
            android.content.ContentResolver cr = ctx.getContentResolver();
            android.net.Uri uri = "secure".equals(ns)
                    ? android.provider.Settings.Secure.getUriFor(key)
                    : ("system".equals(ns)
                        ? android.provider.Settings.System.getUriFor(key)
                        : android.provider.Settings.Global.getUriFor(key));
            android.database.Cursor c = cr.query(uri, new String[]{"value"}, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) return c.getString(0);
                } finally {
                    c.close();
                }
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static boolean setLocation(Context ctx, boolean on) {
        if (runAsRoot("cmd location set-location-enabled " + (on ? "true" : "false"))) {
            CcGroupExpand.debugMarkStatic("loc-shell-ok-" + (on ? 1 : 0));
            return true;
        }
        try {
            android.provider.Settings.Secure.putInt(ctx.getContentResolver(),
                    android.provider.Settings.Secure.LOCATION_MODE,
                    on ? 3 : 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ══════════════════════════════════════════════════════════════
    // 磁贴命中判定（给「点空白关闭」用）
    // ══════════════════════════════════════════════════════════════
    /** 记录每个磁贴在屏幕上的矩形：{left, top, right, bottom}。 */
    private static final java.util.List<android.graphics.Rect> sTileRects =
            new java.util.ArrayList<>();

    /** root 的位置（用于把屏幕坐标转成 root 相对坐标）。 */
    private static int[] sRootLoc = new int[2];

    static void setHitTestRoot(View root) {
        try {
            root.getLocationOnScreen(sRootLoc);
        } catch (Throwable ignored) {
            sRootLoc[0] = 0;
            sRootLoc[1] = 0;
        }
    }

    static void recordTileRect(View tile) {
        try {
            if (tile == null) return;
            int[] loc = new int[2];
            tile.getLocationOnScreen(loc);
            // ══════════════════════════════════════════════════════════
            // 2026-12-08 阶段A：坐标系统一
            // ══════════════════════════════════════════════════════════
            //  旧实现存屏幕坐标，但 onTouch 的 e.getX()/getY() 是相对
            //  root 的坐标 —— 混用导致判定错位（碰巧 root 在 0,0 才对）。
            //  现在统一转成**相对 root 坐标**。
            int l = loc[0] - sRootLoc[0];
            int t = loc[1] - sRootLoc[1];
            sTileRects.add(new android.graphics.Rect(
                    l, t, l + tile.getWidth(), t + tile.getHeight()));
        } catch (Throwable ignored) {
        }
    }

    static void clearTileRects() {
        sTileRects.clear();
    }

    /**
     * 点 (sx, sy)（屏幕坐标）是否落在任何磁贴上（各方向外扩 tolerance）。
     * 外扩的目的是让磁贴间隙 / 边缘的点击仍算「在磁贴上」，避免误关。
     */
    static boolean isPointOnAnyTile(float sx, float sy, int tolerance) {
        if (sTileRects.isEmpty()) return false;
        for (android.graphics.Rect r : sTileRects) {
            if (sx >= r.left - tolerance && sx <= r.right + tolerance
                    && sy >= r.top - tolerance && sy <= r.bottom + tolerance) {
                return true;
            }
        }
        return false;
    }

    /** 让概览区（CcMiniCluster）立即重绘，避免出现「过一会儿才对」。 */
    static void invalidateMiniCluster() {
        try {
            CcGroupExpand.refreshMiniCluster();
        } catch (Throwable ignored) {
        }
    }

    // ══════════════════════════════════════════════════════════════
    // vivo 原生液态玻璃（2026-12-08 重新实现）
    // ══════════════════════════════════════════════════════════════
    // 前一次失败的原因（2026-12-07）：
    //   创建 VivoEffectLinearLayout + init() + applyGlass() 都成功，
    //   但视觉上**完全透明**。
    //
    // 本次逆向结论：
    //   vivo 的玻璃**不需要专属 View 类**，而是给任意 View 挂材质：
    //     com.vivo.blur.VivoMaterialBlurDelegator.setMaterialCustomized(View, params)
    //     com.vivo.blur.VivoMaterialBlurDelegator.setMaterialCornerRadius(View, float)
    //
    //   材质参数类：
    //     com.vivo.systemuiplugin.systemui.qs.ui.VivoThreeLayerMaterialParams
    //     字段：blurRadius / maskOpacity1..6 / maskColor1..6 /
    //           finalOpacity / saturation / materialType
    //
    //   参数由 getter 产出（插件里已有实例，直接复用最稳）：
    //     VivoThreeLayerMaterialParamsKt.getQsInActiveMaterialParam()
    //     VivoThreeLayerMaterialParamsKt.getQsInActiveMaterialParamDark()
    //     VivoThreeLayerMaterialParamsKt.getQsActiveMaterialParam()
    //
    //   ⚠ 时机：必须等 View **attach 到窗口之后**再挂材质，
    //      否则 native 层拿不到 ViewRootImpl，材质静默丢弃。
    //      这是上次「调用成功但看不见」的真正原因。
    // ══════════════════════════════════════════════════════════════

    private static final String CLS_DELEGATOR = "com.vivo.blur.VivoMaterialBlurDelegator";
    private static final String CLS_MATERIAL_KT =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoThreeLayerMaterialParamsKt";

    /** 给磁贴挂 vivo 原生液态玻璃。在 attach + 尺寸确定后调用。 */
    /**
     * 独立的玻璃 API 探测（调试用，不依赖打开菜单）。
     * 把结论写到 /sdcard/glass_probe.txt，能一次性看清：
     *   · 类是否可加载
     *   · 支持位（SUPPORT_NATIVE_BLUR 等）取值
     *   · 关键方法签名是否如预期
     *   · 参数对象能否取到、字段能否读写
     */
    static void probeGlassApi() {
        StringBuilder sb = new StringBuilder();
        try {
            ClassLoader cl = CcGroupExpand.pluginClassLoaderForHub();
            sb.append("pluginClassLoader=").append(cl).append('\n');
            if (cl == null) {
                CcGroupExpand.writeFileStatic("/sdcard/glass_probe.txt", sb.toString());
                return;
            }
            Class<?> deleg = Class.forName(CLS_DELEGATOR, false, cl);
            sb.append("delegator=").append(deleg.getName()).append('\n');
            for (String f : new String[]{"SUPPORT_NATIVE_BLUR", "SUPPORT_REAL_TIME_BLUR",
                    "SUPPORT_SPACE_SYSTEM", "MATERIAL_CUSOTM_BLUR_GROUP_ID_ACTIVE",
                    "MATERIAL_CUSOTM_BLUR_GROUP_ID_INACTIVE"}) {
                try {
                    sb.append("  ").append(f).append('=')
                      .append(deleg.getDeclaredField(f).get(null)).append('\n');
                } catch (Throwable t) {
                    sb.append("  ").append(f).append("=ERR ").append(t.getClass().getSimpleName()).append('\n');
                }
            }
            sb.append("-- methods --\n");
            for (java.lang.reflect.Method m : deleg.getDeclaredMethods()) {
                String n = m.getName();
                if (n.contains("setMaterialCustomized") || n.contains("setMaterialCorner")
                        || n.contains("setMaterialGroupID") || n.contains("clearMaterial")
                        || n.equals("setMaterial")) {
                    sb.append("  ").append(n).append('(');
                    Class<?>[] ps = m.getParameterTypes();
                    for (int i = 0; i < ps.length; i++) {
                        if (i > 0) sb.append(',');
                        sb.append(ps[i].getSimpleName());
                    }
                    sb.append(")\n");
                }
            }
            Class<?> kt = Class.forName(CLS_MATERIAL_KT, false, cl);
            sb.append("-- params getters --\n");
            for (String g : new String[]{"getQsInActiveMaterialParam",
                    "getQsInActiveMaterialParamDark", "getQsActiveMaterialParam"}) {
                try {
                    java.lang.reflect.Method gm = kt.getDeclaredMethod(g);
                    gm.setAccessible(true);
                    Object r = gm.invoke(null);
                    sb.append("  ").append(g).append(" -> ")
                      .append(r == null ? "null" : r.getClass().getSimpleName()).append('\n');
                    if (r != null) {
                        for (String f : new String[]{"blurRadius", "finalOpacity",
                                "saturation", "maskOpacity1", "maskColor1", "materialType"}) {
                            try {
                                java.lang.reflect.Field ff = r.getClass().getDeclaredField(f);
                                ff.setAccessible(true);
                                sb.append("     ").append(f).append('=').append(ff.get(r)).append('\n');
                            } catch (Throwable t2) {
                                sb.append("     ").append(f).append("=?").append('\n');
                            }
                        }
                        break;
                    }
                } catch (Throwable t) {
                    sb.append("  ").append(g).append("=ERR ").append(t).append('\n');
                }
            }
        } catch (Throwable t) {
            sb.append("FATAL ").append(t).append('\n');
        }
        CcGroupExpand.writeFileStatic("/sdcard/glass_probe.txt", sb.toString());
        CcGroupExpand.debugMarkStatic("glass-probe-done");
    }

    static void applyVivoGlass(View v, float cornerPx) {
        if (v == null || v.getWidth() <= 0) return;
        try {
            ClassLoader cl = CcGroupExpand.pluginClassLoaderForHub();
            if (cl == null) {
                CcGroupExpand.debugMarkStatic("glass2-no-cl");
                return;
            }
            Class<?> deleg = Class.forName(CLS_DELEGATOR, false, cl);
            Class<?> kt = Class.forName(CLS_MATERIAL_KT, false, cl);

            // 记录本机玻璃能力（dexdump 实证的字段，诊断用）
            try {
                Object nb = deleg.getDeclaredField("SUPPORT_NATIVE_BLUR").get(null);
                Object rtb = deleg.getDeclaredField("SUPPORT_REAL_TIME_BLUR").get(null);
                Object ss = deleg.getDeclaredField("SUPPORT_SPACE_SYSTEM").get(null);
                CcGroupExpand.debugMarkStatic("glass2-cap-native" + nb
                        + "-rt" + rtb + "-space" + ss);
            } catch (Throwable ignored) {
            }

            // 取一份材质参数（用「未激活」那套做底，自己再覆盖）
            Object params = null;
            for (String gname : new String[]{
                    "getQsInActiveMaterialParam",
                    "getQsInActiveMaterialParamDark"}) {
                try {
                    java.lang.reflect.Method gm = kt.getDeclaredMethod(gname);
                    gm.setAccessible(true);
                    Object r = gm.invoke(null);
                    if (r != null) { params = r; break; }
                } catch (Throwable ignored) {
                }
            }
            if (params == null) {
                CcGroupExpand.debugMarkStatic("glass2-no-params");
                return;
            }
            // 复制一份，避免改动全局共享实例影响原生磁贴
            Object mine = null;
            try {
                java.lang.reflect.Method copy = params.getClass()
                        .getDeclaredMethod("copy", params.getClass());
                copy.setAccessible(true);
                mine = copy.invoke(params, params);
            } catch (Throwable ignored) {
            }
            if (mine == null) {
                try {
                    java.lang.reflect.Constructor<?> ctor =
                            params.getClass().getDeclaredConstructor(params.getClass());
                    ctor.setAccessible(true);
                    mine = ctor.newInstance(params);
                } catch (Throwable ignored) {
                }
            }
            if (mine == null) mine = params;   // 兜底：直接用共享实例

            // ── 调参：偏 iOS 26 的「奶玻璃」──
            //   ⚠⚠ 2026-12-08 用 probeGlassApi 实测到原生默认值，
            //   之前拍的参数**全错**（blurRadius 是 0~1 归一化，
            //   saturation 是 0~100，不是 1.x）：
            //     blurRadius=0.25  finalOpacity=1.0  saturation=45.0
            //     maskOpacity1=0.22  maskColor1=0xFFEBEBEB
            //   原生磁贴玻璃的观感就是这套值，我们在此基础上微调。
            Class<?> pc = mine.getClass();
            // 模糊：原生 0.25 → 0.38（更「奶」，iOS 26 更糊一点）
            setFieldF(pc, mine, "blurRadius", 0.38f);
            // 最终不透明度：原生 1.0（完全不透明）→ 0.80（透出背景）
            setFieldF(pc, mine, "finalOpacity", 0.80f);
            // 饱和度：原生 45 → 52（iOS 玻璃偏冷偏饱和）
            setFieldF(pc, mine, "saturation", 52f);
            // 蒙层：原生 0.22 → 0.28（更亮一点的奶白）
            setFieldF(pc, mine, "maskOpacity1", 0.28f);
            setFieldF(pc, mine, "maskOpacity2", 0.18f);
            setFieldF(pc, mine, "maskOpacity3", 0.10f);
            setFieldF(pc, mine, "maskOpacity4", 0.0f);
            setFieldF(pc, mine, "maskOpacity5", 0.0f);
            setFieldF(pc, mine, "maskOpacity6", 0.0f);
            // 三色蒙层：冷白（保留原生的 EBEBEB 基色，略微提亮）
            setFieldI(pc, mine, "maskColor1", 0xFFEFEFEF);
            setFieldI(pc, mine, "maskColor2", 0xFFE8E8E8);
            setFieldI(pc, mine, "maskColor3", 0xFFE0E0E0);

            // ── 挂材质 ──
            boolean ok = false;
            for (java.lang.reflect.Method m : deleg.getDeclaredMethods()) {
                if (!m.getName().equals("setMaterialCustomized")) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 2 || !View.class.isAssignableFrom(ps[0])) continue;
                if (!ps[1].isAssignableFrom(pc)) continue;
                m.setAccessible(true);
                m.invoke(null, v, mine);
                ok = true;
                break;
            }
            if (!ok) {
                CcGroupExpand.debugMarkStatic("glass2-no-method");
                return;
            }
            // ── 圆角（2026-12-08 修正签名）──
            //   ⚠ 实际签名是 8 个 float（四个角的 x/y 半径），
            //     不是之前假设的 (View, float)。
            //     dexdump 实证：(Landroid/view/View;FFFFFFFF)V
            try {
                for (java.lang.reflect.Method m : deleg.getDeclaredMethods()) {
                    if (!m.getName().equals("setMaterialCornerRadius")) continue;
                    Class<?>[] ps = m.getParameterTypes();
                    if (ps.length != 9) continue;          // View + 8 float
                    if (!View.class.isAssignableFrom(ps[0])) continue;
                    m.setAccessible(true);
                    m.invoke(null, v, cornerPx, cornerPx, cornerPx, cornerPx,
                            cornerPx, cornerPx, cornerPx, cornerPx);
                    CcGroupExpand.debugMarkStatic("glass2-radius-" + (int) cornerPx);
                    break;
                }
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("glass2-radius-fail");
            }

            // ── 绑定模糊组 ID（dexdump 实证的字段）──
            //   MATERIAL_CUSOTM_BLUR_GROUP_ID_ACTIVE / _INACTIVE
            //   不绑组时材质可能不参与合成（静默不可见）。
            try {
                // 实测：ACTIVE=1, INACTIVE=2
                int gid = deleg.getDeclaredField(
                        "MATERIAL_CUSOTM_BLUR_GROUP_ID_ACTIVE").getInt(null);
                if (gid == 0) {
                    gid = 2;
                }
                if (gid != 0) {
                    for (java.lang.reflect.Method m : deleg.getDeclaredMethods()) {
                        if (!m.getName().equals("setMaterialGroupID")) continue;
                        Class<?>[] ps = m.getParameterTypes();
                        if (ps.length == 2 && ps[0] == View.class && ps[1] == int.class) {
                            m.setAccessible(true);
                            m.invoke(null, v, gid);
                            CcGroupExpand.debugMarkStatic("glass2-gid-" + gid);
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            CcGroupExpand.debugMarkStatic("glass2-ok-" + (int) cornerPx);
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("glass2-err-"
                    + t.getClass().getSimpleName());
        }
    }

    private static void setFieldF(Class<?> c, Object o, String n, float v) {
        try {
            java.lang.reflect.Field f = c.getDeclaredField(n);
            f.setAccessible(true);
            f.setFloat(o, v);
        } catch (Throwable ignored) {
        }
    }

    private static void setFieldI(Class<?> c, Object o, String n, int v) {
        try {
            java.lang.reflect.Field f = c.getDeclaredField(n);
            f.setAccessible(true);
            f.setInt(o, v);
        } catch (Throwable ignored) {
        }
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
