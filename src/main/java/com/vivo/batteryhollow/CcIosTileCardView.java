package com.vivo.batteryhollow;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;

/**
 * iOS 风格磁贴卡片（自绘 View）—— 移植自 HyperChanger 的 CCNewTileCardView。
 *
 * 这是"渲染外壳"：只负责把一张磁贴画成 iOS 风格（圆角卡 + 圆形图标底 + 标题/状态），
 * 不持有任何 OriginOS 逻辑。原生磁贴的【状态数据 + 点击回调】由外部灌进来（setTile / setListener），
 * 点击时回调出去给原生磁贴的 toggle 逻辑 —— 交互照旧，只换外观。
 *
 * 尺寸全部照搬 HyperChanger CCNewTileCardView 的明文 dp（见 memory
 * ios-style-cc-blueprint-hyperchanger）：
 *   卡片圆角 24dp；圆形图标底直径 46dp；内边距 14dp；标题 14dp 粗体；状态 12dp；
 *   图标底色 激活 0x1F000000(黑12%) / 未激活 0x1FFFFFFF(白12%)；按压缩放 0.95。
 *
 * 纯 android.graphics.Canvas 绘制，不依赖 MIUI/vivo 私有 API，可移植。
 * 玻璃材质（模糊）本阶段先不叠（避免"叠层"问题），用半透明卡底 + 细描边模拟 iOS 质感；
 * 后续如需真模糊再评估 RenderEffect。
 */
public class CcIosTileCardView extends View {

    private static final String TAG = "CcIosTile";

    // ===== 照搬 HyperChanger 的尺寸（dp）=====
    private static final float DP_CARD_RADIUS = 24f;   // 卡片圆角
    private static final float DP_ICON_DIAMETER = 46f; // 圆形图标底直径
    private static final float DP_PADDING = 14f;       // 内边距
    private static final float DP_TITLE_TEXT = 14f;    // 标题字号（粗体）
    private static final float DP_STATUS_TEXT = 12f;   // 状态字号
    private static final float DP_ICON_TEXT_GAP = 12f; // 图标区与文字区水平间距

    // ===== 颜色（照搬 HyperChanger）=====
    private static final int COLOR_ICON_BG_ACTIVE = 0x1F000000;   // 黑 12%
    private static final int COLOR_ICON_BG_INACTIVE = 0x1FFFFFFF; // 白 12%
    private static final int COLOR_CARD_ACTIVE = 0x33FFFFFF;      // 激活卡底（半透明白）
    private static final int COLOR_CARD_INACTIVE = 0x26FFFFFF;    // 未激活卡底（更淡）
    private static final int COLOR_CARD_STROKE = 0x1AFFFFFF;      // 细描边（淡白）
    private static final int COLOR_TEXT_PRIMARY = 0xF2FFFFFF;     // 标题（近白）
    private static final int COLOR_TEXT_SECONDARY = 0xB3FFFFFF;   // 状态（次级白）

    private final float mDensity;
    private final Paint mCardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mIconBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTitlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStatusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mCardRect = new RectF();
    private final Rect mIconBounds = new Rect();

    // ===== 磁贴数据（由外部灌入）=====
    private CharSequence mTitle = "";
    private CharSequence mStatus = "";
    private Drawable mIcon = null;
    private boolean mActive = false;
    private float mPressScale = 1f; // 按压动画缩放

    // ===== 点击回调（透传给原生磁贴逻辑）=====
    public interface TileListener {
        void onTileClick(View v);
        void onTileLongClick(View v);
    }
    private TileListener mListener;

    public CcIosTileCardView(Context context) {
        super(context);
        mDensity = context.getResources().getDisplayMetrics().density;
        initPaints();
        setClickable(true);
        setLongClickable(true);
        setWillNotDraw(false);
        // 按压动画（照搬 0.95 缩放）
        setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    animatePress(0.95f);
                    break;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    animatePress(1f);
                    break;
            }
            return false; // 不消费，让 click/longclick 正常触发
        });
    }

    private void initPaints() {
        mStrokePaint.setStyle(Paint.Style.STROKE);
        mStrokePaint.setStrokeWidth(Math.max(1f, mDensity * 0.75f));
        mTitlePaint.setFakeBoldText(true);
        mTitlePaint.setColor(COLOR_TEXT_PRIMARY);
        mTitlePaint.setTextSize(DP_TITLE_TEXT * mDensity);
        mStatusPaint.setColor(COLOR_TEXT_SECONDARY);
        mStatusPaint.setTextSize(DP_STATUS_TEXT * mDensity);
    }

    private float dp(float v) {
        return v * mDensity;
    }

    /** 灌入磁贴数据（原生磁贴状态 → 自绘外观）。 */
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
        // 统一在这里接原生 click/longclick，转发给 listener
        super.setOnClickListener(v -> {
            if (mListener != null) mListener.onTileClick(v);
        });
        super.setOnLongClickListener(v -> {
            if (mListener != null) mListener.onTileLongClick(v);
            return true;
        });
    }

    private void animatePress(float target) {
        animate().cancel();
        animate().scaleX(target).scaleY(target)
                .setDuration(target < 1f ? 120 : 180)
                .start();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float pad = dp(DP_PADDING);
        float radius = dp(DP_CARD_RADIUS);

        // 1. 整卡圆角背景（照搬 drawRoundRect(mRect, r, r, mFill)）
        mCardRect.set(0, 0, w, h);
        mCardPaint.setStyle(Paint.Style.FILL);
        mCardPaint.setColor(mActive ? COLOR_CARD_ACTIVE : COLOR_CARD_INACTIVE);
        canvas.drawRoundRect(mCardRect, radius, radius, mCardPaint);
        // 细描边（iOS 质感）
        mStrokePaint.setColor(COLOR_CARD_STROKE);
        canvas.drawRoundRect(mCardRect, radius, radius, mStrokePaint);

        // 2. 圆形图标底（照搬 drawCircle(iconCx, iconCy, iconD/2, mIconBg)）
        float iconD = dp(DP_ICON_DIAMETER);
        // 窄卡回退：min(w - 2*pad, 44dp) —— 照搬 HyperChanger 窄卡逻辑
        if (w < 0.75f * h) {
            iconD = Math.min(w - 2 * pad, dp(44f));
        }
        float iconCx = pad + iconD / 2f;
        float iconCy = pad + iconD / 2f;
        mIconBgPaint.setStyle(Paint.Style.FILL);
        mIconBgPaint.setColor(mActive ? COLOR_ICON_BG_ACTIVE : COLOR_ICON_BG_INACTIVE);
        canvas.drawCircle(iconCx, iconCy, iconD / 2f, mIconBgPaint);

        // 3. 画图标（居中在圆形底内）
        if (mIcon != null) {
            int inset = (int) (iconD * 0.28f); // 图标在圆内留边
            mIconBounds.set(
                    (int) (iconCx - iconD / 2f) + inset,
                    (int) (iconCy - iconD / 2f) + inset,
                    (int) (iconCx + iconD / 2f) - inset,
                    (int) (iconCy + iconD / 2f) - inset);
            mIcon.setBounds(mIconBounds);
            // 激活态图标着色（用卡片文字色，简单处理）
            mIcon.setTint(COLOR_TEXT_PRIMARY);
            mIcon.draw(canvas);
        }

        // 4. 文字区（图标右侧，垂直居中）—— 照搬标题 14dp 粗体 + 状态 12dp
        float textLeft = pad + iconD + dp(DP_ICON_TEXT_GAP);
        float textRight = w - pad;
        float textWidth = textRight - textLeft;
        if (textWidth > 0) {
            float textCenterY = h / 2f;
            // 标题
            float titleH = mTitlePaint.getFontSpacing();
            float statusH = mStatus.isEmpty() ? 0 : mStatusPaint.getFontSpacing();
            float totalH = titleH + statusH;
            float y = textCenterY - totalH / 2f + titleH * 0.8f;
            drawEllipsized(canvas, mTitle, mTitlePaint, textLeft, y, textWidth);
            // 状态
            if (statusH > 0) {
                y += titleH * 0.6f + statusH * 0.4f;
                drawEllipsized(canvas, mStatus, mStatusPaint, textLeft, y, textWidth);
            }
        }
    }

    /** 单行省略绘制（超出宽度截断加 …）。 */
    private void drawEllipsized(Canvas canvas, CharSequence text, Paint paint,
                                float x, float y, float maxWidth) {
        if (text == null || text.length() == 0) return;
        String s = text.toString();
        int count = paint.breakText(s, 0, s.length(), true, maxWidth, null);
        if (count < s.length() && count > 1) {
            // 留位置给省略号
            int ellipsisCount = paint.breakText("…", 0, 1, true,
                    paint.measureText("…"), null);
            String trimmed = s.substring(0, Math.max(1, count - 1));
            canvas.drawText(trimmed + "…", x, y, paint);
        } else {
            canvas.drawText(s, 0, count, x, y, paint);
        }
    }

    /** 供注入方在 onCreateViewHolder 后调用：确保 View 测量正常。 */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // 高度 = 单元宽（正方格），由外部 LayoutManager 决定；这里给个默认最小高度
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int minH = (int) dp(DP_ICON_DIAMETER + 2 * DP_PADDING);
        int h = resolveSize(Math.max(minH, getSuggestedMinimumHeight()), heightMeasureSpec);
        setMeasuredDimension(
                resolveSize(Math.max(getSuggestedMinimumWidth(), 0), widthMeasureSpec),
                Math.max(h, minH));
    }
}