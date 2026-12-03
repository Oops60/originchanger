package com.vivo.batteryhollow;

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
 * 视觉照搬蓝图（memory ios-style-cc-blueprint-hyperchanger）：
 *   · 整卡圆角 24dp，半透明填充（激活更亮）
 *   · 圆形图标底 46dp（窄卡 min(w-28,44)），底色 激活 0x1F000000 / 未激活 0x1FFFFFFF
 *   · 图标圆心 = 14dp 内边距 + iconD/2（左对齐）
 *   · 标题 14dp 粗体，状态 12dp，文字区 = 图标右侧
 *   · 按压缩放 0.95（120ms/180ms）
 * 原生磁贴的【状态 + 点击】由外部灌入（setTile/setListener），只换渲染外壳。
 */
public class CcIosTileCardView extends View {

    private static final float DP_CARD_RADIUS = 24f;
    private static final float DP_ICON_DIAMETER = 46f;
    private static final float DP_PADDING = 14f;
    private static final float DP_TITLE_TEXT = 15f;
    private static final float DP_STATUS_TEXT = 12f;
    private static final float DP_ICON_TEXT_GAP = 14f;

    private static final int COLOR_ICON_BG_ACTIVE = 0x2E000000;
    private static final int COLOR_ICON_BG_INACTIVE = 0x2EFFFFFF;
    private static final int COLOR_CARD_ACTIVE = 0x40FFFFFF;
    private static final int COLOR_CARD_INACTIVE = 0x2FFFFFFF;
    private static final int COLOR_CARD_STROKE = 0x24FFFFFF;
    private static final int COLOR_TEXT_PRIMARY = 0xF2FFFFFF;
    private static final int COLOR_TEXT_SECONDARY = 0xB3FFFFFF;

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
        mStatusPaint.setColor(COLOR_TEXT_SECONDARY);
        mStatusPaint.setTextSize(DP_STATUS_TEXT * mDensity);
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

    /**
     * 玻璃高光渐变（iOS 玻璃卡标志性光泽）：顶部一条由白到透明的竖向渐变，
     * 纯绘制、不改色、不叠层（在本 view 自身 onDraw 里画），符合硬规则。
     */
    private void drawGlassHighlight(Canvas canvas, float radius) {
        int w = getWidth();
        int h = getHeight();
        int top = android.graphics.Color.argb(0x2E, 0xFF, 0xFF, 0xFF);
        int mid = android.graphics.Color.argb(0x00, 0xFF, 0xFF, 0xFF);
        android.graphics.LinearGradient lg = new android.graphics.LinearGradient(
                0, 0, 0, h * 0.5f, top, mid, android.graphics.Shader.TileMode.CLAMP);
        Paint hl = new Paint(Paint.ANTI_ALIAS_FLAG);
        hl.setShader(lg);
        RectF clip = new RectF(0, 0, w, h);
        int save = canvas.save();
        try {
            // 用圆角矩形路径裁剪，避免高光溢出圆角
            android.graphics.Path p = new android.graphics.Path();
            p.addRoundRect(clip, radius, radius, android.graphics.Path.Direction.CW);
            canvas.clipPath(p);
            canvas.drawRect(clip, hl);
        } finally {
            canvas.restoreToCount(save);
        }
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

        // 1. 整卡圆角背景 + 细描边 + 顶部玻璃高光
        mCardRect.set(0, 0, w, h);
        mCardPaint.setStyle(Paint.Style.FILL);
        mCardPaint.setColor(mActive ? COLOR_CARD_ACTIVE : COLOR_CARD_INACTIVE);
        canvas.drawRoundRect(mCardRect, radius, radius, mCardPaint);
        drawGlassHighlight(canvas, radius);
        mStrokePaint.setColor(COLOR_CARD_STROKE);
        canvas.drawRoundRect(mCardRect, radius, radius, mStrokePaint);

        // 2. 圆形图标底（窄卡回退 min(w-2pad, 44dp)）
        float iconD = dp(DP_ICON_DIAMETER);
        if (w < 0.75f * h) {
            iconD = Math.min(w - 2 * pad, dp(44f));
        }
        float iconCx = pad + iconD / 2f;
        float iconCy = pad + iconD / 2f;
        mIconBgPaint.setStyle(Paint.Style.FILL);
        mIconBgPaint.setColor(mActive ? COLOR_ICON_BG_ACTIVE : COLOR_ICON_BG_INACTIVE);
        canvas.drawCircle(iconCx, iconCy, iconD / 2f, mIconBgPaint);

        // 3. 图标（居中在圆底内，留 26% 边）
        if (mIcon != null) {
            int inset = (int) (iconD * 0.26f);
            mIconBounds.set(
                    (int) (iconCx - iconD / 2f) + inset,
                    (int) (iconCy - iconD / 2f) + inset,
                    (int) (iconCx + iconD / 2f) - inset,
                    (int) (iconCy + iconD / 2f) - inset);
            mIcon.setBounds(mIconBounds);
            mIcon.setTint(COLOR_TEXT_PRIMARY);
            mIcon.draw(canvas);
        }

        // 4. 文字区（图标右侧，整体垂直居中；不瞎截断，超宽才省略）
        float textLeft = pad + iconD + dp(DP_ICON_TEXT_GAP);
        float textRight = w - pad;
        float textWidth = textRight - textLeft;
        if (textWidth > dp(20f)) {
            float titleH = mTitlePaint.getFontSpacing();
            float statusH = (mStatus.length() > 0) ? mStatusPaint.getFontSpacing() : 0f;
            float totalH = titleH + statusH;
            float centerY = h / 2f;
            float titleBase = centerY - totalH / 2f + titleH * 0.78f;
            drawSingleLine(canvas, mTitle.toString(), mTitlePaint, textLeft, titleBase, textWidth);
            if (statusH > 0) {
                float statusBase = titleBase + statusH * 0.9f;
                drawSingleLine(canvas, mStatus.toString(), mStatusPaint, textLeft, statusBase, textWidth);
            }
        }
    }

    /** 单行绘制，超宽才加省略号（避免正常长度文字被误截）。 */
    private void drawSingleLine(Canvas canvas, String s, Paint paint, float x, float y, float maxW) {
        if (s == null || s.isEmpty()) return;
        float full = paint.measureText(s);
        if (full <= maxW) {
            canvas.drawText(s, x, y, paint);
            return;
        }
        // 超宽：二分找能放下的最长前缀 + "…"
        String ell = "…";
        float ellW = paint.measureText(ell);
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (paint.measureText(s.substring(0, mid)) + ellW <= maxW) lo = mid;
            else hi = mid - 1;
        }
        if (lo > 0) canvas.drawText(s.substring(0, lo) + ell, x, y, paint);
        else canvas.drawText(ell, x, y, paint);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int minH = (int) dp(DP_ICON_DIAMETER + 2 * DP_PADDING);
        int w = resolveSize(Math.max(getSuggestedMinimumWidth(), 0), widthSpec);
        int h = resolveSize(Math.max(minH, getSuggestedMinimumHeight()), heightSpec);
        setMeasuredDimension(w, Math.max(h, minH));
    }
}