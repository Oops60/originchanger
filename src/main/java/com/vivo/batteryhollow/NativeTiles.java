package com.vivo.batteryhollow;

import android.content.Context;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 原生磁贴构建（2026-12-08）—— 二级菜单的真正原生实现。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么不再用 MiniHub.makeTile
 * ══════════════════════════════════════════════════════════════
 *  makeTile 是自绘的：FrameLayout + GradientDrawable + 手绘图标
 *  + 自己的 setOnClickListener + root 命令切换。
 *  那是"假磁贴"，割裂感的根源。
 *
 *  这里改为走系统自己的磁贴流水线（与 QSConnectGroupTileInteractor
 *  .loadTileSpec 完全一致）：
 *
 *      VivoQSTile  tile   = host.createTile(spec, false);
 *                  tile.setVivoQSModel(new VivoQSModel(
 *                          TileType.CONNECT_GROUP_ITEM, sizeEnum));
 *      TileRecord  record = host.createTileRecord(tile);
 *      View        view   = record.tileView;     // ← 系统画的 View
 *
 *  拿到的是**系统真实磁贴**：
 *    · 点击    → tile 自己的 handleClick，走系统逻辑（不需要 root）
 *    · 状态    → tile 回调自动刷新
 *    · 图标/配色/玻璃/圆角 → VivoQSTileView 自己画
 *    · 尺寸    → VivoQSModel(TileType, TileSizeEnum) 决定
 * ══════════════════════════════════════════════════════════════
 */
final class NativeTiles {

    private static final String TAG = "NativeTiles";

    private static final String CLS_DEP = "com.vivo.systemuiplugin.LocalDependency";
    private static final String CLS_HOST =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.VivoSuperQSTileHost";
    private static final String CLS_MODEL =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.VivoQSModel";
    private static final String CLS_SIZE =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSizeEnum";
    private static final String CLS_TYPE =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileType";

    /** 我们的 7 个磁贴：spec + 尺寸枚举名（与 WIDE 数组顺序一致）。 */
    private static final String[] SPECS = {
            "wifi",          // 位置 1  4x1
            "bluetooth",     // 位置 2  2x2
            "cellular",      // 位置 3  2x2
            "hotspot",       // 位置 4  2x2
            "location",      // 位置 5  2x2
            "vivo_share",    // 位置 6  4x1
            // ⚠ 飞行模式的 spec 是 "offline" 不是 "airplane"
            //   证据：VivoSuperQSTileRepository.getConnectGroupTileValue 返回
            //   "wifi,cellular,offline"；VivoPluginQSFactoryImplBase 的 switch
            //   里也只有 case "offline"。之前用 "airplane" 得到 nativetiles-null
            "offline",       // 位置 7  4x1
    };

    private static final String[] SIZES = {
            "SIZE_1x4",
            "SIZE_2x2",
            "SIZE_2x2",
            "SIZE_2x2",
            "SIZE_2x2",
            "SIZE_1x4",
            "SIZE_1x4",
    };

    /** 已创建的 TileRecord，退出时销毁避免泄漏。 */
    private static final List<Object> sRecords = new ArrayList<>();

    private NativeTiles() {
    }

    /**
     * 后台预热：只做 Class.forName 与 host 获取，不创建任何 View。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么需要（2026-12-08 修「长按卡死」）
     * ══════════════════════════════════════════════════════════════
     *  Class.forName 首次加载 vivo 插件类要解析大量 dex，单次可达几十毫秒。
     *  长按在主线程同步做 7 个 tile 的 类加载 + createTile + createTileRecord，
     *  UI 直接卡死。把类加载挪到后台线程先做完，
     *  主线程上只剩必要的 View 创建。
     */
    static void prewarm(ClassLoader cl) {
        if (cl == null) return;
        try {
            Class.forName(CLS_DEP, false, cl);
            Class.forName(CLS_HOST, false, cl);
            Class.forName(CLS_MODEL, false, cl);
            Class.forName(CLS_SIZE, false, cl);
            Class.forName(CLS_TYPE, false, cl);
            Class.forName("com.vivo.systemuiplugin.android.systemui.qs.VivoQSTile", false, cl);
            Class.forName("com.vivo.systemuiplugin.android.systemui.qs.TileRecord", false, cl);
            sHost = obtainHost(cl);
            mark("nativetiles-prewarmed");
        } catch (Throwable t) {
            mark("nativetiles-prewarm-err-" + t.getClass().getSimpleName());
        }
    }

    private static volatile Object sHost;

    private static void mark(String n) {
        try {
            CcGroupExpand.debugMarkStatic(n);
        } catch (Throwable ignored) {
        }
    }

    private static Object getStaticField(Class<?> c, String n) {
        try {
            Field f = c.getDeclaredField(n);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object getField(Object o, String n) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(n);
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

    /** 取 VivoSuperQSTileHost（LocalDependency.mSuperQSTileHost 是 Lazy）。 */
    private static Object obtainHost(ClassLoader cl) {
        try {
            Class<?> depCls = Class.forName(CLS_DEP, false, cl);
            Object dep = getStaticField(depCls, "sDependency");
            if (dep == null) {
                mark("nativetiles-no-dep");
                return null;
            }
            Object lazy = getField(dep, "mSuperQSTileHost");
            if (lazy == null) {
                mark("nativetiles-no-lazy");
                return null;
            }
            Method g = lazy.getClass().getMethod("get");
            g.setAccessible(true);
            Object host = g.invoke(lazy);
            mark("nativetiles-host-" + (host == null ? "null" : "ok"));
            return host;
        } catch (Throwable t) {
            mark("nativetiles-host-err-" + t.getClass().getSimpleName());
            return null;
        }
    }

    private static Object enumValue(Class<?> cls, String name) {
        try {
            @SuppressWarnings("unchecked")
            Object v = cls.getMethod("valueOf", String.class).invoke(null, "SIZE_" + name);
            return v;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 选择 TileType。
     *
     * ══════════════════════════════════════════════════════════════
     * ⚠ 为什么不用 CONNECT_GROUP_ITEM（2026-12-08 实测）
     * ══════════════════════════════════════════════════════════════
     *  VivoPluginQSFactoryImplBase.createSuperTileViewV2 里：
     *    if (type == CONNECT_GROUP_ITEM || type == VOLUME_GROUP_ITEM)
     *        return new VivoSuperQSGroupItemTileViewImpl(...);
     *  VivoSuperQSGroupItemTileViewImpl 是给「连接组里的 1x1 小圆点」
     *  定制的，只画图标不画卡片背景和文字标签 —— 实测截图证实：
     *  只剩蓝/绿色圆形图标，没有卡片。
     *
     *  改用 FLEX：工厂落到 default 分支 →
     *  VivoSuperQSTileViewImpl（完整卡片：玻璃背景 + 图标 + 标签），
     *  尺寸仍由 mTileSizeEnum（SIZE_1x4 / SIZE_2x2）驱动。
     */
    private static final String TILE_TYPE = "FLEX";

    /**
     * 构建 7 个系统原生磁贴。
     *
     * @return 内容 View（内部是 7 个系统 VivoQSTileView）；失败返回 null
     */
    static View build(final Context ctx, final ClassLoader cl) {
        try {
            // 优先用预热的 host，避免再次反射依赖容器
            Object host = sHost;
            if (host == null) host = obtainHost(cl);
            if (host == null) return null;

            final Class<?> modelCls = Class.forName(CLS_MODEL, false, cl);
            final Class<?> sizeCls = Class.forName(CLS_SIZE, false, cl);
            final Class<?> typeCls = Class.forName(CLS_TYPE, false, cl);
            final Object typeConnect = Enum.valueOf(
                    typeCls.asSubclass(Enum.class), TILE_TYPE);

            final Method createTile = findMethod(host.getClass(), "createTile",
                    String.class, boolean.class);
            final Method createRecord = findMethod(host.getClass(), "createTileRecord",
                    Class.forName("com.vivo.systemuiplugin.android.systemui.qs.VivoQSTile",
                            false, cl));
            if (createTile == null || createRecord == null) {
                mark("nativetiles-no-method");
                return null;
            }

            // ══════════════════════════════════════════════════
            // 尺寸（2026-12-08 静态修正）
            // ══════════════════════════════════════════════════
            //  ⚠ 之前行高用 (0, unit) + weight，但父 column 是
            //    WRAP_CONTENT，高度不确定 → LinearLayout 无法按
            //    weight 分配，行会塌成 0 高（或退化成内容高度）。
            //    改为**显式计算像素**：4x1 行 = 1 份，2x2 行 = 2 份。
            //
            //  屏幕逻辑宽 360dp，左右内边距 24dp ×2、列间距 11dp
            //  → 单列宽 ≈ (360 - 48 - 11) / 2 ≈ 150dp
            //  → 2x2 行高 = 150dp（正方形），4x1 行高 = 75dp
            //  这是 iOS 控制中心的真实比例，也和 vivo 原生一致。
            // ══════════════════════════════════════════════════
            // 尺寸全部来自系统资源（QsMetrics），不再硬编码
            int gap = QsMetrics.tileGap(ctx);
            int padH = QsMetrics.padH(ctx);
            int padV = QsMetrics.padV(ctx);

            // 行高读系统 TileSizeEnum 的真实 dimen（读不到才按屏宽推算）
            int unitH = QsMetrics.rowHeightWide(ctx);      // 4x1 行高
            int rowH2 = QsMetrics.rowHeightSquare(ctx);    // 2x2 行高

            FrameLayout root = new FrameLayout(ctx);
            root.setLayoutParams(new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));

            // ⚠ 用 ScrollView 包一层：
            //   7 行按系统真实行高可能超出容器高度（尤其是 600px 的 2x2），
            //   不加滚动会被裁掉最后几行。
            //   ScrollView 只在内容超高时才可滚动，观感与原生一致。
            android.widget.ScrollView scroll = new android.widget.ScrollView(ctx);
            scroll.setFillViewport(true);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            root.addView(scroll, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));

            LinearLayout column = new LinearLayout(ctx);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setPadding(padH, padV, padH, padV);
            scroll.addView(column, new android.widget.ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));

            // ══════════════════════════════════════════════════════
            // 分批填充（2026-12-08 修「长按卡死」）
            // ══════════════════════════════════════════════════════
            //  骨架先全部建好（纯 LinearLayout，极快），
            //  再用 post 逐行填充系统磁贴 —— 每次主线程只处理一行
            //  （最多 2 个 tile），不会一次性阻塞。
            //
            //  占位 View 保持布局稳定，避免填充过程中跳动。
            // ══════════════════════════════════════════════════════
            // 每行一个 LinearLayout，rowSlots 记录该行各格对应的 slot 号
            final LinearLayout[] rows = new LinearLayout[5];
            final int[][] rowSlots = new int[5][];
            int slot = 0;
            for (int r = 0; r < 5; r++) {
                boolean wide = MiniHub.isWide(slot);
                int count = wide ? 1 : 2;

                LinearLayout hRow = new LinearLayout(ctx);
                hRow.setOrientation(LinearLayout.HORIZONTAL);
                // 显式高度：4x1 行用 unitH，2x2 行用 rowH2
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, wide ? unitH : rowH2);
                if (r > 0) rowLp.topMargin = gap;
                column.addView(hRow, rowLp);

                // ⚠ slots 用 -1 填充：提前 break 时剩余位置保持 -1，
                //   填充阶段跳过，避免越界/重复创建 SPECS[0]。
                int[] slots = new int[count];
                java.util.Arrays.fill(slots, -1);
                for (int c = 0; c < count; c++) {
                    if (slot >= SPECS.length) break;
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (c > 0) lp.leftMargin = gap;
                    // 占位：空 View，稍后替换成系统磁贴
                    View placeholder = new FrameLayout(ctx);
                    hRow.addView(placeholder, lp);
                    slots[c] = slot;
                    slot++;
                }
                rows[r] = hRow;
                rowSlots[r] = slots;
            }

            final Object fHost = host;
            final Method fCreateTile = createTile;
            final Method fCreateRecord = createRecord;
            final Class<?> fModelCls = modelCls;
            final Class<?> fSizeCls = sizeCls;
            final Object fType = typeConnect;
            final int fGap = gap;
            final int[] filled = new int[]{0};

            // 逐行填充：每行一个 post，主线程每次最多建 2 个 tile
            final Runnable[] filler = new Runnable[1];
            filler[0] = new Runnable() {
                public void run() {
                    try {
                        int r = filled[0];
                        if (r >= 5 || rows[r] == null) {
                            mark("nativetiles-created-" + r);
                            return;
                        }
                        LinearLayout hRow = rows[r];
                        for (int c = 0; c < rowSlots[r].length; c++) {
                            int s = rowSlots[r][c];
                            if (s < 0 || s >= SPECS.length) continue;   // 占位无效，跳过
                            View tv = createOne(ctx, cl, fHost, fCreateTile, fCreateRecord,
                                    fModelCls, fSizeCls, fType, SPECS[s], SIZES[s]);
                            if (tv == null) {
                                mark("nativetiles-null-" + SPECS[s]);
                                continue;
                            }
                            LinearLayout.LayoutParams lp = null;
                            View old = hRow.getChildAt(c);
                            if (old != null) {
                                lp = (LinearLayout.LayoutParams) old.getLayoutParams();
                                hRow.removeViewAt(c);
                            }
                            if (lp == null) {
                                lp = new LinearLayout.LayoutParams(
                                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                                if (c > 0) lp.leftMargin = fGap;
                            }
                            if (c <= hRow.getChildCount()) {
                                hRow.addView(tv, c, lp);
                            } else {
                                hRow.addView(tv, lp);
                            }
                        }
                        filled[0] = r + 1;
                        mark("nativetiles-row-" + r);
                        if (filled[0] < 5) {
                            root.post(this);
                        } else {
                            mark("nativetiles-created-" + filled[0]);
                        }
                    } catch (Throwable t) {
                        mark("nativetiles-fill-err-" + t.getClass().getSimpleName());
                    }
                }
            };
            root.post(filler[0]);

            mark("nativetiles-skeleton");
            return root;
        } catch (Throwable t) {
            mark("nativetiles-fail-" + t.getClass().getSimpleName());
            return null;
        }
    }

    /** 建一个系统磁贴并返回它的 View。 */
    private static View createOne(Context ctx, ClassLoader cl, Object host,
                                  Method createTile, Method createRecord,
                                  Class<?> modelCls, Class<?> sizeCls,
                                  Object typeConnect,
                                  String spec, String sizeName) {
        try {
            Object tile = createTile.invoke(host, spec, false);
            if (tile == null) return null;

            Object size = enumValue(sizeCls, sizeName);
            if (size == null) size = enumValue(sizeCls, "1x1");
            if (size == null) return null;

            // tile.setVivoQSModel(new VivoQSModel(TileType, TileSizeEnum))
            Object model = modelCls.getConstructor(
                    Class.forName(CLS_TYPE, false, cl),
                    Class.forName(CLS_SIZE, false, cl)).newInstance(typeConnect, size);
            // ⚠ 精确匹配参数类型：setVivoQSModel 来自 VivoQSTile 接口的
            //   default 方法，getMethods() 能拿到，但只按名字匹配可能撞到
            //   其它单参重载 → 必须校验参数类型是 VivoQSModel。
            Method setModel = null;
            for (Method m : tile.getClass().getMethods()) {
                if (!m.getName().equals("setVivoQSModel")) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 1 && ps[0].isAssignableFrom(modelCls)) {
                    setModel = m;
                    break;
                }
            }
            if (setModel == null) {
                mark("nativetiles-no-setmodel-" + spec);
                return null;
            }
            setModel.setAccessible(true);
            setModel.invoke(tile, model);

            Object record = createRecord.invoke(host, tile);
            if (record == null) return null;
            synchronized (sRecords) {
                sRecords.add(record);
            }

            Object tileView = getField(record, "tileView");
            if (tileView instanceof View) {
                View v = (View) tileView;
                mark("nativetiles-view-" + spec);
                return v;
            }
            return null;
        } catch (Throwable t) {
            mark("nativetiles-one-err-" + spec + "-" + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 沿父类链 + 接口找方法。
     *
     * ⚠ createTile(String, boolean) 声明在 VivoSuperQSTileHost 本身；
     *   但 createTileRecord 可能在父类，必须沿链找。
     *   另外接口里的默认方法（如 setVivoQSModel）只有 getMethods() 能拿到，
     *   所以最后回退到 getMethod()。
     */
    private static Method findMethod(Class<?> cls, String name, Class<?>... types) {
        Class<?> c = cls;
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name, types);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                break;
            }
        }
        // 回退：公共方法（含接口默认方法）
        try {
            Method m = cls.getMethod(name, types);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 销毁已创建的 TileRecord（退出时调用，避免 tile 泄漏）。
     *
     * 每个 tile 都要：
     *   1. removeCallback  —— 断开回调，否则系统仍会向我们刷状态
     *   2. destroy         —— 释放 tile
     * 任何一步失败都继续处理下一个，不影响其它 tile。
     */
    static void destroyAll() {
        int ok = 0;
        int fail = 0;
        synchronized (sRecords) {
            for (Object rec : sRecords) {
                try {
                    Object tile = getField(rec, "tile");
                    Object cb = getField(rec, "callback");
                    if (tile == null) {
                        fail++;
                        continue;
                    }
                    if (cb != null) {
                        try {
                            for (Method m : tile.getClass().getMethods()) {
                                if (m.getName().equals("removeCallback")
                                        && m.getParameterCount() == 1
                                        && m.getParameterTypes()[0].isInstance(cb)) {
                                    m.setAccessible(true);
                                    m.invoke(tile, cb);
                                    break;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    try {
                        Method d = findMethod(tile.getClass(), "destroy");
                        if (d != null) d.invoke(tile);
                    } catch (Throwable ignored) {
                    }
                    ok++;
                } catch (Throwable t) {
                    fail++;
                }
            }
            sRecords.clear();
        }
        // 清预热缓存，下次重新拿（host 可能已经被重建）
        sHost = null;
        mark("nativetiles-destroyed-" + ok + "-" + fail);
    }

    static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
