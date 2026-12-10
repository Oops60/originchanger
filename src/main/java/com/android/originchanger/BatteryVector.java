package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.SparseArray;

/**
 * 电池图标的矢量绘制（纯 Canvas，无位图）。
 *
 * 设计坐标固定 84 x 41（= 原始素材内容区），绘制时整体 scale 到目标尺寸。
 * 因此**任何 DPI、任何尺寸都不会出现位图缩放导致的模糊**：胶囊边缘、填充
 * 分界线、数字笔画全部是路径 + GPU 抗锯齿。
 *
 * 形状与配色来自对原始素材（D:/Downloads/电池(1).zip，84x6000）的逐像素测量；
 * 数字改用苹方-粗体（实际为中黑体）字形轮廓（见 BatteryGlyphs），
 * 闪电为几何六边形拟合。由 batlab/extract_batteryglyphs.py 生成。
 *
 * 设计规则（实测）：
 *   主体圆角矩形  x 0.5..76.25  y 0.42..40.43  R 15.0
 *   nub 梯形      x 79..83.7    y 14.3..27.3（右侧 2.75 间隙）
 *   填充宽度      BODY_L + (BODY_R-BODY_L) * level/100（满电铺满到右缘）
 *   满电          主体+nub 全填充色（素材满电帧实测）
 *   数字          镂空（21..100%，iOS 同款挖洞）/ 实心白（≤20% 与充电）
 *   字号          三态统一 0.86 等比缩小（2026-11-05 用户「数字字号缩小」）
 *   字重          轮廓两侧各外扩 DIGIT_BOLD/2（用户「然后加粗」）
 *   字距          ADV 量自素材相邻字符起点距离（'1' 的步进是 17，不是墨迹宽 13）
 *   配色          常态 白｜浅色栏 黑｜≤20% 红 #FF3B30｜充电 #5DC076（素材原值 #34C759，按用户要求调淡）
 *   透明度        填充 255；未填充 常态 90 / 低电量 76 / 充电 76；满电不分段
 */
final class BatteryVector {

    static final float DW = 84f;
    static final float DH = 41f;

    private static final float BODY_L = 0.5f;
    private static final float BODY_T = 0.42f;
    private static final float BODY_R = 76.25f;
    private static final float BODY_B = 40.43f;
    /**
     * 主体圆角半径。素材实测是 13.6（= 半高的 68%），实机看着偏"方"。
     * 2026-11-05 用户「还能调大一点吗」-> 16.5，实机反馈「变得太大了」
     * -> 收回 15.0（半高的 75%）。再往上就接近胶囊了，观感会跑偏。
     *
     * 上限是半高 20.0，再大 addRoundRect 会 clamp 成胶囊（上下完全没有直边）。
     * 调大时要确认 100% 满电态的镂空数字没被圆弧切到：数字缩到 0.92 后
     * 左边界约在 x=9.6，圆弧圆心 (BODY_L+R, BODY_T+R)，还留有余量。
     */
    private static final float BODY_RAD = 15.0f;

    /** nub 是梯形尖角（每列上下各收 1px），不是圆角块 */
    private static final float[] NUB = {
            79.0f, 14.3f, 80.0f, 14.3f, 83.7f, 18.0f,
            83.7f, 23.6f, 80.0f, 27.3f, 79.0f, 27.3f
    };

    /** 数字顶部（84 坐标）：素材里数字墨迹 y17..44，内容区 y10..50 -> 6.5 */
    private static final float DIG_TOP = 6.5f;
    /**
     * 闪电：路径即 BatteryGlyphs.PATHS[10]（iOS 官方素材真值 6 边形），直接是 84 设计坐标，
     * 不再二次缩放（BOLT_SX/BOLT_SY=1）。
     * 包围盒 y 0..33.75，其中墨迹（覆盖率>8%）在 2.4..30.9，墨迹中心 16.65。
     * 素材里闪电墨迹中心比数字中心低 1.0，本工程数字中心 20.5（6.5+28/2）
     * -> 闪电墨迹中心应为 21.58 -> 包围盒顶 y = 21.58 - 16.65 = 4.93 ≈ 5.0。
     */
    private static final float BOLT_SX = 1.0f;
    private static final float BOLT_SY = 1.0f;
    private static final float BOLT_TOP = 5.0f;
    /**
     * 数字末字与闪电的墨迹间隙。
     * 素材实测 3.65（数字止于 x=51、闪电左尖 x=54.65）→ 旧值 3.9。
     * 2026-11-06 用户「一堆不对齐」：真机放大图里闪电几乎贴着 "9"，
     * 数字与闪电挤成一团。拉到 6.0 让两者之间留出明确呼吸；
     * buildText 末尾仍按整体墨迹 bounds 重新居中，加大间隙不会让内容偏右。
     */
    private static final float BOLT_GAP = 6.0f;
    /**
     * 数字串的墨迹中心。
     * 实测素材：两位数（22/33/44…）与三位数（100）的墨迹中心都在 37.5，
     * 与电量位数无关 —— 所以按墨迹宽居中、中心固定，不随位数跳动。
     */
    private static final float CENTER_TEXT = 37.5f;
    /**
     * 充电时「数字 + 闪电」作为整体的中心。
     * 旧值 40 取自素材，但本工程胶囊主体是 BODY_L..BODY_R = 0.5..76.25，
     * 真实几何中心 38.375 —— 整体比电池壳偏右 1.6 设计单位，真机上
     * 「59⚡」看着偏右、右边灰壳留白少。2026-11-06 对齐优化改回 38.4，
     * 与胶囊中心一致；smallText() 的 TEXT_SCALE 缩放锚点也用这个值，
     * 缩放后仍保持居中，不会随插拔充电器跳动。
     */
    private static final float CENTER_BOLT = 38.4f;

    /**
     * 数字串的字号微调。以墨迹中心（也就是胶囊中心）为锚等比缩小。
     *
     * 覆盖三种状态：常态镂空（21..100%）、低电量实心白字（≤20%）、
     * **充电态实心白字 + 闪电**。2026-11-04 用户先要求「充电的电池先不改」，
     * 同日晚些又明确「充电的电池数字也缩小」，于是三态统一用同一个
     * TEXT_SCALE，切换插拔充电器时字号不会再跳一下。
     *
     * 2026-11-05 用户「数字字号缩小，然后加粗」：0.97 -> 0.86。
     * 原素材里数字墨迹 26 高、胶囊内高 40（占 65%），0.97 时是 68%，看着偏满；
     * 但 0.86（60%）实机反馈「变得太小了」，回调到 0.92（64%）——
     * 与素材的 65% 基本一致，既能看出比原来小，又不会显得空。
     *
     * 充电态以「数字 + 闪电」整体中心 CENTER_BOLT 为锚缩放，闪电随之等比缩小
     *（保证整体仍居中、数字与闪电的间距比例不变）。
     */
    private static final float TEXT_SCALE = 0.92f;

    /**
     * 数字加粗量（84 设计坐标下的描边宽度，两侧各外扩一半）。
     *
     * 字形轮廓本身已经是素材里的「中黑」字重，光缩小会让笔画显得更细，
     * 所以按一个很小的量外扩做补偿，接近 iOS 电池百分比的粗体观感。
     *
     * 0.5 是实机三轮调出来的：
     *   · 0     —— 缩小后笔画偏细（用户第一轮「加粗」的动因）
     *   · 1.1   —— 用户「太粗了」，'78' 的字符间隙也快被吃掉
     *   · 0.5   —— 保持「看得出比原素材重」但不笨重
     * 注：这是缩放前的值，最终笔画还会再乘 TEXT_SCALE。
     */
    private static final float DIGIT_BOLD = 0.5f;

    private static final int C_RED = 0xFFFF3B30;
    /**
     * 充电绿。iOS 素材（stat_sys_battery_charge_digit*.png）真值是 #34C759，
     * 素材内部纯色无渐变，两个模式都是这个值。
     * 但实机深色状态栏上看着偏浓偏艳（用户 2026-11-05 反馈「绿了点，调淡一些」），
     * 故按同一色相（H=135°）降饱和 + 提亮：#34C759 (S59/L49) -> #5DC076 (S44/L56)。
     * ⚠ 这是主观调色，已偏离素材真值；若要回到 iOS 原值改回 0xFF34C759 即可。
     */
    private static final int C_GREEN = 0xFF5DC076;

    /**
     * 实心数字 + 充电闪电的颜色（只影响非镂空通道：充电态、低电量态）。
     *
     * iOS 素材里这两处是纯白 #FFFFFF，但在绿/红的填充块上对比度达 2.26，
     * 实机看着"刺眼"（用户 2026-11-05 反馈「调得柔和一点」）。
     * 改用略带冷调的中性白：亮度 255 -> 237，对比度降到约 1.90，
     * 仍然一眼可读，但不再从填充色里"跳"出来。
     *
     * ⚠ 这是主观调色，偏离素材真值；要回 iOS 原样改成 Color.WHITE 即可。
     * 注意不能靠降 alpha 来做柔化：低电量时数字是压在半透明灰壳上的，
     * 半透明白会跟灰壳混成脏灰，必须直接降 RGB。
     */
    private static final int C_SOLID_TEXT = 0xFFEDEFF3;

    private static final Paint FILL = new Paint(Paint.ANTI_ALIAS_FLAG);
    /**
     * 只用于「把字形轮廓外扩成加粗轮廓」的一次性 Paint（见 bolden）。
     * 不参与实际绘制，只借 getFillPath 的 stroke 展开能力。
     */
    private static final Paint BOLD_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final RectF TMP = new RectF();
    private static final Path[] BASE = new Path[11];
    private static final boolean[] BASE_INIT = new boolean[11];

    /**
     * 电池主体（胶囊 + nub）只算一次。
     * 这是**常量几何**，每帧重建完全没必要。
     */
    private static final Path BODY = buildBody();

    /** 充电闪电：原始六边形绕原点缩放 (BOLT_SX,BOLT_SY)，更粗更短，与粗体数字相称 */
    private static final Path BOLT = buildBolt();

    /**
     * 镂空主体缓存：level -> (body 减掉数字)。
     *
     * Path.op 是几何布尔运算，单次约几十微秒到百微秒级；而电池视图的 onDraw
     * 在状态栏每次刷新时都会跑（通知、时钟、网速、充电动画…）。以前每帧都做
     * 一次 op + 重建所有子路径，是模块里最重的一处，直接拖慢 SystemUI 的
     * UI 线程。现在每档电量只算一次，之后只 drawPath。
     */
    private static final SparseArray<Path> HOLLOW = new SparseArray<>();
    /** 数字/闪电路径缓存：key = level * 2 + (charging ? 1 : 0) */
    private static final SparseArray<Path> TEXT = new SparseArray<>();
    /** 非充电态缩小后的数字路径缓存（≤20 档 + 100 档共用），避免每帧 transform */
    private static final SparseArray<Path> TEXT_SMALL = new SparseArray<>();
    /** 缓存上限：100 档 × 2 态 + 余量，绝不会无限增长 */
    private static final int CACHE_MAX = 224;


    private BatteryVector() {}

    /**
     * @param dst     目标矩形（像素）
     * @param level   电量 1..100
     * @param charging 是否在充电
     * @param dark    true = 浅色状态栏，图标用黑色
     * @return 是否画成功
     */
    static boolean draw(Canvas c, RectF dst, int level, boolean charging, boolean dark) {
        try {
            return drawImpl(c, dst, level, charging, dark);
        } catch (Throwable t) {
            // 运行在 SystemUI 里，任何异常都不能外泄；连续失败会触发熔断
            Safety.fail("battery-vector", t);
            return false;
        }
    }

    private static boolean drawImpl(Canvas c, RectF dst, int level, boolean charging, boolean dark) {
        if (c == null || dst == null) return false;
        if (dst.width() < 4f || dst.height() < 2f) return false;
        if (level < 0) level = 0;
        if (level > 100) level = 100;

        float s = Math.min(dst.width() / DW, dst.height() / DH);
        if (s <= 0f) return false;
        float ox = dst.left + (dst.width() - DW * s) / 2f;
        float oy = dst.top + (dst.height() - DH * s) / 2f;

        boolean low = level <= 20;
        boolean solid = low || charging;

        Path body = solid ? BODY : hollow(level);
        // 三态统一缩小 + 加粗（含充电态；充电态走带闪电的路径，见 smallText）
        Path text = solid ? smallText(level, charging) : null;
        if (body == null) return false;

        int fillColor, unfillColor, unfillAlpha;
        if (charging) {
            // 充电态：已充段为绿（常态）/ 红（≤20%）实填充；未充段沿用常态电池壳配色
            // （深色栏黑、浅色栏白），而不是透明、也不是同色绿。iOS 充电就是「正常电池
            // + 绿色填充」——空段和常态一致的暗/亮电池壳，不会发绿、也不会发亮白、更
            // 不会凭空消失。红仍是 iOS 官方 #FF3B30；绿取 #5DC076（素材原值 #34C759
            // 在深色栏偏艳，按用户 2026-11-05 要求调淡）。
            fillColor = low ? C_RED : C_GREEN;
            unfillColor = dark ? Color.BLACK : Color.WHITE;
            // 空段透明度取自 iOS 原始素材（stat_sys_battery_charge_digit*.png）：
            // 取 lv 5/10/15/50/79 五帧实测，未填充段在深色背景（白壳）与浅色背景
            // （黑壳）上都是 alpha=76（30%），整片均匀、带 nub，无渐变。
            //   旧值 34/90 两头都错：深色栏只有 13% 白，壳几乎看不见，整块绿在深色
            //   壁纸上孤零零地跳出来 —— 这正是用户说的"充电的绿色不太对"。
            unfillAlpha = 76;
        } else if (low) {
            fillColor = C_RED;
            unfillColor = dark ? Color.BLACK : Color.WHITE;
            // 素材红帧（lv 5..15）实测同为 76，深/浅两种背景一致
            unfillAlpha = 76;
        } else {
            fillColor = dark ? Color.BLACK : Color.WHITE;
            unfillColor = fillColor;
            // 注：iOS 常态壳的素材真值是 深色栏 127 / 浅色栏 76（stat_sys_battery_digital*.png）。
            // 这里仍保留 90，因为 127（50% 白）在深色栏上明显更重、会盖过挖洞数字；
            // 用户本轮只要求修正充电绿，故不改这条通道，等他看过实机再决定。
            unfillAlpha = 90;
        }
        boolean full = level >= 100;

        // 填充宽度：线性铺到主体右缘。原公式(0.5+75*L/100)在 100% 时只到
        // 75.5，主体右缘 76.25 —— 满电永远留一条 0.75 未填充缝，充电时
        // 表现为绿 pill 右侧的白色细条（用户 2026-11-04 实机反馈）
        final float fillW = BODY_L + (BODY_R - BODY_L) * level / 100f;

        c.save();
        c.translate(ox, oy);
        c.scale(s, s);

        FILL.setStyle(Paint.Style.FILL);
        FILL.setColorFilter(null);

        if (full) {
            // 满电：主体 + nub 全部填充色（原始素材满电帧实测全填充）
            FILL.setColor(fillColor);
            FILL.setAlpha(255);
            c.drawPath(body, FILL);
        } else {
            // 已填充段
            c.save();
            c.clipRect(0f, 0f, fillW, DH);
            FILL.setColor(fillColor);
            FILL.setAlpha(255);
            c.drawPath(body, FILL);
            c.restore();

            // 未填充段（含 nub）
            if (unfillAlpha > 0 && fillW < DW) {
                c.save();
                c.clipRect(fillW, 0f, DW, DH);
                FILL.setColor(unfillColor);
                FILL.setAlpha(unfillAlpha);
                c.drawPath(body, FILL);
                c.restore();
            }
        }

        // 实心数字 / 闪电（充电 / 低电量）。颜色见 C_SOLID_TEXT：不是纯白，
        // 否则压在绿/红填充上过亮、刺眼。
        if (solid && text != null) {
            FILL.setColor(C_SOLID_TEXT);
            FILL.setAlpha(255);
            c.drawPath(text, FILL);
        }

        c.restore();
        return true;
    }

    private static Path buildBody() {
        Path p = new Path();
        TMP.set(BODY_L, BODY_T, BODY_R, BODY_B);
        p.addRoundRect(TMP, BODY_RAD, BODY_RAD, Path.Direction.CW);

        Path nub = new Path();
        nub.moveTo(NUB[0], NUB[1]);
        for (int i = 2; i < NUB.length; i += 2) {
            nub.lineTo(NUB[i], NUB[i + 1]);
        }
        nub.close();
        p.op(nub, Path.Op.UNION);
        return p;
    }

    /**
     * 充电闪电按 (BOLT_SX,BOLT_SY) 绕原点缩放。
     * 绕原点（而非中心）缩放能让缩放后的包围盒仍从 (0,0) 起算，
     * 与 buildText 里用 BOLT_W/BOLT_TOP 的布局假设一致，避免水平错位。
     */
    private static Path buildBolt() {
        Path src = base(10);
        if (src == null) return new Path();
        Path p = new Path(src);
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.setScale(BOLT_SX, BOLT_SY);
        p.transform(m);
        return p;
    }

    /** 镂空主体：常量几何，按电量缓存（只可能是 21..100 且非充电） */
    private static Path hollow(int level) {
        synchronized (HOLLOW) {
            Path p = HOLLOW.get(level);
            if (p != null) return p;
            Path scaled = smallText(level);
            if (scaled == null) return BODY;
            p = new Path(BODY);
            p.op(scaled, Path.Op.DIFFERENCE);
            if (HOLLOW.size() >= CACHE_MAX) HOLLOW.clear();
            HOLLOW.put(level, p);
            return p;
        }
    }

    /** 数字（+闪电）路径，按电量与充电态缓存 */
    private static Path text(int level, boolean charging) {
        int key = level * 2 + (charging ? 1 : 0);
        synchronized (TEXT) {
            Path p = TEXT.get(key);
            if (p != null) return p;
            p = buildText(level, charging);
            if (p != null) {
                if (TEXT.size() >= CACHE_MAX) TEXT.clear();
                TEXT.put(key, p);
            }
            return p;
        }
    }

    /** 缓存：key = level * 2 + (charging ? 1 : 0)，与 TEXT 同构 */
    private static Path smallText(int level, boolean charging) {
        int key = level * 2 + (charging ? 1 : 0);
        synchronized (TEXT_SMALL) {
            Path p = TEXT_SMALL.get(key);
            if (p != null) return p;
            Path src = text(level, charging);
            if (src == null) return null;
            p = new Path(src);
            android.graphics.Matrix m = new android.graphics.Matrix();
            // 非充电：数字墨迹中心 CENTER_TEXT；充电：数字+闪电整体中心 CENTER_BOLT
            float cx = charging ? CENTER_BOLT : CENTER_TEXT;
            m.setScale(TEXT_SCALE, TEXT_SCALE, cx, (BODY_T + BODY_B) / 2f);
            p.transform(m);
            if (TEXT_SMALL.size() >= CACHE_MAX) TEXT_SMALL.clear();
            TEXT_SMALL.put(key, p);
            return p;
        }
    }

    private static Path smallText(int level) {
        return smallText(level, false);
    }

    /** 组装数字串（+ 充电闪电）的路径；坐标已是 84 设计坐标 */
    private static Path buildText(int level, boolean charging) {
        String text = String.valueOf(level);
        int n = text.length();
        float total = 0f;
        for (int i = 0; i < n - 1; i++) {
            total += BatteryGlyphs.ADV[text.charAt(i) - '0'];
        }
        total += BatteryGlyphs.WID[text.charAt(n - 1) - '0'];

        boolean hasBolt = charging && level < 100;
        float full = total + (hasBolt ? BOLT_GAP + BatteryGlyphs.BOLT_W : 0f);

        float cx = hasBolt ? CENTER_BOLT : CENTER_TEXT;
        float x = cx - full / 2f;

        // 先单独拼数字：只有数字需要加粗，闪电是素材真值形状，不跟着变粗
        Path digits = new Path();
        for (int i = 0; i < n; i++) {
            int d = text.charAt(i) - '0';
            Path src = base(d);
            if (src != null) {
                digits.addPath(src, x, DIG_TOP);
            }
            x += BatteryGlyphs.ADV[d];
        }
        // 字腔（0/4/6/8/9 的内环）靠偶奇规则生效，加粗求并集前必须先声明，
        // 否则 op 会把内环也当成墨迹
        digits.setFillType(Path.FillType.EVEN_ODD);
        Path out = bolden(digits);

        if (hasBolt) {
            out.addPath(BOLT, cx - full / 2f + total + BOLT_GAP, BOLT_TOP);
        }
        if (out.isEmpty()) return null;

        // 用真实墨迹的包围盒居中，而不是上面那个 ADV 估算框。
        // ADV 是笔位推进量，WID 是末位字形的墨迹宽；但字形墨迹并不从笔位原点起笔
        // （左侧留白 ~2.2），所以「估算框的中心」比「墨迹的中心」偏左，整串会被
        // 推到右边 (左留白 + 右留白)/2 ≈ 2.2 设计单位。实机实测 100% 时数字
        // 中心 1262.5、胶囊中心 1261.0，右偏 1.5px，左右留白 11 / 8px。
        // 改成按 bounds 居后与 iOS 素材逐档一致（iOS 100 帧墨迹中心 37.0~37.5）。
        RectF ink = new RectF();
        out.computeBounds(ink, true);
        out.offset(cx - ink.centerX(), 0f);
        return out;
    }

    /**
     * 数字加粗：把字形轮廓沿线两侧各外扩 {@link #DIGIT_BOLD}/2。
     *
     * 等价于 Paint(FILL_AND_STROKE).getFillPath()，但拆两步显式做 ——
     * 先用 STROKE 拿到「轮廓带」，再与原填充区域求并。这样不依赖
     * getFillPath 对 FILL_AND_STROKE 的实现差异，并且 UNION 之后
     * Skia 会把结果规范成 winding，字腔依然是通的（不会填实）。
     *
     * 只在构建路径时调用一次（TEXT 有缓存），不进每帧绘制路径。
     *
     * @return 加粗后的新路径；任何异常或退化情况都原样返回 src，绝不抛给调用方
     */
    private static Path bolden(Path src) {
        if (DIGIT_BOLD <= 0f || src == null || src.isEmpty()) return src;
        Path stroke = new Path();
        try {
            synchronized (BOLD_PAINT) {
                BOLD_PAINT.setStyle(Paint.Style.STROKE);
                BOLD_PAINT.setStrokeWidth(DIGIT_BOLD);
                // 字形全是折线，MITER 才能保住 '4' 那类尖角；miterLimit 压到 2
                // 防止锐角被拉出过长尖刺
                BOLD_PAINT.setStrokeJoin(Paint.Join.MITER);
                BOLD_PAINT.setStrokeMiter(2.0f);
                if (!BOLD_PAINT.getFillPath(src, stroke)) return src;
            }
        } catch (Throwable t) {
            Safety.fail("battery-bold", t);
            return src;
        }
        if (stroke.isEmpty()) return src;
        Path out = new Path(src);
        if (!out.op(stroke, Path.Op.UNION)) return src;
        return out;
    }

    private static Path base(int i) {
        if (i < 0 || i >= BASE.length) return null;
        if (!BASE_INIT[i]) {
            BASE_INIT[i] = true;
            try {
                BASE[i] = parse(BatteryGlyphs.PATHS[i]);
            } catch (Throwable t) {
                BASE[i] = null;
            }
        }
        return BASE[i];
    }

    /** 极简 pathData 解析：支持 M / L / Q / C / Z（数据由本工程生成，格式固定） */
    private static Path parse(String d) {
        Path p = new Path();
        String s = d.replace(",", " ")
                .replace("M", " M ").replace("L", " L ").replace("Z", " Z ")
                .replace("Q", " Q ").replace("C", " C ")
                .trim();
        String[] tok = s.split("\\s+");
        int k = 0;
        while (k < tok.length) {
            String t = tok[k++];
            if (t.isEmpty()) continue;
            char ch = t.charAt(0);
            if (ch == 'M') {
                float x = Float.parseFloat(tok[k++]);
                float y = Float.parseFloat(tok[k++]);
                p.moveTo(x, y);
            } else if (ch == 'L') {
                float x = Float.parseFloat(tok[k++]);
                float y = Float.parseFloat(tok[k++]);
                p.lineTo(x, y);
            } else if (ch == 'Q') {
                float x1 = Float.parseFloat(tok[k++]);
                float y1 = Float.parseFloat(tok[k++]);
                float x2 = Float.parseFloat(tok[k++]);
                float y2 = Float.parseFloat(tok[k++]);
                p.quadTo(x1, y1, x2, y2);
            } else if (ch == 'C') {
                float x1 = Float.parseFloat(tok[k++]);
                float y1 = Float.parseFloat(tok[k++]);
                float x2 = Float.parseFloat(tok[k++]);
                float y2 = Float.parseFloat(tok[k++]);
                float x = Float.parseFloat(tok[k++]);
                float y = Float.parseFloat(tok[k++]);
                p.cubicTo(x1, y1, x2, y2, x, y);
            } else if (ch == 'Z') {
                p.close();
            } else {
                // 容错：把裸数字当作 L 的参数
                float x = Float.parseFloat(t);
                float y = Float.parseFloat(tok[k++]);
                p.lineTo(x, y);
            }
        }
        return p;
    }
}
