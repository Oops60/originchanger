package com.android.originchanger;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * iOS 风格蜂窝信号指示器（双卡 = 两排）+ 蜂窝网络类型字样（5G / 4G / 5GA）。
 *
 * ── 形状（按参考截图逐像素实测，measure.py 连通域统计）──
 *   参考图 ref_dual_zoom.png 实测（按条宽归一）：
 *     条高阶梯 1.18 / 1.55 / 1.91 / 2.27 ×条宽，步长均匀 0.364×条宽；
 *     pitch 1.59×条宽；圆点 1.0×条宽；行距 0.55×条宽。
 *   换算到 vivo 的 4x（density 4，条宽 13）：
 *     条宽 13、间距 20.7、高度 15.4/20.1/24.8/29.5、圆点 13x13、行距 7、整块 74.1x49.5。
 *   （旧值 18/23/27/32 是按另一张 3x 图量的，第一根条明显偏高，已按新参考修正）
 *
 *   ⚠ 关键：每根条是**全圆头**（半径 = 条宽/2），不是小圆角。
 *   全圆头 + 下排圆点 = 用户说的「四个感叹号」。
 *
 * ── 网络类型字样 ──
 *   iOS 规则：没在用 Wi-Fi 时，Wi-Fi 图标的位置显示 5G/4G/5GA；连上 Wi-Fi 就隐藏。
 *   字用苹方-粗体的矢量轮廓（TypeGlyphs），不是位图，放大不糊。
 *   位置 = 条形右侧（BARS_W + G5_GAP），正是 Wi-Fi 图标该占的槽位。
 *
 * ── 等级 ──
 *   0..4：前 N 根满色，其余按 33% 透明度（iOS 的暗条就是这个观感）。
 *
 * ── 颜色 ──
 *   **唯一的真值是系统塞进来的 tint list**（ImageView.applyImageTint → setTintList）。
 *   取证：MobileIconBinder.onIconTintChanged 用
 *       DarkIconDispatcher.getTint(areas, this, mIconTint)
 *   同时给信号图、网络制式图、上下行箭头、漫游图标设同一个 ColorStateList ——
 *   所以只要照它上色，就**不可能**跟同一容器里的其他图标反色。
 *
 *   ⚠ 两个曾经的致命错误：
 *     1) 把「纯白」当成「没有 tint」。深色状态栏的正确色就是白，
 *        丢掉它之后只能落到上次缓存/时钟兜底，于是整块图标停在上一次的反色上。
 *     2) setColor() 会覆盖 tint。现在 tint 一旦存在，setColor 只作为兜底，
 *        绘制时永远优先用 tint —— 谁先谁后都不会画错。
 */
public class StackedBarsDrawable extends Drawable {

    /* ---- 4x 几何（vivo 640dpi，实测 ref_dual_zoom.png）---- */
    private static final float BAR_W = 13f;
    private static final float PITCH = 20.7f;
    /** 上排四根高度，递增且步长均匀（4.7/级）；最后一根 = 整块高度基准 */
    private static final float[] BAR_H = {15.4f, 20.1f, 24.8f, 29.5f};
    /** 下排（第二张卡）四个等大圆点 */
    private static final float DOT = 13f;
    /** 上下两排之间的空隙 */
    private static final float ROW_GAP = 7f;
    /** 条形区尺寸 */
    private static final float BARS_W = PITCH * 3 + BAR_W;          // 75.1

    /**
     * 信号条整体水平偏移（设计单位，负值 = 左移；作用在已 scale 的画布上）。
     *
     * 2026-11-06：真机实测「信号右缘 ↔ WiFi 扇形左缘」净间隙只有 20px，
     * iOS 参考是 31.7px。曾试图调 IconSpacing.EXTRA_ICON_DP 拉开，但
     * StatusIconContainer 会在总宽溢出时压缩/裁剪图标（间隙漂到 57/107px 且
     * 信号条残缺），不可靠。改为在**我们自己的 drawable 内**只平移信号条，
     * 完全不碰 vivo 布局：WiFi 扇形与电池锚位不变，间隙稳定 +11px → 31px。
     * 想再调只改这一值（0 = 回到原始 20px；越负越宽）。
     */
    private static final float BARS_DX = -11f;

    /**
     * 实例级额外平移（px），2026-11-14 新增：**锁屏副本补偿**。
     *
     * 实机（iQOO 15）：同一份信号条在桌面和锁屏是两个独立 View 副本，
     * vivo 给锁屏副本的宿主位置比桌面副本**右移约 9~12px**
     *   · 桌面：信号条 1023..1097、wifi 1121..1186 → 间隙 24px
     *   · 锁屏：信号条 1032..1106、wifi 1121..1186 → 间隙 15px
     * 而 BARS_DX / WIFI_BARS_ALIGN 是全局常量，两边一起平移，于是锁屏
     * 那边视觉上「wifi 和信号太近」（用户实报）。
     *
     * 这里给 drawable 加一个实例级偏移，由 applyStack 按副本判断设置：
     * 锁屏副本额外左移 LOCK_EXTRA_DX，与桌面副本视觉对齐。
     * 只影响我们自己 drawable 内部的绘制，不碰 vivo 布局。
     */
    private float extraDx = 0f;

    /** 锁屏副本相对桌面副本的额外左移（px）。9px 来自实机像素测量。 */
    static final float LOCK_EXTRA_DX = -9f;

    void setExtraDx(float dx) {
        if (extraDx == dx) return;
        extraDx = dx;
        invalidateSelf();
    }

    /**
     * Wi-Fi 态信号条的两态对齐补偿（设计单位，s=1 时 = px）。
     *
     * 2026-11-06 14:52 真机：同一个状态栏，Wi-Fi 开时信号条 996..1071，
     * 关 Wi-Fi（显示 5G）时 1004..1080 —— vivo 两态行宽 146 vs 150 导致
     * 信号条整体左偏 9px，于是「铃铛→信号」22px vs 31px、中间空档 46px vs 28px。
     * 信号宿主的 label==null 恰是 Wi-Fi 态（SignalStyler: wifi ? null : label），
     * 故只在该态给信号条补 +9px，两态信号条逐像素对齐到 1005..1080。
     *
     * ⚠ 2026-11-16 用户需求变更（v32 起）：不再要求两态信号条逐像素对齐，
     * 改为要求 **「信号↔wifi」间隙 = 「信号↔5G」间隙**。
     * 实机重测（1440 宽）：
     *   wifi 态：信号右缘 1094、wifi 左缘 1121 → 间隙 26px
     *   5G 态 ：信号右缘 1085、5G  左缘 1120 → 间隙 34px
     * wifi 态间隙比 5G 态小 8px，正是本常量 +9 的右移贡献。
     * 9 → 1 后：wifi 态信号条左移 8px → 右缘 1086、间隙 34px，两态间隙一致。
     * 代价：两态信号条自身差 1px（1086 vs 1085），切换肉眼无感。
     * 只平移我们自己画的信号条，不碰 vivo 布局（历史调 mIconSpacing 必裁图标）。
     */
    private static final float WIFI_BARS_ALIGN = 1f;

    /** 整块高度：上排最高 29.5 + 行距 7 + 下排圆点 13；切卡数时取景框固定，图标不跳动 */
    static final float BLOCK_H = BAR_H[3] + ROW_GAP + DOT;          // 49.5

    /**
     * 类型字样与条形区之间的空隙。
     * 约束：blockWidth 总长必须维持 150（= wifi 态占位）信号条才不动。
     * 75 + 12.5 + max(字样宽 62.5, RESERVE 55) = 150。
     */
    static final float LABEL_GAP = 12.5f;

    /**
     * 「大小/位置仔细调整」的旋钮（2026-11-04 第二轮 + 19:37 用户反馈）。
     *
     * 真机逐像素量白色墨迹（out/_measure.py，1440x3168）：
     *   v1 旧版：信号条第 1 根 x=1039 / 1030，扇形 1138..1191(54x39)、
     *            5G 1118..1175(58x32) → 5G 左 gap 14 / 右 gap 49
     *   v2/v3 ：扇形 52x39、5G 48x28 → 用户反馈「wifi 太小，5g 太小且
     *            距离信号太近、距离电池太远」
     *   v5 定标：扇形 62x46、5G 60x34。以「信号条右缘 / 电池绿色胶囊左缘
     *            (=1215)」为视觉边界：开态 26/25、关态 26/26，两态等距，
     *            且 5G 与扇形中心都落在 1159.5。
     *
     * LABEL_SHIFT 把 5G 推离信号条；WIFI_DX/DY 是扇形在 vivo wifi 槽位内
     * 的微调量。改这几个数即可对齐，不必再动 vivo 布局。
     */
    /**
     * 5G 字样相对槽位中心的右移量（设计单位，s=1 时 1 单位 = 1px）。
     *
     * 2026-11-06 14:52 用户真机两态截图逐像素定量（1440 宽，浅色栏）：
     *   Wi-Fi 态：铃铛974 | 信号996..1071 | 扇形1117..1183 | 电池1211
     *   5G   态：铃铛973 | 信号1004..1080 | 5G 1108..1172 | 电池1211
     * 旧值 15.75 把 5G 硬推到电池跟前（右缘 169.6 > 块宽 157.6），
     * 收回 4.0 又过头：5G↔电池 39px、信号↔5G 28px。
     * 取 9.0（+5px）：5G 落 1113..1177 → 信号↔5G 33px、5G↔电池 34px。
     * ⚠ 2026-11-16 v34b 用户定案（不动电池、图标不缩）：9 → 5，
     *   5G 整体左移 4px：信号↔5G 30px、5G↔电池 32px，两间隙均匀。
     * 现场微调写 /data/local/tmp/bh_label_shift，不必重新编译。
     */
    static final float LABEL_SHIFT = 5.0f;
    /**
     * 扇形在 vivo wifi 槽位内的平移（设计单位，s=1 时 1 单位 = 1px）。
     * 旧值 0：扇形 1117..1183，信号↔扇形 46px（大空档）、扇形↔电池 28px。
     * 取 -4（左移 4px）→ 1113..1179；配合 WIFI_BARS_ALIGN 把信号条右移 9px
     * 后，信号↔扇形 33px、扇形↔电池 32px，与 5G 态逐段一致。
     * ⚠ 2026-11-16 v34b 用户定案（不动电池、图标不缩）：-4 → -8，
     *   扇形左移 4px：信号↔扇形 30px、扇形↔电池 36px。
     * 裁剪盒留了 ±10/14 余量，左移 8px 不会被切。
     * 现场微调写 /data/local/tmp/bh_wifi_dx。
     */
    static final float WIFI_DX = -6.7f;  // 2026-12-31：信号条再左移 7px 后，wifi 1113–1181，两侧空白各 30px（对齐 iOS 30/32）
    static final float WIFI_DY = 0f;

    /**
     * 类型字样的墨迹高度（px，4x）——「大 5G」，相对整个双排图标块垂直居中。
     * 33 → 36：用户 19:37 反馈「5g 太小」，等比放大 9%（宽 58→63.3）。
     */
    private static final float LABEL_CAP = 36.0f;

    /**
     * 「关 Wi-Fi 显示 5G」时的槽位预留宽度（px）。
     * 目的：wifi ↔ 5G 切换时**信号条位置不动**（状态栏图标行右侧锚定，
     * 行宽变化只会推动信号条）。
     * 标定（iQOO 15 / vivo OS7 真机）：wifi 态 mobile 视图左缘→电池视图左缘
     * = 207px；5G 态要让信号条原地不动，host 总宽（箭头 9 + 本块）加上 vivo
     * 对 mobile→battery 的固定间距（48）必须同样是 207 → 本块 = 150
     * = 条形 75 + LABEL_GAP 20 + RESERVE 55。
     * 注意：动态采集 wifi 视图宽度（71）反而偏大 16px —— vivo 内部边距不对称，
     * 实测标定值更准。
     */
    /**
     * 类型字样的槽位宽度（px）。v7 真机标定值：5G 墨迹宽 62.5，
     * 信号宿主总宽 75.1 + 12.5 + 62.5 = 150.1，正好等于 wifi 态的占位，
     * 因此信号条位置在 wifi/5G 切换时 1px 都不动。
     */
    private static final float RESERVE_W = 70f;

    /** 未点亮条的透明度（iOS 暗条约 1/3） */
    private static final int DIM_ALPHA = 84;

    /** 每一排的信号等级 0..4，index 0 = 上排（数据卡） */
    private final int[] levels;
    /** 网络类型文字，null = 不显示（Wi-Fi 在用 / 无数据） */
    private final String label;
    private final Path labelPath;
    private final float labelW;

    /** true = 该槽位画主题包 Wi-Fi 扇形（与 label 二选一） */
    private boolean wifi;
    private WifiGlyph wifiGlyph;
    private Paint wifiPaint;

    /**
     * Wi-Fi 信号等级 0..4（仅 wifiOnly 模式用）。
     * 弱信号 → 整枚扇形降透明度变灰（iOS 机制：弧线 fade to lighter grey，
     * 不是少画弧 —— 形状恒定，只是变灰）。
     */
    private int wifiLevel = 4;
    /** level < 此值即视为弱信号而变灰（0,1 = 弱；2,3,4 = 正常） */
    private static final int WIFI_GRAY_BELOW = 2;
    /**
     * iOS「淡浅灰」的透明度乘子（0.30 ≈ Apple tertiary label 的 30%）。
     * 旧值 0.5 是整枚半灰，偏重且不符合 iOS（iOS 只有部分弧淡出）。
     * 乘的是系统 tint 的实际 alpha，不写死 RGB，深浅色栏自适应。
     * 现场可写 /data/local/tmp/bh_wifi_gray（0..100 整数百分比）覆盖做 A/B。
     */
    private static final float WIFI_GRAY_ALPHA = 0.30f;

    private static volatile long sGrayReadAt = 0L;
    private static volatile float sGray = -1f;   // -1 = 未覆盖
    private static final java.util.concurrent.atomic.AtomicInteger WIFI_DBG =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 运行时灰值覆盖（每 2s 复查），无文件 / 内容非法则回退 WIFI_GRAY_ALPHA。 */
    private static float grayAlpha() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sGrayReadAt > 2000L) {
            sGrayReadAt = now;
            try {
                java.io.File f = new java.io.File("/data/local/tmp/bh_wifi_gray");
                if (f.exists() && f.length() > 0) {
                    byte[] b = new byte[(int) Math.min(8L, f.length())];
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    try { in.read(b); } finally { in.close(); }
                    int pct = Integer.parseInt(new String(b).trim());
                    sGray = (pct < 0 ? 0 : (pct > 100 ? 100 : pct)) / 100f;
                } else {
                    sGray = -1f;
                }
            } catch (Throwable ignored) {
                sGray = -1f;
            }
        }
        return sGray >= 0f ? sGray : WIFI_GRAY_ALPHA;
    }

    /**
     * 运行时浮点旋钮（2026-11-06 对齐优化新增）。
     *
     * 用户给的锁屏/桌面 × WiFi开/关 四张图里，图标间距随表面与网络态大幅
     * 跳动（「一堆不对齐」）。这类几何量只能在真机上定值，而设备当晚 USB
     * 掉线无法当场部署验证，故沿用本工程既有的 /data/local/tmp/bh_* 覆盖
     * 惯例，把三个平移量做成现场可调：写完文件 1s 内自刷新，删掉即回默认。
     * 每 2s 才 stat 一次文件，绘制热路径只有一次 volatile 读，无额外开销。
     */
    private static final class Knob {
        private final String path;
        private final float def, min, max;
        private volatile long readAt;
        private volatile float val;
        private volatile boolean overridden;

        Knob(String path, float def, float min, float max) {
            this.path = path; this.def = def; this.min = min; this.max = max;
        }

        float get() {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - readAt > 2000L) {
                readAt = now;
                overridden = false;
                try {
                    // 首选系统属性 debug.oc.<name>（root setprop，SystemUI 可读；/data/local/tmp 在 SELinux 下读不到）
                    String nm = path.substring(path.lastIndexOf('/') + 1);
                    if (nm.startsWith("bh_")) nm = nm.substring(3);
                    String prop = (String) Class.forName("android.os.SystemProperties")
                            .getMethod("get", String.class, String.class)
                            .invoke(null, "debug.oc." + nm, "");
                    if (prop != null && !prop.isEmpty()) {
                        float v = Float.parseFloat(prop.trim());
                        val = v < min ? min : (v > max ? max : v);
                        overridden = true;
                        return val;
                    }
                } catch (Throwable ignored) {
                    // 回退文件
                }
                try {
                    java.io.File f = new java.io.File(path);
                    if (f.exists() && f.length() > 0) {
                        byte[] b = new byte[(int) Math.min(12L, f.length())];
                        java.io.FileInputStream in = new java.io.FileInputStream(f);
                        try { in.read(b); } finally { in.close(); }
                        float v = Float.parseFloat(new String(b).trim());
                        val = v < min ? min : (v > max ? max : v);
                        overridden = true;
                    }
                } catch (Throwable ignored) {
                    overridden = false;
                }
            }
            return overridden ? val : def;
        }
    }

    /** 5G 字样右移量，默认 LABEL_SHIFT；写 bh_label_shift 现场扫档 */
    private static final Knob K_LABEL_SHIFT =
            new Knob("/data/local/tmp/bh_label_shift", LABEL_SHIFT, -20f, 30f);
    /** 信号条平移，默认 BARS_DX；写 bh_bars_dx 现场扫档 */
    private static final Knob K_BARS_DX =
            new Knob("/data/local/tmp/bh_bars_dx", BARS_DX, -30f, 10f);
    /** WiFi 扇形在槽位内的平移，默认 WIFI_DX；写 bh_wifi_dx 现场扫档 */
    private static final Knob K_WIFI_DX =
            new Knob("/data/local/tmp/bh_wifi_dx", WIFI_DX, -20f, 20f);

    /** 任一位置旋钮被覆盖时每 1s 自刷新一帧，界面不动即可 A/B */
    private void scheduleKnobTick() {
        if (!K_LABEL_SHIFT.overridden && !K_BARS_DX.overridden
                && !K_WIFI_DX.overridden) return;
        unscheduleSelf(dbgTick);
        scheduleSelf(dbgTick, android.os.SystemClock.uptimeMillis() + 1000L);
    }

    /**
     * 调试用：真机模拟 Wi-Fi 弱信号。
     *
     * 真机无法直接注入 RSSI，而 level 由系统 setImageLevel 推给 onLevelChange()，
     * 所以这里给一个只在调试文件存在时才生效的覆盖：
     *   /data/local/tmp/bh_wifi_level 写入 0..4 → 覆盖真实 level；
     *   文件不存在 / 内容非法 → 回退系统真实 level，正式行为完全不变。
     * 走的是真实 drawWifiOnly() 绘制链路，便于现场 A/B 阈值与透明度，
     * 不必为每个对照值重新编译部署。删掉文件即恢复原状。
     * 每 2 秒复查一次（仿 StatusBarInsets.extraDp()），避免每帧 stat 文件。
     */
    private static volatile long sDebugLevelReadAt = 0L;
    private static volatile int sDebugLevel = -1;   // -1 = 未覆盖

    /**
     * 调试覆盖生效时每 1s 自刷新一帧：写完 bh_wifi_level 无需手动触发重绘，
     * 界面保持不动、只有扇形颜色变化。删掉文件后不再续排，循环自动终止。
     */
    private final Runnable dbgTick = new Runnable() {
        @Override public void run() { invalidateSelf(); }
    };

    private static int debugWifiLevel() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sDebugLevelReadAt > 2000L) {
            sDebugLevelReadAt = now;
            try {
                // 首选系统属性（root setprop，SystemUI 一定能读；/data/local/tmp 文件在 SELinux 下读不到）
                String prop = (String) Class.forName("android.os.SystemProperties")
                        .getMethod("get", String.class, String.class)
                        .invoke(null, "debug.oc.wifi_level", "");
                if (!prop.isEmpty()) {
                    int pv = Integer.parseInt(prop.trim());
                    sDebugLevel = pv < 0 ? 0 : (pv > 4 ? 4 : pv);
                    return sDebugLevel;
                }
                java.io.File f = new java.io.File("/data/local/tmp/bh_wifi_level");
                if (f.exists() && f.length() > 0) {
                    byte[] b = new byte[(int) Math.min(8L, f.length())];
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    try { in.read(b); } finally { in.close(); }
                    int v = Integer.parseInt(new String(b).trim());
                    sDebugLevel = v < 0 ? 0 : (v > 4 ? 4 : v);
                } else {
                    sDebugLevel = -1;
                }
            } catch (Throwable ignored) {
                sDebugLevel = -1;
            }
        }
        return sDebugLevel;
    }

    /** 兜底色：只有拿不到系统 tint 时才用（由 StatusBarColor 解析） */
    private int fallbackColor = Color.WHITE;
    /**
     * 系统 tint（唯一真值）。0 = 还没有。
     * 由 ImageView.applyImageTint() → setTintList() 同步灌进来，
     * 深浅色切换时系统每改一次 tint 我们就会收到一次。
     */
    private int tintColor = 0;
    /** View 级 alpha（系统淡入淡出时会调 setAlpha），作用到所有绘制 */
    private int viewAlpha = 255;
    private final Paint barPaint;
    private final Paint textPaint;
    private final RectF rect = new RectF();

    /** 系统塞进来的 tint list（ImageView.applyImageTint 会调到这里） */
    private ColorStateList tintList;

    public StackedBarsDrawable(int[] levels, String label) {
        int n = (levels == null || levels.length == 0) ? 1 : levels.length;
        this.levels = new int[n];
        for (int i = 0; i < n; i++) {
            int v = (levels != null && i < levels.length) ? levels[i] : 0;
            this.levels[i] = v < 0 ? 0 : (v > 4 ? 4 : v);
        }
        this.label = (label == null || label.isEmpty()) ? null : label;
        this.labelPath = this.label == null ? null : TypeLabel.build(this.label, LABEL_CAP);
        this.labelW = this.label == null ? 0f : TypeLabel.width(this.label, LABEL_CAP);

        barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        barPaint.setStyle(Paint.Style.FILL);
        textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setStyle(Paint.Style.FILL);
    }

    public StackedBarsDrawable(int[] levels) {
        this(levels, null);
    }

    /* ---------------- 仅字样模式（画进 wifi 槽位） ---------------- */

    private boolean labelOnly;
    /** 只画主题包扇形，装进 vivo 的 wifi_signal ImageView（接管 Wi-Fi 图标本身） */
    private boolean wifiOnly;

    static StackedBarsDrawable labelOnly(String label) {
        return new StackedBarsDrawable(new int[]{0}, label, false, true);
    }

    /**
     * 接管 vivo 原生 wifi 槽位里的图标。vivo 的 StatusIconContainer 会为
     * visibleState=ICON 的 wifi 视图固定预留 71px，压 GONE / 归零宽高都躲不掉
     *（真机：信号条两态相差 83px）。既然这个位置一定要占，就把扇形画进去。
     */
    static StackedBarsDrawable wifiOnly() {
        StackedBarsDrawable d = new StackedBarsDrawable(new int[]{0}, null, true, false);
        d.wifiOnly = true;
        return d;
    }

    boolean isWifiOnly() { return wifiOnly; }

    /** Wi-Fi 在用：条形 + 主题包扇形，槽位里不画制式字样（旧方案，保留备用） */
    static StackedBarsDrawable withWifi(int[] levels) {
        return new StackedBarsDrawable(levels, null, true, false);
    }

    private StackedBarsDrawable(int[] levels, String label, boolean wifi, boolean labelOnly) {
        this(levels, label);
        this.wifi = wifi;
        this.labelOnly = labelOnly;
        if (wifi) {
            wifiGlyph = new WifiGlyph();
            wifiPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            wifiPaint.setStyle(Paint.Style.FILL);
        }
    }

    /**
     * 信号宿主宽度**随状态切换，但两态总行宽几乎相等**：
     *   开 Wi-Fi：宿主 75 + vivo wifi 视图 71 = 146
     *   关 Wi-Fi：宿主 150（含 5G 槽位）+ wifi 视图压 GONE = 150
     * 差 4px，图标行右侧锚定，信号条 1px 内不动（v7 真机实测）。
     *
     * ⚠ 2026-11-04 踩过的坑：曾试图「把 Wi-Fi 也画进宿主槽位 + 把 vivo 的
     * wifi 视图压 GONE」来统一绘制点。真机结果：StatusIconContainer 是按
     * visibleState=ICON **固定预留 71px**，不读子 View 的 width；把整棵子树
     * 宽高归零也无效，开 Wi-Fi 时信号条仍比关 Wi-Fi 左移 83px，扇形与电池
     * 之间多出 84px 空白。所以只能让 vivo 的 wifi 视图正常占位，我们把扇形
     * 画进它自己的图标 ImageView（见 wifiOnly()）。
     */
    static float blockWidth(String label) {
        if (label == null || label.isEmpty()) return BARS_W;
        return BARS_W + LABEL_GAP + RESERVE_W;
    }

    static float blockHeight() {
        return BLOCK_H;
    }

    /**
     * 兜底色。**只在没有系统 tint 时生效** —— 有 tint 时一律以 tint 为准，
     * 避免调用顺序不同导致同一块图标在两个颜色之间来回跳。
     */
    public void setColor(int c) {
        if (c == 0 || Color.alpha(c) == 0) return;
        if (fallbackColor == c) return;
        fallbackColor = c;
        if (tintColor == 0) invalidateSelf();
    }

    /** 当前实际用于绘制的颜色：tint 优先 */
    public int getColor() {
        return tintColor != 0 ? tintColor : fallbackColor;
    }

    /* ---------------- tint 接线（反色的关键） ---------------- */

    @Override
    public void setTintList(ColorStateList tint) {
        this.tintList = tint;
        applyTintState();
    }

    @Override
    public void setTint(int tintColor) {
        if (Color.alpha(tintColor) == 0) return;
        if (this.tintColor == tintColor) return;
        this.tintColor = tintColor;
        invalidateSelf();
    }

    @Override
    public boolean isStateful() {
        return (tintList != null && tintList.isStateful()) || super.isStateful();
    }

    @Override
    protected boolean onStateChange(int[] state) {
        applyTintState();
        return true;
    }

    /**
     * 从 tint list 取当前状态的颜色。
     *
     * ⚠ 这里**必须接受纯白**：深色状态栏下系统的 tint 就是 #FFFFFFFF，
     * 它和「系统没给 tint」在数值上无法区分，但语义完全不同 ——
     * 以前把白色丢掉，正是反色/不刷新的根因。
     * 只有 alpha=0（系统明确给透明）才算「无信息」。
     */
    private void applyTintState() {
        if (tintList == null) {
            tintColor = 0;
            invalidateSelf();
            return;
        }
        int c;
        try {
            c = tintList.getColorForState(getState(), 0);
        } catch (Throwable t) {
            return;
        }
        if (Color.alpha(c) == 0) {
            tintColor = 0;
            invalidateSelf();
            return;
        }
        if (tintColor == c) return;
        tintColor = c;
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        // 颜色一律以 tint / setColor 为准；不接管系统的 colorFilter。
    }

    /**
     * 接管 Wi-Fi 信号等级：系统对 wifi ImageView 调 setImageLevel 时会落到这里。
     * 等级变化 → 重新绘制（弱信号变灰，强信号复原色）。
     */
    @Override
    protected boolean onLevelChange(int level) {
        if (!wifiOnly) return false;
        int clamped = level < 0 ? 0 : (level > 4 ? 4 : level);
        if (this.wifiLevel == clamped) return false;
        this.wifiLevel = clamped;
        return true;
    }

    /**
     * 显式设定 Wi-Fi 等级（0..4）。装图时从旧 drawable 继承等级用。
     * ⚠ 不能用 setLevel()：Drawable.setLevel 只在 mLevel 变化时才回调
     * onLevelChange，而 mLevel 默认 0、wifiLevel 默认 4，setLevel(0) 会被吞掉。
     */
    void setWifiLevel(int level) {
        if (!wifiOnly) return;
        int clamped = level < 0 ? 0 : (level > 4 ? 4 : level);
        if (this.wifiLevel == clamped) return;
        this.wifiLevel = clamped;
        invalidateSelf();
    }

    int getWifiLevel() { return wifiLevel; }

    /* ---------------- 绘制 ---------------- */

    @Override
    public void draw(Canvas canvas) {
        scheduleKnobTick();
        Rect b = getBounds();
        if (b.width() <= 0 || b.height() <= 0) return;

        if (wifiOnly) {
            drawWifiOnly(canvas, b);
            return;
        }
        if (labelOnly) {
            drawLabelOnly(canvas, b);
            return;
        }

        final float needW = blockWidth(label);
        float s = Math.min(b.width() / needW, b.height() / BLOCK_H);
        if (s > 1f) s = 1f;
        if (s <= 0f) return;

        canvas.save();
        // 5G 放大后墨迹右缘会略超出信号宿主的 bounds：vivo 在 mobile→battery
        // 之间留了固定空白，那块区域没有别的 View。放宽 clip 右侧 14px，
        // 并配合 applyStack 把父级链设成 clipChildren=false，字不会被切 "G"。
        // 左侧也放宽到 24px：BARS_DX 把信号条往左挪，不能被 bounds 硬裁掉。
        canvas.clipRect(b.left - 24f, b.top - 4f, b.right + 14f, b.bottom + 4f);
        canvas.translate(b.left + (b.width() - needW * s) / 2f,
                b.top + (b.height() - BLOCK_H * s) / 2f);
        canvas.scale(s, s);

        // 只平移信号条本身，label / wifi 不跟着动（见 BARS_DX 注释）。
        // label==null = Wi-Fi 在用，补 WIFI_BARS_ALIGN 抵消 vivo 两态行宽差。
        // extraDx = 锁屏副本补偿（见字段注释）。
        canvas.save();
        canvas.translate(K_BARS_DX.get()
                + (label == null ? WIFI_BARS_ALIGN : 0f) + extraDx, 0f);
        drawBars(canvas);
        canvas.restore();
        if (wifi) drawWifi(canvas);
        else drawLabel(canvas);

        canvas.restore();
    }

    /**
     * 主题包 Wi-Fi 扇形：与 5G 字样共用同一个预留槽位、同一个垂直中线。
     * 改位置/大小只需动 WifiGlyph.W/H 或这里的居中偏移 —— 这正是「接管 Wi-Fi
     * 之后好调」的地方：两态图标的几何完全归我们管，不再受 vivo 那个
     * 71px wifi 视图的边距影响。
     */
    private void drawWifi(Canvas canvas) {
        if (wifiGlyph == null || wifiPaint == null) return;
        final int col = getColor();
        wifiPaint.setColor(col);
        wifiPaint.setAlpha(Color.alpha(col) * viewAlpha / 255);
        final float x = BARS_W + LABEL_GAP + (RESERVE_W - WifiGlyph.W) / 2f;
        final float y = (BLOCK_H - WifiGlyph.H) / 2f;
        wifiGlyph.draw(canvas, wifiPaint, x, y);
    }

    /**
     * 只画扇形：装进 vivo 的 wifi_signal ImageView。
     *
     * ⚠ 2026-11-04 修正：以前按 bounds fit 并允许 1.6x 放大，真机上同一个
     * 状态栏会随 vivo 重建视图在 54x39 与 64x45 之间跳（桌面 icon bounds
     * 71x49、锁屏副本 54x40，见 v1_dump_on.txt:4674 / 6204）。
     * 现在 **s 上限锁 1.0**，即永远按 54x40 设计盒原尺寸居中绘制，
     * 桌面/锁屏/重建前后都是同一个大小，不随宿主 bounds 抖动。
     * 大小要调请改 WifiGlyph.SCALE，位置要调请改 WIFI_DX/WIFI_DY。
     */
    private void drawWifiOnly(Canvas canvas, Rect b) {
        if (wifiGlyph == null || wifiPaint == null) return;
        // ⚠ fit 必须用**未缩放**的基准盒 INK_W/INK_H 作分母：用 W/H 会把 SCALE
        // 带进分母、再与 draw() 里的 canvas.scale(SCALE) 精确抵消，旋钮形同虚设。
        float s = Math.min(b.width() / WifiGlyph.INK_W, b.height() / WifiGlyph.INK_H);
        if (s <= 0f) return;
        if (s > 1f) s = 1f;                 // 不放大：两态/两屏尺寸恒定
        // 实际墨迹尺寸（含 SCALE），居中要按它算
        final float inkW = WifiGlyph.INK_W * WifiGlyph.SCALE * s;
        final float inkH = WifiGlyph.INK_H * WifiGlyph.SCALE * s;
        if (WIFI_DBG.getAndIncrement() < 6) {
            android.util.Log.i("OriginChanger", "wifiOnly b=" + b + " s=" + s + " inkW=" + inkW
                    + " inkH=" + inkH + " dx=" + K_WIFI_DX.get()
                    + " lvl=" + wifiLevel + " tint=#" + Integer.toHexString(tintColor)
                    + " fb=#" + Integer.toHexString(fallbackColor)
                    + " dlevel=" + getLevel());
        }
        final int col = getColor();
        // 调试文件存在时用它覆盖真实 level，便于真机模拟 0..4 各档
        final int dbg = debugWifiLevel();
        final int level = dbg >= 0 ? dbg : wifiLevel;
        final float g = grayAlpha();
        if (dbg >= 0 || sGray >= 0f) {
            unscheduleSelf(dbgTick);
            scheduleSelf(dbgTick, android.os.SystemClock.uptimeMillis() + 1000L);
        }

        // iOS 标准：弧线全部保留（形状恒定，不是少画弧），只有「部分弧」淡出为
        // 淡浅灰，圆点始终实色。level≥2 全实色；level=1 外弧灰；level=0 两弧皆灰。
        // 2027-01-01：和主题包 PNG 的 4 档对齐（o>=3 / i>=2 / d>=1），不是 3 档。
        // level 0 三件全灰；1 只亮水滴；2 水滴+内弧；3/4 全亮。
        final float outerMul = level >= 3 ? 1f : g;
        final float innerMul = level >= 2 ? 1f : g;
        final float dotMul = level >= 1 ? 1f : g;
        int a = Color.alpha(col) * viewAlpha / 255;   // 不再整枚降 alpha
        wifiPaint.setColor(col);
        wifiPaint.setAlpha(a);

        canvas.save();
        // 放宽裁剪盒：WIFI_DX/WIFI_DY 会把扇形挪出 bounds，硬裁到 bounds
        // 会切掉边缘（WIFI_DX=-3 时左边缺一竖条，实机看就是「wifi 被切了」）。
        // ⚠ 2026-11-21：左放宽 10→20px（录屏实锤：WIFI_DX=-8 左移时
        // 控制中心副本墨迹左缘仍被切，稳态亮带宽 57px vs 桌面 65px）。
        // 左右各放 20/14px，上下 6px，留足微调余量。
        canvas.clipRect(b.left - 20f, b.top - 6f, b.right + 14f, b.bottom + 6f);
        canvas.translate(b.left + (b.width() - inkW) / 2f + K_WIFI_DX.get() * s,
                b.top + (b.height() - inkH) / 2f + WIFI_DY * s);
        canvas.scale(s, s);
        wifiGlyph.draw(canvas, wifiPaint, 0f, 0f, outerMul, innerMul, dotMul);
        canvas.restore();
    }

    /**
     * 仅字样模式：在 bounds 内等比缩放（fit 高度）、**右对齐**、垂直居中。
     * 右对齐 = 5G 墨迹贴近 wifi 槽位右缘，与信号条、电池两侧间距接近相等
     * （wifi 图标自己的墨迹也是右贴边的，观感一致）。
     */
    private void drawLabelOnly(Canvas canvas, Rect b) {
        if (labelPath == null || labelW <= 0f) return;
        float s = Math.min(b.width() / labelW, b.height() / LABEL_CAP);
        if (s > 1f) s = 1f;
        if (s <= 0f) return;

        canvas.save();
        canvas.clipRect(b.left, b.top, b.right, b.bottom);
        canvas.translate(b.left + b.width() - labelW * s,
                b.top + (b.height() - LABEL_CAP * s) / 2f);
        canvas.scale(s, s);
        drawLabelAt(canvas, 0f, 0f);
        canvas.restore();
    }

    /**
     * 条形区：上排 4 根递增全圆头竖条，下排 4 个等大圆点（双卡时）。
     * 全圆头半径 = BAR_W/2，这是「感叹号」观感的来源。
     */
    private void drawBars(Canvas canvas) {
        final boolean dual = levels.length >= 2;
        // 单卡只有一排条，垂直居中；双卡从顶部开始，整块正好 51
        final float topOffset = dual ? 0f : (BLOCK_H - BAR_H[3]) / 2f;
        final float radius = BAR_W / 2f;

        final int col = getColor();
        // 系统 tint 可能带 alpha（浅色栏的 #de000000 就是 87%），照它走才和别的图标一致
        final int baseAlpha = Color.alpha(col);

        // 上排
        barPaint.setColor(col);
        final float baseY = topOffset + BAR_H[3];
        final int topLevel = levels[0];
        for (int i = 0; i < 4; i++) {
            float h = BAR_H[i];
            float x = i * PITCH;
            barPaint.setAlpha(baseAlpha * (i < topLevel ? 255 : DIM_ALPHA) / 255
                    * viewAlpha / 255);
            rect.set(x, baseY - h, x + BAR_W, baseY);
            canvas.drawRoundRect(rect, radius, radius, barPaint);
        }

        if (!dual) return;

        // 下排：4 个等大圆点，等级只看亮/暗，不改变大小
        final float dotTop = baseY + ROW_GAP;
        final int botLevel = levels[1];
        for (int i = 0; i < 4; i++) {
            float x = i * PITCH;
            barPaint.setAlpha(baseAlpha * (i < botLevel ? 255 : DIM_ALPHA) / 255
                    * viewAlpha / 255);
            rect.set(x, dotTop, x + DOT, dotTop + DOT);
            canvas.drawRoundRect(rect, DOT / 2f, DOT / 2f, barPaint);
        }
    }

    /**
     * 网络类型字样：**相对整个图标块垂直居中**（大 5G 观感）。
     *
     * 第二轮调整：字宽对齐扇形墨迹盒（WifiGlyph.W），再整体右移
     * LABEL_SHIFT 与扇形同中心。字宽略收 1px 是给圆头/抗锯齿留余量，
     * 保证 x+w 不越过 vivo 给 host 多出的那几像素而被裁掉 "G" 的右边。
     */
    private void drawLabel(Canvas canvas) {
        if (labelPath == null || labelW <= 0f) return;
        // 字宽与放大的扇形同级（+2px 余量给抗锯齿），5GA 之类更长的字样
        // 也等比缩进，避免越界被裁。
        final float target = WifiGlyph.W + 2f;
        final float s = Math.min(1f, target / labelW);
        final float w = labelW * s;
        final float x = BARS_W + LABEL_GAP + (RESERVE_W - w) / 2f + K_LABEL_SHIFT.get();
        final float y = (BLOCK_H - LABEL_CAP * s) / 2f;
        canvas.save();
        canvas.translate(x, y);
        canvas.scale(s, s);
        drawLabelAt(canvas, 0f, 0f);
        canvas.restore();
    }

    private void drawLabelAt(Canvas canvas, float x, float y) {
        if (labelPath == null) return;
        int col = getColor();
        textPaint.setColor(col);
        textPaint.setAlpha(Color.alpha(col) * viewAlpha / 255);
        canvas.save();
        canvas.translate(x, y);
        canvas.drawPath(labelPath, textPaint);
        canvas.restore();
    }

    @Override
    public void setAlpha(int alpha) {
        if (viewAlpha == alpha) return;
        viewAlpha = alpha;
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
        // ⚠ wifiOnly 返回**未缩放**的 INK_W：若返回 W（含 SCALE），ImageView 的
        // bounds 会跟着缩，drawWifiOnly 的 fit 再缩一次 = 双重缩放，SCALE 又失真。
        if (wifiOnly) return Math.round(WifiGlyph.INK_W);
        if (labelOnly) return Math.round(labelW);
        return Math.round(blockWidth(label));
    }

    @Override
    public int getIntrinsicHeight() {
        if (wifiOnly) return Math.round(WifiGlyph.INK_H);
        if (labelOnly) return Math.round(LABEL_CAP);
        return Math.round(BLOCK_H);
    }
}
