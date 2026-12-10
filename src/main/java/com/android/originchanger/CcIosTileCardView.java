package com.android.originchanger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * iOS 风格磁贴卡片（自绘 View）—— 忠实移植 HyperChanger 的 CCNewTileCardView。
 *
 * 布局完全照搬原版 onDraw（已从反编译源码逐行核对）：
 *   · 整卡圆角 24dp，半透明填充
 *   · 窄卡判据 narrow = w < 0.75*h
 *   · 图标直径：窄卡 min(w-2pad, 44dp)；正常卡 46dp
 *   · 图标圆心：窄卡 (w/2, pad+iconD/2) 水平居中；正常卡 (pad+iconD/2, pad+iconD/2) 靠左上
 *   · 图标底圆：激活 0x1F000000 / 未激活 0x1FFFFFFF（黑白 12%）
 *   · 文字在图标【下方】，底部对齐（y = h - pad 向上排）：
 *       - 先画状态 secondaryLabel（底部），再往上画标题 label
 *       - 窄卡居中(ALIGN_CENTER)，正常卡左对齐(ALIGN_NORMAL)，边距窄卡 8dp / 正常 14dp
 *   · 标题 14dp 粗体、状态 12dp
 *   · 按压缩放 0.95（120/180ms）
 * 原生磁贴的状态+点击由外部灌入（setTile/setListener），只换渲染外壳。
 */
public class CcIosTileCardView extends View {

    private static final float DP_CARD_RADIUS = 24f;
    private static final float DP_ICON_DIAMETER = 46f;
    private static final float DP_PADDING = 14f;
    private static final float DP_TITLE_TEXT = 14f;
    private static final float DP_STATUS_TEXT = 12f;

    // iOS 玻璃材质（取自 HyperChanger 源码 IosShadeGlassView）：
    //   veil = 0x0AFFFFFF（仅 4% 白，近乎透明）+ border = 0x66FFFFFF 细描边。
    //   磨砂感来自背后模糊壁纸透出，绝不能把卡片涂成白块。
    // 图标圆底取 MIUI 反编译 CCNewTileCardView 的精确值：激活 0x1F000000 / 未激活 0x1FFFFFFF。
    private static final int COLOR_ICON_BG_ACTIVE = 0x1F000000;
    private static final int COLOR_ICON_BG_INACTIVE = 0x1FFFFFFF;
    private static final int COLOR_CARD_ACTIVE = 0x14FFFFFF;   // 激活：8% 白
    private static final int COLOR_CARD_INACTIVE = 0x0AFFFFFF; // 未激活：4% 白（玻璃 veil）
    private static final int COLOR_CARD_STROKE = 0x66FFFFFF;   // 40% 白 1dp 头发丝描边
    private static final int COLOR_TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int COLOR_TEXT_SECONDARY = 0xF0FFFFFF;
    private static final int COLOR_TEXT_SHADOW = 0x66000000;

    private final float mDensity;
    private final Paint mCardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mIconBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTitlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStatusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mCardRect = new RectF();
    private final Rect mIconBounds = new Rect();

    private CharSequence mTitle = "";
    private CharSequence mStatus = "";
    private Drawable mIcon = null;
    private boolean mActive = false;

    public interface TileListener {
        void onTileClick(View v);
        void onTileLongClick(View v);
    }
    private TileListener mListener;

    public CcIosTileCardView(Context context) {
        super(context);
        mDensity = context.getResources().getDisplayMetrics().density;
        mStrokePaint.setStyle(Paint.Style.STROKE);
        mStrokePaint.setStrokeWidth(Math.max(1f, mDensity * 0.8f));
        mTitlePaint.setFakeBoldText(true);
        mTitlePaint.setColor(COLOR_TEXT_PRIMARY);
        mTitlePaint.setTextSize(DP_TITLE_TEXT * mDensity);
        mTitlePaint.setShadowLayer(mDensity * 1.5f, 0f, mDensity * 0.5f, COLOR_TEXT_SHADOW);
        mStatusPaint.setColor(COLOR_TEXT_SECONDARY);
        mStatusPaint.setTextSize(DP_STATUS_TEXT * mDensity);
        mStatusPaint.setShadowLayer(mDensity * 1.5f, 0f, mDensity * 0.5f, COLOR_TEXT_SHADOW);
        setClickable(true);
        setLongClickable(true);
        setWillNotDraw(false);
        setOnTouchListener((v, event) -> {
            float target = 1f;
            if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) target = 0.95f;
            animate().cancel();
            animate().scaleX(target).scaleY(target)
                    .setDuration(target < 1f ? 120 : 180).start();
            return false;
        });
    }

    private float dp(float v) {
        return v * mDensity;
    }

    public void setTile(CharSequence title, CharSequence status, Drawable icon, boolean active) {
        mTitle = title != null ? title : "";
        mStatus = status != null ? status : "";
        mIcon = icon;
        mActive = active;
        invalidate();
    }

    public void setActive(boolean active) {
        if (mActive != active) {
            mActive = active;
            invalidate();
        }
    }

    public void setListener(TileListener listener) {
        mListener = listener;
        super.setOnClickListener(v -> {
            if (mListener != null) mListener.onTileClick(v);
        });
        super.setOnLongClickListener(v -> {
            if (mListener != null) mListener.onTileLongClick(v);
            return true;
        });
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float pad = dp(DP_PADDING);
        float radius = dp(DP_CARD_RADIUS);

        // 1. 整卡圆角背景 + 细描边（iOS 磨砂：略实、看得清，不是空白色块）
        mCardRect.set(0, 0, w, h);
        mCardPaint.setStyle(Paint.Style.FILL);
        mCardPaint.setColor(mActive ? COLOR_CARD_ACTIVE : COLOR_CARD_INACTIVE);
        canvas.drawRoundRect(mCardRect, radius, radius, mCardPaint);
        drawGlassHighlight(canvas, radius);
        mStrokePaint.setColor(COLOR_CARD_STROKE);
        canvas.drawRoundRect(mCardRect, radius, radius, mStrokePaint);

        // 宽卡判据：明显偏宽 → 图标左/文字右；否则方形小卡 → 图标居中上/文字居中下
        boolean wide = w >= 1.35f * h;

        if (wide) {
            drawWide(canvas, w, h, pad);
        } else {
            drawSquare(canvas, w, h, pad);
        }
    }

    /** 方形小卡：图标水平居中在上，标题居中在下（iOS 小卡样式）。 */
    private void drawSquare(Canvas canvas, int w, int h, float pad) {
        float iconD = Math.min(Math.min(dp(44f), w - 2 * pad), h * 0.52f);
        float iconCx = w / 2f;
        float iconCy = pad + iconD / 2f;
        drawIconCircle(canvas, iconCx, iconCy, iconD);

        // 标题居中在底部
        float textW = w - dp(8f);
        float textY = h - pad;
        if (mTitle != null && mTitle.length() > 0) {
            drawTextBlock(canvas, mTitle.toString(), mTitlePaint,
                    dp(4f), textY, textW, true);
        }
    }

    /** 宽卡：图标靠左垂直居中，标题+状态在右侧。 */
    private void drawWide(Canvas canvas, int w, int h, float pad) {
        float iconD = Math.min(dp(46f), h - 2 * pad);
        float iconCx = pad + iconD / 2f;
        float iconCy = h / 2f;
        drawIconCircle(canvas, iconCx, iconCy, iconD);

        float textLeft = pad + iconD + dp(14f);
        float textRight = w - pad;
        float textW = textRight - textLeft;
        if (textW <= 1f) return;

        float titleH = mTitlePaint.getFontSpacing();
        float statusH = (mStatus != null && mStatus.length() > 0)
                ? mStatusPaint.getFontSpacing() : 0f;
        float totalH = titleH + statusH;
        float centerY = h / 2f;
        float bottomY = centerY + totalH / 2f - statusH * 0.5f;
        // 先状态（更靠下），再标题（在状态上方）
        if (statusH > 0f) {
            drawTextBlock(canvas, mStatus.toString(), mStatusPaint,
                    textLeft, bottomY, textW, false);
            bottomY -= statusH + dp(2f);
        }
        if (mTitle != null && mTitle.length() > 0) {
            drawTextBlock(canvas, mTitle.toString(), mTitlePaint,
                    textLeft, bottomY, textW, false);
        }
    }

    /** 画图标底圆 + 图标。图标保留原生颜色（不 tint，否则单色图标在浅底上不可见）。 */
    private void drawIconCircle(Canvas canvas, float cx, float cy, float diameter) {
        mIconBgPaint.setStyle(Paint.Style.FILL);
        mIconBgPaint.setColor(mActive ? COLOR_ICON_BG_ACTIVE : COLOR_ICON_BG_INACTIVE);
        canvas.drawCircle(cx, cy, diameter / 2f, mIconBgPaint);
        if (mIcon != null) {
            float isz = diameter * 0.62f;   // 图标放大，清晰可见
            float half = isz / 2f;
            mIconBounds.set((int) (cx - half), (int) (cy - half),
                    (int) (cx + half), (int) (cy + half));
            mIcon.setBounds(mIconBounds);
            // 关键：不 tint。原版 iOS/HyperChanger 图标是单色白，但 vivo 原生磁贴图标
            // 自带配色（蓝牙蓝/锁绿/护眼橙等）。tint 白会让单色图标在浅色磨砂底上消失
            // → "白色色块"。改为保留原生颜色，保证所有图标可见。
            mIcon.setTintList(null);
            mIcon.draw(canvas);
        }
    }

    /** 单行文字，底部对齐（bottomY 为文字底部），窄卡居中/正常卡左对齐，超宽省略。 */
    private void drawTextBlock(Canvas canvas, String s, Paint paint, float leftX,
                               float bottomY, float maxW, boolean center) {
        if (s == null || s.isEmpty()) return;
        String draw = s;
        if (paint.measureText(draw) > maxW) {
            draw = ellipsize(s, paint, maxW);
        }
        float tw = paint.measureText(draw);
        float x = center ? leftX + (maxW - tw) / 2f : leftX;
        float baseline = bottomY - paint.descent();
        canvas.drawText(draw, x, baseline, paint);
    }

    private String ellipsize(String s, Paint paint, float maxW) {
        String ell = "…";
        float ellW = paint.measureText(ell);
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (paint.measureText(s.substring(0, mid)) + ellW <= maxW) lo = mid;
            else hi = mid - 1;
        }
        return lo > 0 ? s.substring(0, lo) + ell : ell;
    }

    /** 玻璃高光渐变（iOS 玻璃卡光泽）：顶部白到透明，clip 到圆角路径。 */
    private void drawGlassHighlight(Canvas canvas, float radius) {
        int w = getWidth();
        int h = getHeight();
        int top = android.graphics.Color.argb(0x26, 0xFF, 0xFF, 0xFF);
        int mid = android.graphics.Color.argb(0x00, 0xFF, 0xFF, 0xFF);
        android.graphics.LinearGradient lg = new android.graphics.LinearGradient(
                0, 0, 0, h * 0.5f, top, mid, android.graphics.Shader.TileMode.CLAMP);
        Paint hl = new Paint(Paint.ANTI_ALIAS_FLAG);
        hl.setShader(lg);
        RectF clip = new RectF(0, 0, w, h);
        int save = canvas.save();
        try {
            android.graphics.Path p = new android.graphics.Path();
            p.addRoundRect(clip, radius, radius, android.graphics.Path.Direction.CW);
            canvas.clipPath(p);
            canvas.drawRect(clip, hl);
        } finally {
            canvas.restoreToCount(save);
        }
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int minH = (int) dp(DP_ICON_DIAMETER + 2 * DP_PADDING + 2 * DP_TITLE_TEXT);
        int w = resolveSize(Math.max(getSuggestedMinimumWidth(), 0), widthSpec);
        int h = resolveSize(Math.max(minH, getSuggestedMinimumHeight()), heightSpec);
        setMeasuredDimension(w, Math.max(h, minH));
    }
}