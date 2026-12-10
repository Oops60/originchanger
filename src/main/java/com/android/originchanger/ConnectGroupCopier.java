package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;

/**
 * 连接区样式复制器（2026-12-09）—— 每个 2x2 磁贴都是一张 connect_group 大卡，
 * 卡内只显示 1 个圆图标，其余隐藏。
 *
 * ══════════════════════════════════════════════════════════════
 * 需求
 * ══════════════════════════════════════════════════════════════
 *  「复制连接区，但是隐藏其他图标」
 *  → 每张 2x2 卡片的样式完全等同一级菜单的连接区（玻璃大卡 + 圆图标 +
 *    文字标签 + 点击反馈），但只保留一个对应的圆图标。
 *
 * ══════════════════════════════════════════════════════════════
 * 依据（反编译实证）
 * ══════════════════════════════════════════════════════════════
 *  VivoSuperQSConnectGroupTileViewImpl 有三个**公有** FrameLayout 字段：
 *      第 73 行  public FrameLayout blContainer;    // 左下
 *      第 74 行  public FrameLayout brContainer;    // 右下
 *      第 77 行  public FrameLayout topContainer;   // 顶部（占一整行）
 *
 *  布局 vivo_super_qs_tile_connect_layout.xml：
 *      top_group_content
 *        ├─ top_container      ← 圆图标 0
 *        └─ top_label
 *      divider
 *      bottom_layout
 *        ├─ bl_container       ← 圆图标 1
 *        └─ br_container       ← 圆图标 2
 *
 *  getTileContainerByIndex(int i)（第 280-306 行）：
 *      i==0 → topContainer / i==1 → blContainer / i==2 → brContainer / else null
 *
 *  所以：**一张 connect_group 卡最多 3 个圆图标**。
 *  只保留 1 个 → 把另外两个容器的 GONE 掉即可。
 * ══════════════════════════════════════════════════════════════
 */
final class ConnectGroupCopier {

    /** 所有被我们改动过的 View 及其原始可见性（关闭时恢复）。 */
    private static final java.util.LinkedHashMap<View, Integer> sSavedVis =
            new java.util.LinkedHashMap<>();

    /** 所有被我们改过 bgShape 的 params 及其原始尺寸（关闭时恢复）。 */
    private static final java.util.LinkedHashMap<Object, int[]> sSavedShape =
            new java.util.LinkedHashMap<>();

    private static void saveVis(View v) {
        synchronized (sSavedVis) {
            if (!sSavedVis.containsKey(v)) {
                sSavedVis.put(v, v.getVisibility());
            }
        }
    }

    private static void setVis(View v, int vis) {
        saveVis(v);
        v.setVisibility(vis);
    }

    private static void saveShape(Object shape) {
        synchronized (sSavedShape) {
            if (!sSavedShape.containsKey(shape)) {
                int w = 0, h = 0, r = 0;
                try {
                    java.lang.reflect.Field f;
                    f = shape.getClass().getDeclaredField("mBgWidth");
                    f.setAccessible(true);
                    w = f.getInt(shape);
                    f = shape.getClass().getDeclaredField("mBgHeight");
                    f.setAccessible(true);
                    h = f.getInt(shape);
                    f = shape.getClass().getDeclaredField("mBgClipRadius");
                    f.setAccessible(true);
                    r = f.getInt(shape);
                } catch (Throwable ignored) {
                }
                sSavedShape.put(shape, new int[]{w, h, r});
            }
        }
    }

    /** 关闭二级菜单时调用：把所有改动恢复原样。 */
    static void restoreAll() {
        synchronized (sSavedVis) {
            for (java.util.Map.Entry<View, Integer> e : sSavedVis.entrySet()) {
                try {
                    e.getKey().setVisibility(e.getValue());
                } catch (Throwable ignored) {
                }
            }
            sSavedVis.clear();
        }
        synchronized (sSavedShape) {
            for (java.util.Map.Entry<Object, int[]> e : sSavedShape.entrySet()) {
                try {
                    Object shape = e.getKey();
                    int[] v = e.getValue();
                    setInt(shape, "mBgWidth", v[0]);
                    setInt(shape, "mBgHeight", v[1]);
                    setInt(shape, "mBgClipRadius", v[2]);
                    // 让系统重新按原尺寸布局
                    TileBgSizeFix.registerOnce(
                            sParamsOf(shape), v[0] > 0 ? v[0] : 1, v[1] > 0 ? v[1] : 1);
                } catch (Throwable ignored) {
                }
            }
            sSavedShape.clear();
        }
        mark("cgcopy-restored");
    }

    /** 反向找 shape 所属的 params（不做强引用缓存，直接置空即可）。 */
    private static Object sParamsOf(Object shape) {
        return null;
    }

    private static final String CLS_CONNECT_GROUP =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl";

    private ConnectGroupCopier() {
    }

    private static void mark(String n) {
        try {
            CcGroupExpand.debugMarkStatic(n);
        } catch (Throwable ignored) {
        }
    }

    private static Object getField(Object o, String n) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(n);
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

    /**
     * 保留指定槽位的圆图标，隐藏其余两个。
     *
     * @param tileView   connect_group 磁贴 View
     * @param keepIndex  0=顶部 / 1=左下 / 2=右下
     * @param labelText  顶部标签文字（给被保留的图标配说明），可为 null
     */
    /** 延迟重复隐藏（系统 updateChildTiles 会在稍后重新填充容器）。 */
    static void keepOnlyDelayed(final View tileView, final int keepIndex,
                                final String label, long delayMs) {
        tileView.postDelayed(new Runnable() {
            @Override
            public void run() {
                keepOnly(tileView, keepIndex, label);
            }
        }, delayMs);
    }

    /**
     * 检查某个 View 是否属于我们自己的 overlay（父链里有 overlay 根节点）。
     * 防止误改一级菜单的 connect_group —— 它与我们的是**同一个实例**。
     */
    private static boolean belongsToOverlay(View v) {
        android.view.ViewParent p = v.getParent();
        int depth = 0;
        while (p != null && depth < 40) {
            if (p instanceof View) {
                View pv = (View) p;
                Object tag = pv.getTag();
                if ("huboverlay-root".equals(tag)) return true;
            }
            p = p.getParent();
            depth++;
        }
        return false;
    }

    static void keepOnly(View tileView, int keepIndex, String labelText) {
        try {
            // ⚠ 安全阀：只改属于我们 overlay 的卡片，绝不碰一级菜单
            if (!belongsToOverlay(tileView)) {
                mark("cgcopy-skip-foreign");
                return;
            }
            // 诊断：记录卡片身份 + 三个容器的 identityHashCode，
            // 多次创建若出现相同值，说明容器是共享的。
            StringBuilder idb = new StringBuilder();
            idb.append("card=").append(System.identityHashCode(tileView));
            for (String fn : new String[]{"topContainer", "blContainer", "brContainer"}) {
                Object cv = getField(tileView, fn);
                idb.append(" ").append(fn).append("=")
                   .append(cv == null ? "null" : String.valueOf(System.identityHashCode(cv)));
            }
            mark("cgcopy-ids-" + idb);
            String[] fields = {"topContainer", "blContainer", "brContainer"};
            int hidden = 0;
            for (int i = 0; i < fields.length; i++) {
                Object v = getField(tileView, fields[i]);
                if (!(v instanceof View)) continue;
                View c = (View) v;
                if (i == keepIndex) {
                    setVis(c, View.VISIBLE);
                } else {
                    // ⚠ 用 INVISIBLE 而不是 GONE：
                    //   GONE 会让父布局重新测量，取掉卡片的高度基准，
                    //   导致整张卡塌成 0 高、背板不绘制。
                    setVis(c, View.INVISIBLE);
                    hidden++;
                }
            }
            // ══════════════════════════════════════════════════════
            // 关键（2026-12-09 dump 实证）
            // ══════════════════════════════════════════════════════
            //  top_group_content (id 0x770b08ed) 里其实有 3 个 FrameLayout：
            //      0  FrameLayout id=0x770b08ec   ← 这是 topContainer
            //      1  VivoQSLabelTextView
            //      2  FrameLayout id=0xffffffff   ← 幽灵容器（无 id）
            //      3  FrameLayout id=0xffffffff   ← 幽灵容器（无 id）
            //  blContainer/brContainer 字段指向 bottom_layout 里的两个
            //  (id 0x770b00fc / 0x770b0129)，也已隐藏。
            //
            //  但 top_group_content 里那 2 个无 id 的 FrameLayout 仍在
            //  VISIBLE 状态 → 屏幕上多出圆图标。
            //  它们才是「隐藏其他图标」真正要处理的对象。
            Object iconFrame2 = getField(tileView, "iconFrame");
            if (iconFrame2 instanceof ViewGroup) {
                ViewGroup frame = (ViewGroup) iconFrame2;
                // iconFrame
                //   0 VivoEffectSimpleView
                //   1 VivoEffectRelativeLayout       ← 卡片布局
                //       0 RelativeLayout 0x770b08ed  ← top_group_content（横向 3 个格）
                //           0 FrameLayout 0x770b08ec  ← topContainer
                //           2 FrameLayout 无 id       ← 幽灵
                //           3 FrameLayout 无 id       ← 幽灵
                //       2 FrameLayout 0x770b0119      ← bottom_layout
                for (int i = 0; i < frame.getChildCount(); i++) {
                    View lvl1 = frame.getChildAt(i);
                    if (!(lvl1 instanceof ViewGroup)) continue;
                    ViewGroup g1 = (ViewGroup) lvl1;
                    for (int j = 0; j < g1.getChildCount(); j++) {
                        View lvl2 = g1.getChildAt(j);
                        if (!(lvl2 instanceof ViewGroup)) continue;
                        ViewGroup g2 = (ViewGroup) lvl2;
                        int g2id = g2.getId();
                        // 只处理 top_group_content（0x770b08ed）
                        if (g2id != 0x770b08ed) continue;
                        for (int k = 0; k < g2.getChildCount(); k++) {
                            View sub = g2.getChildAt(k);
                            if (!(sub instanceof android.view.ViewGroup)) continue;
                            if (sub instanceof android.widget.TextView) continue;
                            int id = sub.getId();
                            // 只保留对应槽位的容器，其余全隐藏。
                            // top_group_content 里 3 个 FrameLayout 的顺序
                            // 就是槽位 0/1/2（第 0 个有 id 0x770b08ec）。
                            boolean isKept = (k == keepIndex);
                            if (!isKept) {
                                sub.setVisibility(View.INVISIBLE);
                                hidden++;
                            }
                        }
                        mark("cgcopy-topgroup-hidden-" + keepIndex);
                    }
                }
            }
            // 顶部标签：不保留 top 时也要处理，避免空标签占位
            Object topLabel = getField(tileView, "topLabel");
            if (topLabel instanceof android.widget.TextView) {
                android.widget.TextView tv = (android.widget.TextView) topLabel;
                if (labelText != null) {
                    tv.setText(labelText);
                    setVis(tv, View.VISIBLE);
                } else {
                    setVis(tv, View.GONE);
                }
            }
            // 分隔线：只有一个图标时不需要分隔线
            Object divider = getField(tileView, "dividerView");
            if (divider instanceof View) {
                setVis((View) divider, View.GONE);
            }
            mark("cgcopy-keep" + keepIndex + "-hidden" + hidden);
        } catch (Throwable t) {
            mark("cgcopy-err-" + t.getClass().getSimpleName());
        }
    }

    /**
     * 把自定义 TileRecord 塞进连接卡的指定槽位。
     *
     * VivoSuperQSConnectGroupTileViewImpl 里两个方法都是 public：
     *   第 202 行  public final void addChildTileView(TileRecord, int)
     *   第 280 行  public final FrameLayout getTileContainerByIndex(int)
     * 所以可以先把 slot 里原有的磁贴清掉，再放入我们自己的 TileRecord。
     *
     * @return true 成功
     */
    static boolean injectTile(View connectCard, Object tileRecord, int index) {
        try {
            // 1) 清空该槽位原有内容
            Method getContainer = connectCard.getClass()
                    .getMethod("getTileContainerByIndex", int.class);
            getContainer.setAccessible(true);
            Object c = getContainer.invoke(connectCard, index);
            if (c instanceof ViewGroup) {
                ((ViewGroup) c).removeAllViews();
            }
            // 2) 放入新磁贴
            Method add = null;
            for (Method m : connectCard.getClass().getMethods()) {
                if (!m.getName().equals("addChildTileView")) continue;
                if (m.getParameterCount() != 2) continue;
                if (m.getParameterTypes()[1] != int.class) continue;
                add = m;
                break;
            }
            if (add == null) {
                mark("cgcopy-no-addmethod");
                return false;
            }
            add.setAccessible(true);
            add.invoke(connectCard, tileRecord, index);
            mark("cgcopy-injected-" + index);
            return true;
        } catch (Throwable t) {
            mark("cgcopy-inject-err-" + t.getClass().getSimpleName());
            return false;
        }
    }

    /** 让 connect_group 卡片内部内容填充到整个卡片。 */
    static void fillCard(View tileView, int w, int h) {
        try {
            // 1) 磁贴自身尺寸
            ViewGroup.LayoutParams own = tileView.getLayoutParams();
            if (own != null) {
                own.width = w;
                own.height = h;
                tileView.setLayoutParams(own);
            }
            tileView.setMinimumWidth(w);
            tileView.setMinimumHeight(h);
            // 2) iconFrame 撑满
            Object iconFrame = getField(tileView, "iconFrame");
            if (iconFrame instanceof View) {
                View f = (View) iconFrame;
                ViewGroup.LayoutParams lp = f.getLayoutParams();
                if (lp != null) {
                    lp.width = w;
                    lp.height = h;
                    f.setLayoutParams(lp);
                }
            }
            // 3) 背板（bgView）撑满
            Object bg = getField(tileView, "bgView");
            if (bg instanceof View) {
                View b = (View) bg;
                ViewGroup.LayoutParams lp = b.getLayoutParams();
                if (lp != null) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                    b.setLayoutParams(lp);
                }
            }
            // 4) 把 bgShape 尺寸设成卡片尺寸，并登记到 TileBgSizeFix，
            //    否则系统下一次 copyFromState 会把它改回 249（1x1）。
            Object params = getField(tileView, "params");
            if (params != null) {
                Object shape = getField(params, "mQSTileBgShapeParams");
                if (shape != null) {
                    saveShape(shape);
                    setInt(shape, "mBgWidth", w);
                    setInt(shape, "mBgHeight", h);
                    setInt(shape, "mBgClipRadius", Math.min(w, h) / 8);
                }
                // ⚠ 用一次性登记，不用永久 register：
                //   createTile("connect_group") 是系统缓存实例，
                //   永久登记会连带改掉一级菜单的 connect_group，
                //   造成边缘残留和描边错位。
                TileBgSizeFix.registerOnce(params, w, h);
            }
            // 诊断：dump 卡片内部实际尺寸和可见性
            StringBuilder sb = new StringBuilder();
            sb.append("card=").append(tileView.getWidth()).append("x")
              .append(tileView.getHeight()).append("\n");
            if (iconFrame instanceof View) {
                View f = (View) iconFrame;
                sb.append("iconFrame=").append(f.getWidth()).append("x")
                  .append(f.getHeight()).append(" vis=").append(f.getVisibility())
                  .append(" lp=").append(f.getLayoutParams() == null ? "null"
                        : f.getLayoutParams().width + "x" + f.getLayoutParams().height)
                  .append("\n");
                if (f instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) f;
                    for (int i = 0; i < g.getChildCount(); i++) {
                        View ch = g.getChildAt(i);
                        sb.append("  child").append(i).append(" ")
                          .append(ch.getClass().getSimpleName())
                          .append(" ").append(ch.getWidth()).append("x").append(ch.getHeight())
                          .append(" vis=").append(ch.getVisibility()).append("\n");
                    }
                }
            }
            Object bgv = getField(tileView, "bgView");
            if (bgv instanceof View) {
                View b = (View) bgv;
                sb.append("bgView=").append(b.getClass().getSimpleName())
                  .append(" ").append(b.getWidth()).append("x").append(b.getHeight())
                  .append(" vis=").append(b.getVisibility()).append("\n");
                if (b.getParent() instanceof View) {
                    View pv = (View) b.getParent();
                    sb.append("bgView.parent=").append(pv.getClass().getSimpleName())
                      .append(" ").append(pv.getWidth()).append("x").append(pv.getHeight())
                      .append("\n");
                }
            }
            CcGroupExpand.writeFileStatic("/sdcard/cgcopy_diag.txt", sb.toString());
            mark("cgcopy-filled-" + w + "x" + h);
        } catch (Throwable t) {
            mark("cgcopy-fill-err-" + t.getClass().getSimpleName());
        }
    }

    /** 布局后 dump 卡片真实状态。 */
    static void dumpState(View card, String spec) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== ").append(spec).append(" ===\n");
        sb.append("card ").append(card.getWidth()).append("x").append(card.getHeight())
          .append(" vis=").append(card.getVisibility()).append("\n");
        Object iconFrame = getField(card, "iconFrame");
        if (iconFrame instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) iconFrame;
            sb.append("iconFrame ").append(g.getWidth()).append("x").append(g.getHeight())
              .append(" vis=").append(g.getVisibility()).append("\n");
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                sb.append("  ").append(i).append(" ").append(c.getClass().getSimpleName())
                  .append(" ").append(c.getWidth()).append("x").append(c.getHeight())
                  .append(" vis=").append(c.getVisibility())
                  .append(" id=0x").append(Integer.toHexString(c.getId())).append("\n");
                if (c instanceof ViewGroup) {
                    ViewGroup gg = (ViewGroup) c;
                    for (int j = 0; j < gg.getChildCount(); j++) {
                        View gc = gg.getChildAt(j);
                        sb.append("      ").append(j).append(" ")
                          .append(gc.getClass().getSimpleName())
                          .append(" ").append(gc.getWidth()).append("x").append(gc.getHeight())
                          .append(" vis=").append(gc.getVisibility())
                          .append(" id=0x").append(Integer.toHexString(gc.getId())).append("\n");
                        if (gc instanceof ViewGroup) {
                            ViewGroup g3 = (ViewGroup) gc;
                            for (int k = 0; k < g3.getChildCount(); k++) {
                                View gk = g3.getChildAt(k);
                                sb.append("          ").append(k).append(" ")
                                  .append(gk.getClass().getSimpleName())
                                  .append(" ").append(gk.getWidth()).append("x").append(gk.getHeight())
                                  .append(" vis=").append(gk.getVisibility())
                                  .append(" id=0x").append(Integer.toHexString(gk.getId()))
                                  .append("\n");
                            }
                        }
                    }
                }
            }
        }
        Object bg = getField(card, "bgView");
        if (bg instanceof View) {
            View b = (View) bg;
            sb.append("bgView ").append(b.getWidth()).append("x").append(b.getHeight())
              .append(" vis=").append(b.getVisibility())
              .append(" alpha=").append(b.getAlpha()).append("\n");
        }
        for (String f : new String[]{"topContainer", "blContainer", "brContainer"}) {
            Object v = getField(card, f);
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                sb.append(f).append(" ").append(g.getWidth()).append("x").append(g.getHeight())
                  .append(" vis=").append(g.getVisibility())
                  .append(" children=").append(g.getChildCount()).append("\n");
                for (int i = 0; i < g.getChildCount(); i++) {
                    View ch = g.getChildAt(i);
                    sb.append("    ").append(ch.getClass().getSimpleName())
                      .append(" ").append(ch.getWidth()).append("x").append(ch.getHeight())
                      .append(" vis=").append(ch.getVisibility()).append("\n");
                }
            }
        }
        CcGroupExpand.writeFileStatic("/sdcard/cgcopy_" + spec + ".txt", sb.toString());
    }

    private static void setInt(Object o, String name, int v) {
        if (o == null) return;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.setInt(o, v);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }
}
