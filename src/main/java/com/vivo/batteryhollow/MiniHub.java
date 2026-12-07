package com.vivo.batteryhollow;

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
            "eyecare", "rotation"
    };

    static final String[] TILE_NAMES = {
            "飞行模式", "WLAN", "蓝牙", "移动数据",
            "个人热点", "定位服务", "振动模式", "静音模式",
            "睡眠", "免打扰", "手电筒", "录屏",
            "护眼模式", "竖屏锁定"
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
        return new int[]{0, 1, 2, 3, 4, 5, 6};   // airplane, wifi, bluetooth, cellular, hotspot, location, vibrate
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
    private static final String PKG = "com.vivo.batteryhollow";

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

            hideQsContentForDetail(ctx);

            final FrameLayout root = new FrameLayout(ctx);
            root.setBackgroundColor(0x00000000);
            root.setClickable(true);
            root.setFocusable(true);
            root.setFocusableInTouchMode(true);
            // 点击空白处关闭（用户要求：只要点空白和返回手势）
            root.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    close();
                }
            });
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
                va.setDuration(320L);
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

                for (int i = 1; i < SLOT_COUNT; i++) {
                    tiles[i].animate().alpha(1f).scaleX(1f).scaleY(1f)
                            .setStartDelay(140L + i * 40L)
                            .setDuration(260L)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator())
                            .start();
                }
            } else {
                for (View t : tiles) t.setAlpha(1f);
            }

            if (host instanceof ViewGroup && host.getWidth() > 0) {
                ((ViewGroup) host).addView(root);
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
        final int LEFT = 139;
        final int W2 = 553, H2 = 553;      // 正方形
        final int W4 = 1161, H4 = 200;
        final int COL_GAP = 55;
        final int ROW_GAP = 40;
        final int TOP = 560;

        int[][] r = new int[SLOT_COUNT][];
        int y = TOP;

        // 位置 1：4x1
        r[0] = new int[]{LEFT - hLoc[0], y - hLoc[1], W4, H4};
        y += H4 + ROW_GAP;

        // 位置 2/3：2x2 正方形并排
        r[1] = new int[]{LEFT - hLoc[0], y - hLoc[1], W2, H2};
        r[2] = new int[]{LEFT + W2 + COL_GAP - hLoc[0], y - hLoc[1], W2, H2};
        y += H2 + ROW_GAP;

        // 位置 4/5：2x2 正方形并排
        r[3] = new int[]{LEFT - hLoc[0], y - hLoc[1], W2, H2};
        r[4] = new int[]{LEFT + W2 + COL_GAP - hLoc[0], y - hLoc[1], W2, H2};
        y += H2 + ROW_GAP;

        // 位置 6：4x1
        r[5] = new int[]{LEFT - hLoc[0], y - hLoc[1], W4, H4};
        y += H4 + ROW_GAP;

        // 位置 7：4x1
        r[6] = new int[]{LEFT - hLoc[0], y - hLoc[1], W4, H4};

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

        // 反注册预测性返回回调（避免泄漏）
        try {
            if (sBackCallback != null && sBackDispatcher != null) {
                Class<?> cbCls = Class.forName("android.window.OnBackInvokedCallback");
                Class<?> uniCls = Class.forName("android.window.OnBackInvokedDispatcher");
                java.lang.reflect.Method unreg = uniCls.getMethod(
                        "unregisterOnBackInvokedCallback", cbCls);
                unreg.invoke(sBackDispatcher, sBackCallback);
            }
        } catch (Throwable ignored) {
        }
        sBackCallback = null;
        sBackDispatcher = null;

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
        final float radius = wide ? 100f : 110f;   // 2x2 边长 553，圆角 110 ≈ 20%（iOS 26）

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

        int pad = dp(ctx, wide ? 22 : 20);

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
            name.setTextSize(16);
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
            // 2x2：竖排，图标在上，标题在中，状态在下
            LinearLayout col = new LinearLayout(ctx);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(pad, pad, pad, pad);

            // 顶部图标
            col.addView(makeIconView(ctx, slot, false));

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
                sEnabled[fslot] = !sEnabled[fslot];
                // 按下反馈
                v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(80)
                        .withEndAction(new Runnable() {
                            public void run() {
                                v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                            }
                        }).start();
                refresh();
                save(ctx);
                CcGroupExpand.debugMarkStatic("minihub-toggle-" + fslot);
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
        card.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, android.view.MotionEvent e) {
                int a = e.getActionMasked();
                if (a == android.view.MotionEvent.ACTION_DOWN) {
                    v.animate().cancel();
                    v.animate().scaleX(1.06f).scaleY(1.06f)
                            .setDuration(120L)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator())
                            .start();
                } else if (a == android.view.MotionEvent.ACTION_UP
                        || a == android.view.MotionEvent.ACTION_CANCEL) {
                    v.animate().cancel();
                    v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(160L)
                            .setInterpolator(new android.view.animation.OvershootInterpolator(1.2f))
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
        int size = dp(ctx, small ? 40 : 52);
        IconView iv = new IconView(ctx);
        iv.tileId = sOrder[slot];
        iv.isOn = sEnabled[slot];
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        iv.setLayoutParams(lp);
        return iv;
    }

    /** 自绘图标 View。 */
    static final class IconView extends View {
        int tileId;
        boolean isOn;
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
            float cx = w / 2f, cy = h / 2f;
            float r = Math.min(w, h) / 2f * 0.62f;

            // 圆底
            p.setStyle(android.graphics.Paint.Style.FILL);
            p.setColor(0x38FFFFFF);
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

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
