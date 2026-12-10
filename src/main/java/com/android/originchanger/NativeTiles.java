package com.android.originchanger;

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
            if (sHost != null) {
                // 预建全部 tile（createTile 不建 View，可在后台线程）
                Method ct = findMethod(sHost.getClass(), "createTile",
                        String.class, boolean.class);
                if (ct != null) {
                    List<Object> tiles = new ArrayList<>();
                    for (String spec : SPECS) {
                        try {
                            Object t = ct.invoke(sHost, spec, false);
                            tiles.add(t);
                        } catch (Throwable ignored) {
                            tiles.add(null);
                        }
                    }
                    synchronized (sPreTiles) {
                        sPreTiles.clear();
                        sPreTiles.addAll(tiles);
                    }
                    mark("nativetiles-tiles-prebuilt-" + tiles.size());
                }
            }
            mark("nativetiles-prewarmed");
        } catch (Throwable t) {
            mark("nativetiles-prewarm-err-" + t.getClass().getSimpleName());
        }
    }

    private static volatile Object sHost;

    /** 后台预建的 tile 对象（与 SPECS 同序），主线程只负责转成 View。 */
    private static final java.util.List<Object> sPreTiles = new ArrayList<>();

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

    /**
     * 取 TileSizeEnum 常量。
     *
     * ══════════════════════════════════════════════════════════════
     * ⚠ 2026-12-09 修 Bug：曾经这里无条件拼 "SIZE_" 前缀
     * ══════════════════════════════════════════════════════════════
     *  调用方传进来的 name 有带前缀、有不带的：
     *    HostOverlay / SPECS 里是 "SIZE_2x2"、"SIZE_1x4"  （带）
     *    旧代码 fallback 里是 "1x1"                       （不带）
     *  老代码 `"SIZE_" + name` 对带前缀的会拼成
     *  "SIZE_SIZE_2x2" → valueOf 抛异常 → null
     *  → 再 fallback "1x1" → "SIZE_1x1" 成功
     *
     *  结果：**所有磁贴都被当成 SIZE_1x1**，
     *  bgShape 拿到 1x1 的 203x203，
     *  iconFrame 被钉成 203x203 —— 这就是二级菜单里
     *  「528x528 格子里只有一个小圆」的真正原因。
     *
     *  实测证据（/sdcard/tile_size_diag.txt，2026-12-09）：
     *    wifi      state.bgShape=203x203   ← 应为 SIZE_1x4 的 1161x216
     *    bluetooth state.bgShape=203x203   ← 应为 SIZE_2x2 的 553x562
     *    （同一份日志里系统自己的 iot = 1161x216，规格完全对得上）
     * ══════════════════════════════════════════════════════════════
     */
    private static Object enumValue(Class<?> cls, String name) {
        if (cls == null || name == null) return null;
        String full = name.startsWith("SIZE_") ? name : "SIZE_" + name;
        try {
            return cls.getMethod("valueOf", String.class).invoke(null, full);
        } catch (Throwable t) {
            mark("nativetiles-enum-miss-" + full);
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
    /**
     * TileType 选择。
     *
     * ══════════════════════════════════════════════════════════════
     * 2026-12-09：改为 CONNECT_GROUP_ITEM
     * ══════════════════════════════════════════════════════════════
     *  用户要的效果：「复制一级菜单 2x2 连接区的样式，
     *  每个 2x2 磁贴左上角带对应圆图标」。
     *
     *  VivoPluginQSFactoryImplBase.createSuperTileViewV2 第 203-204 行：
     *      if (tileType == CONNECT_GROUP_ITEM || VOLUME_GROUP_ITEM)
     *          return new VivoSuperQSGroupItemTileViewImpl(...);
     *
     *  VivoSuperQSGroupItemTileViewImpl 正是连接组里那种
     *  「卡片 + 圆图标」的样式（initView 里按 originIconSize
     *  往 iconFrame 塞圆图标）。
     *
     *  ⚠ 早先试过 CONNECT_GROUP_ITEM 失败（只剩图标没卡片），
     *    但那次真正的元凶是 enumValue() 把 "SIZE_" 前缀拼了两遍，
     *    尺寸退化成 SIZE_1x1（203x203），卡片撑不出来。
     *    该 bug 已修，现在配合 SIZE_2x2 应能得到完整卡片。
     * ══════════════════════════════════════════════════════════════
     */
    /**
     * TileType：FLEX（带卡片背景的标准磁贴）。
     *
     * ══════════════════════════════════════════════════════════════
     * 2026-12-09 实测对比
     * ══════════════════════════════════════════════════════════════
     *  CONNECT_GROUP_ITEM → VivoSuperQSGroupItemTileViewImpl
     *      纯色小圆 + 图标，**没有卡片背景**
     *      （一级菜单连接区内那 3 个小圆点就是它）
     *
     *  FLEX → VivoSuperQSTileViewImpl
     *      带玻璃卡片的完整磁贴（圆角矩形底 + 图标 + 文字）
     *
     *  用户要的是「2x2 大卡片 + 左上角圆图标」→ 用 FLEX。
     * ══════════════════════════════════════════════════════════════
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
                            // 优先用后台预建好的 tile（省掉工厂查找）
                            Object pre = null;
                            synchronized (sPreTiles) {
                                if (s < sPreTiles.size()) pre = sPreTiles.get(s);
                            }
                            View tv;
                            if (pre != null) {
                                tv = buildRecordView(cl, fHost, fCreateRecord, fModelCls,
                                        fSizeCls, fType, pre, SIZES[s], SPECS[s]);
                            } else {
                                tv = createOne(ctx, cl, fHost, fCreateTile, fCreateRecord,
                                        fModelCls, fSizeCls, fType, SPECS[s], SIZES[s]);
                            }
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
            // 第二参数是 isCustomizerTile，不是 isSuperQsTile。
            // VivoSuperQSTileHost.createTile 内部是
            //     initViewStateCallbacks(true, z)
            // 第一个参数（mIsSuperQsTile）硬编码 true，与本参数无关。
            // 我们用的是系统自带磁贴，不是自定义磁贴 → false。
            Object tile = createTile.invoke(host, spec, false);
            if (tile == null) return null;
            return buildRecordView(cl, host, createRecord, modelCls, sizeCls,
                    typeConnect, tile, sizeName, spec);
        } catch (Throwable t) {
            mark("nativetiles-one-err-" + spec + "-" + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 从已创建的 tile 生成 TileRecord 并取出系统 View。
     *
     * ══════════════════════════════════════════════════════════════
     * ⚠ 线程约束（2026-12-08）
     * ══════════════════════════════════════════════════════════════
     *  createTile()        只建 tile 对象（工厂查找 + setTileSpec +
     *                      initViewStateCallbacks），**可以在后台线程**。
     *  createTileRecord()  内部 createTileViewV2 → inflate View，
     *                      **必须在主线程**。
     *
     *  这样切分后，主线程只承担 View 创建，不再做工厂查找。
     */
    private static View buildRecordView(ClassLoader cl, Object host,
                                        Method createRecord, Class<?> modelCls,
                                        Class<?> sizeCls, Object typeConnect,
                                        Object tile, String sizeName, String spec) {
        try {
            Object size = enumValue(sizeCls, sizeName);
            if (size == null) size = enumValue(sizeCls, "1x1");
            if (size == null) return null;

            Object model = modelCls.getConstructor(
                    Class.forName(CLS_TYPE, false, cl),
                    Class.forName(CLS_SIZE, false, cl)).newInstance(typeConnect, size);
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
                mark("nativetiles-view-" + spec);
                return (View) tileView;
            }
            return null;
        } catch (Throwable t) {
            mark("nativetiles-rec-err-" + spec + "-" + t.getClass().getSimpleName());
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
     * 把系统磁贴内部的背板/图标撑满整个磁贴（2026-12-09）。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么要这一步
     * ══════════════════════════════════════════════════════════════
     *  TileSizeEnum 的构造器用位掩码决定 bg/icon 的 dimen：
     *      bgWidth  = (i6 & 16) != 0 ? widthDimenRes  : 1996955620
     *      bgHeight = (i6 & 32) != 0 ? heightDimenRes : 1996955620
     *      iconW    = (i6 & 64) != 0 ? i3            : 1996955620
     *      iconH    = (i6 & 128)!= 0 ? i4            : 1996955620
     *  SIZE_2x2 / SIZE_1x4 的 i6 = 240 / 0，导致
     *  **icon 用的是 1996955620 这个默认小尺寸** →
     *  磁贴显示成一个小圆图标浮在 528x528 的空白里。
     *
     *  系统的本意是：这些尺寸只在「圆形小磁贴」场景用。
     *  我们要的是铺满矩形，所以直接把子 View 的
     *  LayoutParams 改成 MATCH_PARENT。
     * ══════════════════════════════════════════════════════════════
     */
    static void stretchInnerViews(View tileView, int targetW, int targetH) {
        // ══════════════════════════════════════════════════════════
        // 2026-12-09 修正：**不再强制改写系统算好的尺寸**
        // ══════════════════════════════════════════════════════════
        //  历史：早先因为 enumValue() 拼错前缀（"SIZE_" + "SIZE_2x2"），
        //  所有磁贴都退化成 SIZE_1x1，bgShape 只有 203x203，
        //  当时用「强制改写 mQSTileBgShapeParams」来补救。
        //
        //  那个 bug 已修（enumValue 不再重复拼前缀），现在是
        //  系统自己按 SIZE_2x2 / SIZE_1x4 正确算出 553x562 / 1161x216。
        //  如果这里再强制改成占位尺寸，反而会破坏系统值并导致圆角裁切。
        //
        //  现在只做一件事：按实际尺寸重算圆角半径，
        //  保证圆角与磁贴形状匹配（不做任何尺寸覆盖）。
        // ══════════════════════════════════════════════════════════
        try {
            Object params = getField(tileView, "params");
            if (params == null) return;
            Object shape = getField(params, "mQSTileBgShapeParams");
            if (shape == null) return;

            int w = getIntField(shape, "mBgWidth");
            int h = getIntField(shape, "mBgHeight");
            // ⚠ 创建时 w/h 还是 0（copyFromState 尚未跑），不能因此整体 return，
            //   否则下面的「图标移到左上角」永远不执行。
            if (w > 0 && h > 0) {
                int radius = (w == h) ? w / 2 : Math.min(w, h) / 4;
                setIntField(shape, "mBgClipRadius", radius);
                mark("nativetiles-radius-" + w + "x" + h + "-r" + radius);
            }
            if (w <= 0) w = targetW > 0 ? targetW : 528;

            // ══════════════════════════════════════════════════════
            // 图标移到左上角（2026-12-09 用户需求）
            // ══════════════════════════════════════════════════════
            //  结构（dump 实证）：
            //    VivoSuperQSTileViewImpl          LinearLayout VERTICAL
            //      ├─ iconFrame (FrameLayout)     背板 + 图标
            //      │    ├─ VivoEffectSimpleView   玻璃底 MATCH_PARENT
            //      │    └─ VivoQSIconViewImpl     图标 Gravity.CENTER
            //      └─ VivoQSLabelTextView         文字
            //
            //  VivoBaseQSTileViewImpl.addChildView 第 190 行：
            //      iconFrame.addView(iconView,
            //          new FrameLayout.LayoutParams(mIconWidth, mIconHeight, 17));
            //                                                   ↑ Gravity.CENTER
            //  把它改成 TOP|START 并加大内边距，就是「卡片左上角圆图标」。
            // ══════════════════════════════════════════════════════
            Object iconFrame = getField(tileView, "iconFrame");
            if (iconFrame instanceof android.view.ViewGroup) {
                android.view.ViewGroup frame = (android.view.ViewGroup) iconFrame;
                Object iconView = getField(tileView, "iconView");
                if (iconView instanceof View) {
                    View iv = (View) iconView;
                    android.view.ViewGroup.LayoutParams lp = iv.getLayoutParams();
                    if (lp instanceof android.widget.FrameLayout.LayoutParams) {
                        android.widget.FrameLayout.LayoutParams flp =
                                (android.widget.FrameLayout.LayoutParams) lp;
                        int pad = Math.round(w * 0.075f);   // 让圆图标离边一点
                        flp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                        flp.leftMargin = pad;
                        flp.topMargin = pad;
                        iv.setLayoutParams(flp);
                        mark("nativetiles-icon-topleft-" + pad);
                    }
                }
            }
        } catch (Throwable t) {
            mark("nativetiles-radius-err");
        }
    }

    /** 反射读 int 字段（含父类链）。 */
    private static int getIntField(Object o, String name) {
        if (o == null) return -1;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.getInt(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return -1;
            }
        }
        return -1;
    }

    /** 反射写 int 字段（含父类链）。 */
    private static boolean setIntField(Object o, String name, int value) {
        if (o == null) return false;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.setInt(o, value);
                return true;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
    }

    /** 诊断：dump 磁贴内部结构（只写文件，不改任何东西）。 */
    static void dumpTileTree(View tileView, String spec) {
        if (!(tileView instanceof android.view.ViewGroup)) return;
        StringBuilder sb = new StringBuilder();
        sb.append("=== ").append(spec).append(" ").append(tileView.getClass().getName())
          .append(" ===\n");
        dumpNode((android.view.ViewGroup) tileView, sb, 0);
        CcGroupExpand.writeFileStatic("/sdcard/tile_tree_" + spec + ".txt", sb.toString());
    }

    private static void dumpNode(android.view.ViewGroup vg, StringBuilder sb, int d) {
        if (d > 5) return;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            StringBuilder pad = new StringBuilder();
            for (int k = 0; k < d; k++) pad.append("  ");
            android.view.ViewGroup.LayoutParams lp = c.getLayoutParams();
            sb.append(pad).append("id=0x").append(Integer.toHexString(c.getId()))
              .append(" ").append(c.getClass().getSimpleName())
              .append(" lp=").append(lp == null ? "null"
                      : (lp.width + "x" + lp.height))
              .append(" size=").append(c.getWidth()).append("x").append(c.getHeight())
              .append("\n");
            if (c instanceof android.view.ViewGroup) {
                dumpNode((android.view.ViewGroup) c, sb, d + 1);
            }
        }
    }

    /**
     * 创建 connect_group 大卡（返回 View），并返回其承载的 TileRecord 便于注入。
     *
     * @return Object[]{View card, Object cardRecord}
     */
    static Object[] createConnectCard(Context ctx, ClassLoader cl, Object host) {
        try {
            Method createTile = findMethod(host.getClass(), "createTile",
                    String.class, boolean.class);
            Method createRecord = findMethod(host.getClass(), "createTileRecord",
                    Class.forName("com.vivo.systemuiplugin.android.systemui.qs.VivoQSTile",
                            false, cl));
            if (createTile == null || createRecord == null) return null;

            Object tile = createTile.invoke(host, "connect_group", false);
            if (tile == null) return null;
            Object record = createRecord.invoke(host, tile);
            if (record == null) return null;
            synchronized (sRecords) {
                sRecords.add(record);
            }
            Object v = getField(record, "tileView");
            if (!(v instanceof View)) return null;
            // 身份验证：把 tileView 的 identityHashCode 写出来，
            // 多次创建如果值相同 → 确实是共享实例
            mark("nativetiles-connectcard-made-id"
                    + System.identityHashCode(v)
                    + "-rec" + System.identityHashCode(record));
            return new Object[]{v, record};
        } catch (Throwable t) {
            mark("nativetiles-connectcard-err-" + t.getClass().getSimpleName());
            return null;
        }
    }

    /** 创建一个磁贴的 TileRecord（不取 View，供注入连接卡用）。 */
    static Object createTileRecordOnly(ClassLoader cl, Object host, String spec) {
        try {
            Method createTile = findMethod(host.getClass(), "createTile",
                    String.class, boolean.class);
            Method createRecord = findMethod(host.getClass(), "createTileRecord",
                    Class.forName("com.vivo.systemuiplugin.android.systemui.qs.VivoQSTile",
                            false, cl));
            if (createTile == null || createRecord == null) return null;
            Object tile = createTile.invoke(host, spec, false);
            if (tile == null) return null;
            // 小圆点样式
            Class<?> modelCls = Class.forName(CLS_MODEL, false, cl);
            Class<?> sizeCls = Class.forName(CLS_SIZE, false, cl);
            Class<?> typeCls = Class.forName(CLS_TYPE, false, cl);
            Object size = enumValue(sizeCls, "1x1_CONNECT_GROUP_ITEM");
            if (size == null) size = enumValue(sizeCls, "1x1");
            Object type = Enum.valueOf(typeCls.asSubclass(Enum.class),
                    "CONNECT_GROUP_ITEM");
            if (size != null) {
                Object model = modelCls.getConstructor(
                        Class.forName(CLS_TYPE, false, cl),
                        Class.forName(CLS_SIZE, false, cl)).newInstance(type, size);
                Method setModel = null;
                for (Method m : tile.getClass().getMethods()) {
                    if (!m.getName().equals("setVivoQSModel")) continue;
                    if (m.getParameterCount() == 1
                            && m.getParameterTypes()[0].isAssignableFrom(modelCls)) {
                        setModel = m;
                        break;
                    }
                }
                if (setModel != null) {
                    setModel.setAccessible(true);
                    setModel.invoke(tile, model);
                }
            }
            Object record = createRecord.invoke(host, tile);
            if (record != null) {
                synchronized (sRecords) {
                    sRecords.add(record);
                }
            }
            return record;
        } catch (Throwable t) {
            mark("nativetiles-reconly-err-" + t.getClass().getSimpleName());
            return null;
        }
    }

    /** 清空 overlay 的 spec 去重记录（每次打开菜单前调用）。 */
    static void resetOverlaySpecs() {
        sOverlaySpecs.clear();
        mark("nativetiles-overlay-specs-reset");
    }

    /** 供外部（HubOverlay）取 host 对象。 */
    static Object host(ClassLoader cl) {
        Object h = sHost;
        if (h == null) h = obtainHost(cl);
        return h;
    }

    /**
     * 供外部创建单个系统磁贴 View。
     * 与 build() 走完全相同的路径（createTile + createTileRecord），
     * 拿到的是系统原生组件。
     */
    /** 已创建过的 spec（防止同一 spec 建两次导致系统 tile 状态被破坏）。 */
    private static final java.util.HashSet<String> sOverlaySpecs =
            new java.util.HashSet<String>();

    static View createTileView(Context ctx, ClassLoader cl, Object host,
                               String spec, String sizeName) {
        return createTileView(ctx, cl, host, spec, sizeName, 0, 0);
    }

    static View createTileView(Context ctx, ClassLoader cl, Object host,
                               String spec, String sizeName,
                               int targetW, int targetH) {
        // ⚠ createTile 对同一 spec 返回同一个 tile 对象（系统内缓存），
        //   重复 createTileRecord 会破坏该 tile 的状态 → ANR。
        //   实测：1 个磁贴正常，2 个就 ANR → 就是这个问题。
        if (!sOverlaySpecs.add(spec)) {
            mark("nativetiles-dup-" + spec);
            return null;
        }
        try {
            Method createTile = findMethod(host.getClass(), "createTile",
                    String.class, boolean.class);
            Method createRecord = findMethod(host.getClass(), "createTileRecord",
                    Class.forName("com.vivo.systemuiplugin.android.systemui.qs.VivoQSTile",
                            false, cl));
            if (createTile == null || createRecord == null) {
                mark("nativetiles-no-method");
                return null;
            }
            Class<?> modelCls = Class.forName(CLS_MODEL, false, cl);
            Class<?> sizeCls = Class.forName(CLS_SIZE, false, cl);
            Class<?> typeCls = Class.forName(CLS_TYPE, false, cl);
            Object type = Enum.valueOf(typeCls.asSubclass(Enum.class), TILE_TYPE);
            View tv = createOne(ctx, cl, host, createTile, createRecord,
                    modelCls, sizeCls, type, spec, sizeName);
            // ⚠ 脱离连接组容器后，系统磁贴内部的 lp=0 会把背板/图标
            //   压成 0x0（见 /sdcard/tile_tree_wifi.txt 实证）。
            //   这里把它们撑开，磁贴才能真正铺满占位矩形。
            if (tv != null) {
                try {
                    // 目标尺寸由 HubOverlay 传进来（占位矩形的真实像素）
                    stretchInnerViews(tv, targetW, targetH);
                } catch (Throwable t) {
                    mark("nativetiles-stretch-err");
                }
            }
            return tv;
        } catch (Throwable t) {
            mark("nativetiles-ctv-err-" + t.getClass().getSimpleName());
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
        synchronized (sPreTiles) {
            sPreTiles.clear();
        }
        mark("nativetiles-destroyed-" + ok + "-" + fail);
    }

    static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
