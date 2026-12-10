package com.android.originchanger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * 组合磁贴展开浮层（**方案 B，参照 HyperChanger**）。
 *
 * ══════════════════════════════════════════════════════════════
 * 与方案 A 的区别
 * ══════════════════════════════════════════════════════════════
 *   方案 A（CcGroupExpand.expand）：用 OriginOS 官方 API 重排磁贴，
 *     磁贴真的变成独立 2x1 卡片，写进 sysui_qs_tiles_layout，重启后保持。
 *
 *   方案 B（本类）：完全不改系统配置，只是**在面板上方盖一层浮层**，
 *     把组合内的磁贴铺开展示。关闭后一切恢复原样。
 *     这是 HyperChanger 的做法（ControlCenterConnectivityWidgetHook.showExpandedOverlay）。
 *
 * ══════════════════════════════════════════════════════════════
 * HC 源码里的关键参数（照搬）
 * ══════════════════════════════════════════════════════════════
 *   totalWidth = min(dp(344), host.width - dp(32))
 *   rowGap = colGap = dp(12)
 *   pillHeight = dp(72)
 *   overlayRoot: alpha 0→1 淡入, elevation 24dp
 *   点击空白 / KEYCODE_BACK → dismiss
 *   原面板淡出: alpha→0, scale→0.95, 180ms DecelerateInterpolator
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么自己画磁贴
 * ══════════════════════════════════════════════════════════════
 *   浮层里的磁贴不是系统组件，无法直接复用 QSTileView（那是被 QS 容器
 *   管理的、生命周期绑在 TileRecord 上）。所以这里自绘：
 *   圆角矩形 + 图标 + 标题 + 状态文字。
 *
 *   按项目约束**不使用任何图片资源**，图标用代码画简单几何形状，
 *   文字用系统字体。
 *
 * ══════════════════════════════════════════════════════════════
 * 安全
 * ══════════════════════════════════════════════════════════════
 *   - 只往宿主里 addView 一个浮层，不改任何系统配置/设置
 *   - 关闭时把自己 removeView，不残留
 *   - 不 hook 任何全局 View 方法，不碰触摸事件分发
 */
final class CcGroupOverlay {

    private static final String TAG = "CcGroupOverlay";

    /** HC 实测值 */
    private static final int TOTAL_WIDTH_DP = 344;
    private static final int GAP_DP = 12;
    private static final int PILL_HEIGHT_DP = 72;
    private static final int HOST_MARGIN_DP = 32;
    private static final int CORNER_DP = 26;
    private static final int FADE_MS = 180;

    private CcGroupOverlay() {}

    /** 当前打开的浮层（同一时刻只允许一个，HC 也是这么做的）。 */
    private static View sActive;
    private static View sHiddenTarget;

    static boolean isShowing() {
        return sActive != null;
    }

    /**
     * 弹出展开浮层。
     *
     * @param anchor    连接组卡片（浮层挂在它的父级 host 上）
     * @param specs     要展示的磁贴 spec 列表
     * @param sink      日志
     */
    static void show(View anchor, List<String> specs, CcBigCardCorner.LogSink sink) {
        try {
            if (anchor == null || specs == null || specs.isEmpty()) {
                sink.log(android.util.Log.WARN, TAG, "show: nothing to show");
                return;
            }
            dismiss(true);

            Context ctx = anchor.getContext();
            ViewGroup host = resolveHost(anchor);
            if (host == null) {
                sink.log(android.util.Log.WARN, TAG, "show: host not found");
                return;
            }
            float d = ctx.getResources().getDisplayMetrics().density;
            int gap = dp(d, GAP_DP);

            // ── 全屏透明覆盖层 ─────────────────────────────
            final FrameLayout overlay = new FrameLayout(ctx);
            overlay.setBackgroundColor(0x00000000);
            overlay.setClickable(true);
            overlay.setFocusable(true);
            overlay.setFocusableInTouchMode(true);
            overlay.setClipChildren(true);
            overlay.setClipToPadding(true);
            overlay.setAlpha(0f);
            overlay.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { dismiss(false); }
            });
            overlay.setOnKeyListener(new View.OnKeyListener() {
                @Override public boolean onKey(View v, int keyCode, KeyEvent e) {
                    if (keyCode == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP) {
                        dismiss(false);
                        return true;
                    }
                    return false;
                }
            });

            // ── 可滚动容器 ─────────────────────────────────
            ScrollView scroll = new ScrollView(ctx);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

            int totalW = Math.min(dp(d, TOTAL_WIDTH_DP),
                    Math.max(1, host.getWidth() - dp(d, HOST_MARGIN_DP)));
            int pillH = dp(d, PILL_HEIGHT_DP);

            LinearLayout stack = new LinearLayout(ctx);
            stack.setOrientation(LinearLayout.VERTICAL);
            stack.setGravity(Gravity.CENTER_HORIZONTAL);
            stack.setClipChildren(true);
            stack.setClipToPadding(true);

            for (int i = 0; i < specs.size(); i++) {
                View pill = buildPill(ctx, specs.get(i), totalW, pillH, d);
                LinearLayout.LayoutParams lp =
                        new LinearLayout.LayoutParams(totalW, pillH);
                if (i > 0) lp.topMargin = gap;
                stack.addView(pill, lp);
            }

            scroll.addView(stack, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_HORIZONTAL));

            FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            slp.topMargin = dp(d, 84);   // 与 HC 一致：主网格顶部留白
            overlay.addView(scroll, slp);

            host.addView(overlay, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            overlay.requestFocus();
            sActive = overlay;

            // 淡入
            overlay.animate().alpha(1f).setDuration(FADE_MS)
                    .setInterpolator(new DecelerateInterpolator()).start();

            // 原面板淡出 + 微缩（HC: alpha→0, scale→0.95, 180ms）
            fadeOutAnchor(anchor);

            sink.log(android.util.Log.INFO, TAG,
                    "overlay shown: " + specs.size() + " pills, w=" + totalW);
        } catch (Throwable t) {
            sink.log(android.util.Log.WARN, TAG, "show fail: " + t);
        }
    }

    /** 关闭浮层。immediate=true 时立即移除，否则先淡出。 */
    static void dismiss(boolean immediate) {
        View v = sActive;
        sActive = null;
        View hidden = sHiddenTarget;
        sHiddenTarget = null;

        // 恢复原面板
        if (hidden != null) {
            try {
                hidden.animate().cancel();
                hidden.animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(immediate ? 0 : FADE_MS)
                        .setInterpolator(new DecelerateInterpolator()).start();
                hidden.setVisibility(View.VISIBLE);
            } catch (Throwable ignored) {
            }
        }
        if (v == null) return;
        try {
            if (immediate) {
                detach(v);
            } else {
                v.animate().alpha(0f).setDuration(FADE_MS)
                        .setInterpolator(new DecelerateInterpolator())
                        .withEndAction(new Runnable() {
                            @Override public void run() { detach(v); }
                        }).start();
                // 兜底：动画被 cancel 时 withEndAction 不会跑，
                // 那样浮层会残留在窗口上且再也关不掉。这里补一个延时移除。
                v.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (v.getParent() != null) detach(v);
                    }
                }, FADE_MS + 120L);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void detach(View v) {
        try {
            ViewGroup p = (ViewGroup) v.getParent();
            if (p != null) p.removeView(v);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 让**被点击的连接组卡片本身**淡出 + 微缩。
     *
     * ⚠ 为什么只处理 anchor 而不是整个面板：
     * 之前我写的是"宿主里第一个可见子 View"，那个判断太粗糙 ——
     * 宿主可能是 QS 主容器，第一个子 View 说不定就是整个面板，
     * 一淡出用户会看到控制中心整块消失。精度换不来收益，风险却很大。
     *
     * 只动 anchor 语义明确：用户点哪个卡片，哪个卡片就"让位"给浮层。
     */
    private static void fadeOutAnchor(View anchor) {
        try {
            if (anchor == null) return;
            sHiddenTarget = anchor;
            anchor.animate().cancel();
            anchor.setPivotX(anchor.getWidth() / 2f);
            anchor.setPivotY(anchor.getHeight() / 2f);
            anchor.animate().alpha(0.15f).scaleX(0.95f).scaleY(0.95f)
                    .setDuration(FADE_MS)
                    .setInterpolator(new DecelerateInterpolator()).start();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 找承载浮层的容器。
     *
     * 优先用 getRootView()（项目里 SignalStyler / StatusBarColor 都是这么做的）：
     * DecorView 一定是全屏的，浮层挂上去不会被父容器的尺寸/裁剪约束。
     *
     * 退路：沿 parent 链往上找第一个"至少接近全屏宽"的 ViewGroup。
     * 再不行就用 anchor 自己（此时浮层会很小，但至少不会崩）。
     */
    private static ViewGroup resolveHost(View anchor) {
        try {
            View root = anchor.getRootView();
            if (root instanceof ViewGroup) return (ViewGroup) root;
        } catch (Throwable ignored) {
        }
        int screenW = anchor.getResources().getDisplayMetrics().widthPixels;
        ViewGroup fallback = null;
        View v = anchor;
        for (int i = 0; i < 16 && v != null; i++) {
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                fallback = g;
                if (g.getWidth() >= screenW * 0.8f) return g;
            }
            Object p = v.getParent();
            v = (p instanceof View) ? (View) p : null;
        }
        return fallback != null ? fallback : (ViewGroup) anchor;
    }
    // ══════════════════════════════════════════════════════════
    // 药丸磁贴绘制
    // ══════════════════════════════════════════════════════════

    /**
     * 造一个药丸形磁贴：左侧圆形图标 + 标题 + 副标题。
     * 纯代码绘制，无图片资源。
     */
    private static View buildPill(Context ctx, String spec, int w, int h, float d) {
        final PillView pill = new PillView(ctx, spec);
        pill.setTag(spec);
        return pill;
    }

    /** 自绘的药丸磁贴。 */
    static final class PillView extends View {
        private final String spec;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sub = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path iconPath = new Path();
        private final RectF rect = new RectF();

        private String title = "";
        private String subtitle = "";

        PillView(Context ctx, String spec) {
            super(ctx);
            this.spec = spec;
            bg.setStyle(Paint.Style.FILL);
            bg.setColor(0x33FFFFFF);                 // 半透明白，贴合系统磁贴观感

            icon.setStyle(Paint.Style.FILL);
            icon.setColor(0xFFFFFFFF);

            float sp = 15f;
            text.setColor(0xFFEDEDED);
            text.setTextSize(sp * ctx.getResources().getDisplayMetrics().scaledDensity);
            text.setAntiAlias(true);

            sub.setColor(0x99EDEDED);
            sub.setTextSize(12f * ctx.getResources().getDisplayMetrics().scaledDensity);
            sub.setAntiAlias(true);

            title = labelOf(spec);
            subtitle = stateOf(spec);
            setContentDescription(title);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = h / 2f;

            rect.set(0, 0, w, h);
            canvas.drawRoundRect(rect, r, r, bg);

            // 左侧圆形图标区
            float size = h * 0.56f;
            float cx = h * 0.5f + size * 0.5f * 0.0f + size / 2f + h * 0.22f;
            float cy = h / 2f;
            float ir = size / 2f;
            icon.setColor(0xCCFFFFFF);
            canvas.drawCircle(cx, cy, ir, icon);

            // 图标：按 spec 画不同几何形状（无图片资源）
            drawGlyph(canvas, spec, cx, cy, ir * 0.52f);

            // 文字
            float tx = cx + ir + h * 0.22f;
            Paint.FontMetrics fm = text.getFontMetrics();
            float baseline = cy - (fm.ascent + fm.descent) / 2f;
            if (subtitle.isEmpty()) {
                canvas.drawText(title, tx, baseline, text);
            } else {
                canvas.drawText(title, tx, baseline - fm.descent * 0.4f, text);
                canvas.drawText(subtitle, tx, baseline + sub.getTextSize() * 1.05f, sub);
            }
        }

        /** 用简单几何图形区分不同 spec，避免引入图片资源。 */
        private void drawGlyph(Canvas canvas, String spec, float cx, float cy, float r) {
            Paint p = new Paint(icon);
            p.setColor(0xFF1A1A1A);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(2f, r * 0.28f));
            p.setStrokeCap(Paint.Cap.ROUND);
            String s = spec == null ? "" : spec;

            if (s.startsWith("wifi")) {
                // 三段弧
                for (int i = 0; i < 3; i++) {
                    float rr = r * (0.45f + i * 0.3f);
                    rect.set(cx - rr, cy - rr * 0.2f, cx + rr, cy + rr * 1.8f);
                    canvas.drawArc(rect, 200f, 140f, false, p);
                }
                p.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy + r * 0.55f, r * 0.16f, p);
            } else if (s.startsWith("cellular") || s.startsWith("data")) {
                // 四根信号柱
                p.setStyle(Paint.Style.FILL);
                for (int i = 0; i < 4; i++) {
                    float bw = r * 0.18f;
                    float bh = r * (0.35f + i * 0.22f);
                    float x = cx - r * 0.62f + i * (bw + r * 0.16f);
                    rect.set(x, cy + r * 0.6f - bh, x + bw, cy + r * 0.6f);
                    canvas.drawRoundRect(rect, bw / 2f, bw / 2f, p);
                }
            } else if (s.startsWith("bluetooth")) {
                iconPath.reset();
                iconPath.moveTo(cx - r * 0.1f, cy - r * 0.8f);
                iconPath.lineTo(cx + r * 0.45f, cy - r * 0.35f);
                iconPath.lineTo(cx - r * 0.45f, cy + r * 0.35f);
                iconPath.moveTo(cx - r * 0.1f, cy + r * 0.8f);
                iconPath.lineTo(cx + r * 0.45f, cy + r * 0.35f);
                iconPath.lineTo(cx - r * 0.45f, cy - r * 0.35f);
                canvas.drawPath(iconPath, p);
            } else if (s.startsWith("airplane")) {
                iconPath.reset();
                iconPath.moveTo(cx, cy - r * 0.85f);
                iconPath.lineTo(cx + r * 0.2f, cy - r * 0.1f);
                iconPath.lineTo(cx + r * 0.85f, cy + r * 0.35f);
                iconPath.lineTo(cx + r * 0.85f, cy + r * 0.6f);
                iconPath.lineTo(cx + r * 0.2f, cy + r * 0.35f);
                iconPath.lineTo(cx + r * 0.15f, cy + r * 0.8f);
                iconPath.lineTo(cx - r * 0.15f, cy + r * 0.8f);
                iconPath.close();
                p.setStyle(Paint.Style.FILL);
                canvas.drawPath(iconPath, p);
            } else if (s.startsWith("nfc")) {
                p.setStyle(Paint.Style.STROKE);
                for (int i = 0; i < 3; i++) {
                    float rr = r * (0.35f + i * 0.28f);
                    rect.set(cx - rr, cy - rr, cx + rr, cy + rr);
                    canvas.drawArc(rect, -60f, 120f, false, p);
                }
            } else {
                // 兜底：同心圆
                p.setStyle(Paint.Style.STROKE);
                canvas.drawCircle(cx, cy, r * 0.6f, p);
            }
        }
    }

    // ══════════════════════════════════════════════════════════
    // spec → 显示文本
    // ══════════════════════════════════════════════════════════

    private static String labelOf(String spec) {
        if (spec == null) return "";
        switch (spec) {
            case "wifi":        return "WLAN";
            case "cellular":    return "移动数据";
            case "data_switch": return "数据开关";
            case "bluetooth":   return "蓝牙";
            case "offline":     return "飞行模式";
            case "airplane":    return "飞行模式";
            case "nfc":         return "NFC";
            case "hotspot":     return "个人热点";
            case "vivo_share":  return "vivo 互传";
            case "location":    return "位置信息";
            default:            return spec;
        }
    }

    /**
     * 副标题（状态文字）。
     *
     * 目前留空 —— 真实状态需要读 TileRecord / QSTile.getState()，
     * 那是被 QS 容器管理的对象，浮层里拿不到简单句柄。
     * 首版先不显示状态，等实机确认后再补。
     */
    private static String stateOf(String spec) {
        return "";
    }

    private static int dp(float density, int v) {
        return Math.round(v * density);
    }
}
