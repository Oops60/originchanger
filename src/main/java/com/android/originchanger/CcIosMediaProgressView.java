package com.android.originchanger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

/**
 * iOS 风格媒体进度条（自绘 View）—— 移植自 HyperChanger 的 MediaProgressView。
 *
 * 纯 Canvas 绘制（照搬 onDraw 明文逻辑）：
 *   · 细线轨道 drawLine(trackLeft,y,trackRight,y, mTrack)，粗细 dp*4
 *   · 填充 drawLine(start,y,fillEnd,y, mFill) 按 position/total 比例，支持 RTL
 *   · 圆点 thumb 半径 拖拽7dp / 静止5dp
 *   · 时间文本 当前左对齐 / 总时长右对齐，y=progressY + dp*20，字号 11dp 灰色 0xFF9A9A9A
 *   · 高度 = dp*30 + padding + 文字高
 *
 * 数据由外部灌入（setPosition/setTotal/setDragging），支持拖拽 seek（回调 onSeekTo）。
 * 纯 android.graphics，不依赖 MIUI/vivo 私有 API，可移植。
 */
public class CcIosMediaProgressView extends View {

    private static final String TAG = "CcIosMediaProg";

    private final float mDp;
    private final Paint mTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mThumb = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mText = new Paint(Paint.ANTI_ALIAS_FLAG);

    private long mPosition = 0;   // 当前播放位置（毫秒）
    private long mTotal = 0;      // 总时长（毫秒）
    private boolean mDragging = false;
    private float mDragFraction = -1f; // 拖拽时的临时进度（-1=非拖拽）

    /** 拖拽 seek 回调（外部接到媒体会话的 seekTo）。 */
    public interface SeekListener {
        void onSeekTo(float fraction); // 0..1
    }
    private SeekListener mSeekListener;

    public CcIosMediaProgressView(Context context) {
        super(context);
        mDp = context.getResources().getDisplayMetrics().density;
        initPaints();
        setWillNotDraw(false);
        setupTouch();
    }

    private void initPaints() {
        float strokeWidth = mDp * 4f;
        // 轨道：半透明白（淡）
        mTrack.setColor(0x33FFFFFF);
        mTrack.setStrokeWidth(strokeWidth);
        mTrack.setStrokeCap(Paint.Cap.ROUND);
        // 填充：白（照搬 mFill 色调，白亮）
        mFill.setColor(0xE5FFFFFF);
        mFill.setStrokeWidth(strokeWidth);
        mFill.setStrokeCap(Paint.Cap.ROUND);
        // thumb：白
        mThumb.setColor(0xFFFFFFFF);
        mThumb.setAntiAlias(true);
        // 时间文本：灰色 11dp（照搬 0xFF9A9A9A）
        mText.setColor(0xFF9A9A9A);
        mText.setTextSize(11f * mDp);
    }

    private float dp(float v) {
        return v * mDp;
    }

    public void setPosition(long position) {
        mPosition = position;
        invalidate();
    }

    public void setTotal(long total) {
        mTotal = total;
        invalidate();
    }

    public void setDragging(boolean dragging) {
        mDragging = dragging;
        invalidate();
    }

    public void setSeekListener(SeekListener l) {
        mSeekListener = l;
    }

    private void setupTouch() {
        setOnTouchListener((v, event) -> {
            float x = event.getX();
            int w = getWidth();
            if (w <= 0) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDragging = true;
                    mDragFraction = clamp01(x / w);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    mDragFraction = clamp01(x / w);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (mDragFraction >= 0 && mSeekListener != null) {
                        mSeekListener.onSeekTo(mDragFraction);
                    }
                    mDragging = false;
                    mDragFraction = -1f;
                    invalidate();
                    return true;
            }
            return false;
        });
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float pad = dp(16f);          // 轨道左右内边距
        float trackLeft = pad;
        float trackRight = w - pad;
        float trackY = dp(8f);        // 进度线 y（顶部留 thumb 半径空间）

        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;

        // 1. 轨道线
        canvas.drawLine(trackLeft, trackY, trackRight, trackY, mTrack);

        // 2. 计算进度比例（拖拽用临时值，否则 position/total）
        float fraction;
        if (mDragFraction >= 0) {
            fraction = mDragFraction;
        } else if (mTotal > 0 && mPosition >= 0) {
            fraction = (float) mPosition / (float) mTotal;
        } else {
            fraction = 0f;
        }
        fraction = clamp01(fraction);

        // 3. 填充线（按比例，支持 RTL）
        float fillWidth = (trackRight - trackLeft) * fraction;
        float fillEnd = rtl ? trackRight - fillWidth : fillWidth + trackLeft;
        if (fraction > 0f) {
            float start = rtl ? trackRight : trackLeft;
            canvas.drawLine(start, trackY, fillEnd, trackY, mFill);
        }

        // 4. thumb 圆点（拖拽 7dp / 静止 5dp）
        float thumbRadius = (mDragging ? 7f : 5f) * mDp;
        canvas.drawCircle(fillEnd, trackY, thumbRadius, mThumb);

        // 5. 时间文本：当前左 / 总时长右，y = trackY + dp*20
        float timeY = trackY + dp(20f);
        String cur = formatTime(mPosition);
        String total = formatTime(mTotal);
        String left = rtl ? total : cur;
        String right = rtl ? cur : total;
        canvas.drawText(left, pad, timeY, mText);
        float rightW = mText.measureText(right);
        canvas.drawText(right, trackRight - rightW, timeY, mText);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = resolveSize((int) dp(200f), widthSpec);
        int textH = (int) mText.getFontSpacing();
        int contentH = (int) (dp(30f) + getPaddingTop() + getPaddingBottom() + textH);
        int h = resolveSize(Math.max(contentH, getSuggestedMinimumHeight()), heightSpec);
        setMeasuredDimension(w, Math.max(h, (int) dp(40f)));
    }

    /** 毫秒 → m:ss 格式。 */
    private static String formatTime(long ms) {
        if (ms < 0) ms = 0;
        long totalSec = ms / 1000L;
        long m = totalSec / 60L;
        long s = totalSec % 60L;
        return m + ":" + (s < 10 ? "0" : "") + s;
    }
}