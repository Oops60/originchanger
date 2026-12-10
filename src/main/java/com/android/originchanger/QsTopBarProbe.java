package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.List;

/**
 * QS 面板顶部结构探测器（只读，不改任何东西）。
 *
 * ══════════════════════════════════════════════════════════════
 * 目的
 * ══════════════════════════════════════════════════════════════
 *   用户要「仿 iOS，把设置和编辑两个按钮放到顶部左右两边」。
 *   动手画之前必须先搞清楚：
 *     1. 整个下拉面板的 View 根是谁、层级怎么排
 *     2. 顶部区域现在有没有「设置」「编辑」按钮（多半本来就有，
 *        只是位置/样式不是 iOS 那种）
 *     3. 有没有合适的位置可以叠放两个自绘按钮
 *
 *   所以这里从 connect_group 往上爬到 root，把每一层的
 *   「类名 / id 名 / 坐标 / 尺寸 / 子 View 数」全部落盘，
 *   并把整棵树里带文字的叶子 View 也列出来（找"设置""编辑"）。
 *
 * ══════════════════════════════════════════════════════════════
 * 输出
 * ══════════════════════════════════════════════════════════════
 *   /sdcard/qs_topbar_probe.txt
 *   /data/user_de/0/com.android.systemui/batteryhollow/groupexpand.topbar-probed.mark
 */
final class QsTopBarProbe {

    private static final String OUT = "/sdcard/qs_topbar_probe.txt";
    private static boolean sProbed;

    private QsTopBarProbe() {}

    /**
     * 从连接组 View 往上爬，dump 到窗口根。
     *
     * 必须在 layout 之后调用（尺寸才有效）。
     */
    static void probe(final View groupView) {
        if (sProbed || groupView == null) return;
        sProbed = true;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("density=").append(groupView.getResources()
                    .getDisplayMetrics().density).append('\n');

            // ── 1) 从 groupView 往上爬到根
            sb.append("\n=== 祖先链（从下往上）===\n");
            int depth = 0;
            for (View v = groupView; v != null && depth < 24; depth++) {
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                sb.append('[').append(depth).append("] ")
                  .append(v.getClass().getName())
                  .append(" id=").append(idName(v))
                  .append(" vis=").append(v.getVisibility())
                  .append(" xy=").append(v.getX()).append(',').append(v.getY())
                  .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
                  .append(" lp=").append(lp == null ? "null"
                        : (lp.width + "x" + lp.height))
                  .append('\n');
                Object p = v.getParent();
                v = (p instanceof View) ? (View) p : null;
            }

            // ── 2) 从根往下广搜，找顶部区域
            View root = groupView;
            while (root.getParent() instanceof View) {
                root = (View) root.getParent();
            }
            sb.append("\n=== root 子树概览（前 3 层）===\n");
            dumpTree(root, sb, 0, 3);

            // ── 3) 找带文字「设置 / 编辑 / 齿轮」的 View
            sb.append("\n=== 文字里含 设置/编辑/自定义/齿轮 的 View ===\n");
            findText(root, sb, 0, 0);

            // ── 4) 重点：QS 顶部条（super_qs_header）完整子树
            //    两个按钮就在 qs_footer_actions_container 里，需要看它们的
            //    LayoutParams（水平 LinearLayout 要紧挨着排 → 要改成左右分列）
            sb.append("\n=== super_qs_header 子树（含 LayoutParams）===\n");
            View header = findByIdName(root, "super_qs_header", 0);
            if (header != null) {
                dumpWithLp(header, sb, 0, 12);
                View actions = findByIdName(root, "qs_footer_actions_container", 0);
                if (actions != null) {
                    sb.append("\n--- qs_footer_actions_container 详情 ---\n");
                    sb.append("cls=").append(actions.getClass().getName())
                      .append(" wh=").append(actions.getWidth())
                      .append('x').append(actions.getHeight())
                      .append(" xy=").append(actions.getX()).append(',').append(actions.getY())
                      .append('\n');
                    if (actions instanceof ViewGroup) {
                        ViewGroup g = (ViewGroup) actions;
                        for (int i = 0; i < g.getChildCount(); i++) {
                            View c = g.getChildAt(i);
                            sb.append("  [").append(i).append("] ")
                              .append(c.getClass().getSimpleName())
                              .append(" id=").append(idName(c))
                              .append(" wh=").append(c.getWidth()).append('x').append(c.getHeight())
                              .append(" xy=").append(c.getX()).append(',').append(c.getY())
                              .append(" lp=").append(lpDesc(c.getLayoutParams()))
                              .append('\n');
                        }
                    }
                }
            } else {
                sb.append("(没找到 super_qs_header)\n");
            }

            // ── 5) 顶部状态栏那条 + header 的坐标关系
            //     用户要「信号/电池那一栏下移，给上面腾位置」，先量准它们的位置
            sb.append("\n=== 顶部状态栏 & header 坐标 ===\n");
            String[] ids = {
                    "vivo_qs_status_container", "super_qs_header", "qs_header_inner",
                    "qs_footer_actions_container", "vivo_icon_setting", "vivo_icon_edit",
                    "rv_container", "vivo_super_qs_container", "content_container"
            };
            for (String sid : ids) {
                View v = findByIdName(root, sid, 0);
                if (v == null) {
                    sb.append("  ").append(sid).append(" = (未找到)\n");
                    continue;
                }
                int[] screen = new int[2];
                v.getLocationOnScreen(screen);
                sb.append("  ").append(sid)
                  .append(" cls=").append(v.getClass().getSimpleName())
                  .append(" screen=").append(screen[0]).append(',').append(screen[1])
                  .append(" xy=").append((int) v.getX()).append(',').append((int) v.getY())
                  .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
                  .append(" pad=").append(v.getPaddingLeft()).append(',')
                  .append(v.getPaddingTop()).append(',')
                  .append(v.getPaddingRight()).append(',')
                  .append(v.getPaddingBottom())
                  .append(" lp=").append(lpDesc(v.getLayoutParams()))
                  .append('\n');
            }

            CcGroupExpand.writeFileStatic(OUT, sb.toString());
            CcGroupExpand.debugMarkStatic("topbar-probed");

            // 稳定态再抓一次坐标（首次 dump 常撞在展开动画中间，y 是负的）
            final View rootFinal = root;
            root.postDelayed(new Runnable() {
                public void run() {
                    try {
                        writeStableGeometry(rootFinal);
                    } catch (Throwable ignored) {
                    }
                }
            }, 1200L);
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("topbar-probe-fail");
        }
    }

    /** 面板完全展开后再量一次：QS header 和系统状态栏的真实坐标。 */
    private static void writeStableGeometry(View root) {
        StringBuilder sb = new StringBuilder("=== 稳定态几何（展开动画结束后 1.2s）===\n");
        String[] ids = {
                "super_qs_header", "qs_header_inner", "qs_footer_actions_container",
                "vivo_icon_setting", "vivo_icon_edit", "rv_container",
                "vivo_super_qs_container", "legacy_window_root"
        };
        for (String sid : ids) {
            View v = findByIdName(root, sid, 0);
            if (v == null) {
                sb.append("  ").append(sid).append(" = (未找到)\n");
                continue;
            }
            int[] s = new int[2];
            v.getLocationOnScreen(s);
            sb.append("  ").append(sid)
              .append(" screen=").append(s[0]).append(',').append(s[1])
              .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
              .append(" lp=").append(lpDesc(v.getLayoutParams()))
              .append('\n');
        }

        // 系统状态栏（信号/电池那一排）：是独立窗口里的 View，不在 QS 树内
        sb.append("\n--- 跨窗口查找状态栏类视图 ---\n");
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field inst = wmg.getDeclaredField("sDefaultWindowManager");
            inst.setAccessible(true);
            Object global = inst.get(null);
            java.lang.reflect.Field fm = wmg.getDeclaredField("mViews");
            fm.setAccessible(true);
            Object views = fm.get(global);
            if (views instanceof java.util.List) {
                synchronized (views) {
                    for (Object o : (java.util.List<?>) views) {
                        if (!(o instanceof View)) continue;
                        View w = (View) o;
                        String cn = w.getClass().getName();
                        if (cn.contains("StatusBar") || cn.contains("Shade")) {
                            int[] s = new int[2];
                            w.getLocationOnScreen(s);
                            sb.append("  window ").append(cn)
                              .append(" screen=").append(s[0]).append(',').append(s[1])
                              .append(" wh=").append(w.getWidth()).append('x').append(w.getHeight())
                              .append('\n');
                            dumpWithLp(w, sb, 1, 3);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            sb.append("  跨窗口查找失败: ").append(t).append('\n');
        }

        // 在 QS 树里找所有「含状态栏语义」的 View（vivo 的 QS 状态栏未必用那个 id）
        sb.append("\n--- QS 树内含 Status 语义的 View ---\n");
        findStatusLike(root, sb, 0, 0);

        // ── 6) 隐私/前台服务提示（LiquidOS 叫 split_qs_privacy_and_service，
        //      本机 SystemUI.apk 里实际是 split_front_service 那一套 id）
        //      ⚠ 这些 View 默认 alpha=0、平时不显示，必须在相机/麦克风被占用时
        //        才会出现。所以这里除了一次性查找，还挂一个延迟复查。
        sb.append("\n=== 隐私/前台服务相关 View ===\n");
        dumpServiceViews(root, sb);


        // 稳定态再查一次隐私 View（动画结束后它们才真正 inflate/显示）
        sb.append("\n=== 稳定态隐私/前台服务 View ===\n");
        dumpServiceViews(root, sb);

        CcGroupExpand.writeFileStatic("/sdcard/qs_topbar_geom.txt", sb.toString());
        CcGroupExpand.debugMarkStatic("topbar-geom-written");
    }

    /** 按 id 名找 View（全树广搜）。 */
    private static View findByIdName(View root, String idName, int depth) {
        return findById(root, idName, depth);
    }

    /**
     * 输出隐私/前台服务相关 View 的位置、父容器链。
     *
     * 这些 View 平时 alpha=0 且可能还没 inflate，所以要重复调用几次
     * （由调用方在多个时机触发）。
     */
    static void dumpServiceViews(View root, StringBuilder sb) {
        String[] svcIds = {
                "split_front_service", "split_front_service_image",
                "front_service_text", "front_service_image",
                "front_service_arrow", "front_service_content",
                "split_qs_privacy_and_service", "vivo_front_service_background",
                "privacy_front_service_line_image", "split_line",
                "vivo_qs_status_container", "vivo_split_qs_status_icons_container"
        };
        for (String sid : svcIds) {
            View v = findByIdName(root, sid, 0);
            if (v == null) {
                sb.append("  ").append(sid).append(" = (未找到)\n");
                continue;
            }
            int[] sc = new int[2];
            v.getLocationOnScreen(sc);
            sb.append("  ").append(sid)
              .append(" cls=").append(v.getClass().getSimpleName())
              .append(" screen=").append(sc[0]).append(',').append(sc[1])
              .append(" xy=").append((int) v.getX()).append(',').append((int) v.getY())
              .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
              .append(" vis=").append(v.getVisibility())
              .append(" alpha=").append(v.getAlpha())
              .append(" lp=").append(lpDesc(v.getLayoutParams()));
            if (v instanceof TextView) {
                sb.append(" text=\"").append(((TextView) v).getText()).append('"');
            }
            sb.append('\n');
            // 父容器链：确认它挂在哪一层、兄弟是谁
            StringBuilder ps = new StringBuilder("     parents:");
            View pp = v;
            for (int i = 0; i < 6; i++) {
                Object par = pp.getParent();
                if (!(par instanceof View)) break;
                pp = (View) par;
                ps.append(" <").append(pp.getClass().getSimpleName())
                  .append('(').append(idName(pp)).append(")>");
            }
            sb.append(ps).append('\n');
            // 直接父容器的全部子 View（看清它和状态栏是不是兄弟）
            Object par = v.getParent();
            if (par instanceof ViewGroup) {
                ViewGroup pg = (ViewGroup) par;
                sb.append("     siblings of parent (").append(pg.getChildCount()).append("):\n");
                for (int i = 0; i < pg.getChildCount(); i++) {
                    View c = pg.getChildAt(i);
                    sb.append("       [").append(i).append("] ")
                      .append(c.getClass().getSimpleName())
                      .append(' ').append(idName(c))
                      .append(" vis=").append(c.getVisibility())
                      .append(" alpha=").append(c.getAlpha())
                      .append(" wh=").append(c.getWidth()).append('x').append(c.getHeight())
                      .append('\n');
                }
            }
        }
    }

    /**
     * 找「像状态栏」的 View：类名/id 含 status，或者直接装着信号/电池图标。
     *
     * 只打印前几层，避免刷屏；目的是定位「信号、电池那一栏」到底是谁。
     */
    private static void findStatusLike(View v, StringBuilder sb, int depth, int hits) {
        if (v == null || depth > 30 || hits > 25) return;
        String cn = v.getClass().getName();
        String idn = rawIdName(v);
        boolean statusish = cn.toLowerCase().contains("status")
                || (idn != null && idn.toLowerCase().contains("status"));
        if (statusish) {
            int[] s = new int[2];
            v.getLocationOnScreen(s);
            sb.append("  ").append(v.getClass().getSimpleName())
              .append(" id=").append(idName(v))
              .append(" screen=").append(s[0]).append(',').append(s[1])
              .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
              .append(" vis=").append(v.getVisibility())
              .append(" lp=").append(lpDesc(v.getLayoutParams()))
              .append('\n');
            hits++;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                findStatusLike(g.getChildAt(i), sb, depth + 1, hits);
            }
        }
    }

    private static View findById(View v, String idName, int depth) {
        if (depth > 40) return null;
        if (idName.equals(rawIdName(v))) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findById(g.getChildAt(i), idName, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 只取 id 的资源名（不含 0x 前缀）。 */
    private static String rawIdName(View v) {
        int id = v.getId();
        if (id == View.NO_ID) return null;
        try {
            String name = v.getResources().getResourceName(id);
            if (name == null) return null;
            int slash = name.indexOf('/');
            return slash >= 0 ? name.substring(slash + 1) : name;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String lpDesc(ViewGroup.LayoutParams lp) {
        if (lp == null) return "null";
        StringBuilder sb = new StringBuilder(lp.getClass().getSimpleName())
                .append('(').append(lp.width).append('x').append(lp.height).append(')');
        if (lp instanceof android.widget.LinearLayout.LayoutParams) {
            android.widget.LinearLayout.LayoutParams l =
                    (android.widget.LinearLayout.LayoutParams) lp;
            sb.append(" weight=").append(l.weight)
              .append(" gravity=").append(l.gravity)
              .append(" ml=").append(l.leftMargin).append(" mr=").append(l.rightMargin);
        } else if (lp instanceof android.widget.RelativeLayout.LayoutParams) {
            android.widget.RelativeLayout.LayoutParams r =
                    (android.widget.RelativeLayout.LayoutParams) lp;
            sb.append(" rules=");
            for (int i = 0; i < r.getRules().length; i++) {
                if (r.getRules()[i] != 0) {
                    sb.append(i).append(',').append(r.getRules()[i]).append(' ');
                }
            }
        }
        return sb.toString();
    }

    /** dump 子树，重点带 LayoutParams（改布局必须看它）。 */
    private static void dumpWithLp(View v, StringBuilder sb, int depth, int maxDepth) {
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < depth; i++) pad.append("  ");
        sb.append(pad).append(v.getClass().getSimpleName())
          .append(" id=").append(idName(v))
          .append(" xy=").append((int) v.getX()).append(',').append((int) v.getY())
          .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
          .append(" vis=").append(v.getVisibility())
          .append(" lp=").append(lpDesc(v.getLayoutParams()));
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            sb.append(" text=\"").append(t == null ? "" : t).append('"');
        }
        if (v.getContentDescription() != null) {
            sb.append(" cd=\"").append(v.getContentDescription()).append('"');
        }
        sb.append('\n');
        if (depth >= maxDepth || !(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            dumpWithLp(g.getChildAt(i), sb, depth + 1, maxDepth);
        }
    }

    private static void dumpTree(View v, StringBuilder sb, int depth, int maxDepth) {
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < depth; i++) pad.append("  ");
        sb.append(pad).append(v.getClass().getSimpleName())
          .append(" id=").append(idName(v))
          .append(" xy=").append((int) v.getX()).append(',').append((int) v.getY())
          .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
          .append(" vis=").append(v.getVisibility());
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            sb.append(" text=\"").append(t == null ? "" : t).append('"');
        }
        sb.append('\n');
        if (depth >= maxDepth || !(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            dumpTree(g.getChildAt(i), sb, depth + 1, maxDepth);
        }
    }

    /** 广搜找相关文字的 View，并打印它的完整祖先路径（便于定位挂载点）。 */
    private static void findText(View v, StringBuilder sb, int depth, int found) {
        if (depth > 30 || found > 40) return;
        CharSequence t = null;
        if (v instanceof TextView) t = ((TextView) v).getText();
        if (t == null) t = v.getContentDescription();
        if (t != null) {
            String s = t.toString();
            if (s.contains("设置") || s.contains("编辑") || s.contains("自定义")
                    || s.contains("齿轮") || s.contains("编辑控制中心")) {
                sb.append("  ").append(v.getClass().getSimpleName())
                  .append(" id=").append(idName(v))
                  .append(" xy=").append((int) v.getX()).append(',').append((int) v.getY())
                  .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
                  .append(" text=\"").append(s).append('"')
                  .append('\n');
                // 打印祖先路径
                StringBuilder path = new StringBuilder("     path:");
                for (View p = v; p != null; p = parentOf(p)) {
                    path.append(" <").append(p.getClass().getSimpleName())
                        .append('(').append(idName(p)).append(")>");
                    if (path.length() > 400) break;
                }
                sb.append(path).append('\n');
                found++;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount() && found <= 40; i++) {
                findText(g.getChildAt(i), sb, depth + 1, found);
            }
        }
    }

    private static View parentOf(View v) {
        Object p = v.getParent();
        return (p instanceof View) ? (View) p : null;
    }

    /** 读出 id 的符号名（拿不到就写十六进制）。 */
    private static String idName(View v) {
        int id = v.getId();
        if (id == View.NO_ID) return "NO_ID";
        try {
            String hex = "0x" + Integer.toHexString(id);
            String name = v.getResources().getResourceName(id);
            if (name != null) {
                int slash = name.indexOf('/');
                return hex + ":" + (slash >= 0 ? name.substring(slash + 1) : name);
            }
            return hex;
        } catch (Throwable ignored) {
            return "0x" + Integer.toHexString(id);
        }
    }
}

