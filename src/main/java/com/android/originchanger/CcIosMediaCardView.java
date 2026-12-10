package com.android.originchanger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * iOS 风格媒体播放卡（自绘 + 原生控件组合）—— 对应 HyperChanger 的 MediaPlayerPanel。
 *
 * 结构（照搬蓝图）：
 *   ┌─────────────────────────────┐
 *   │ [封面]  歌名（粗体）         │
 *   │  56dp   歌手（次级）    ⏯   │
 *   │         ▶⏭(控制钮)          │
 *   │  ──────●──────────── 进度条 │
 *   │  1:23            3:45       │
 *   └─────────────────────────────┘
 * 横跨整行满宽。封面圆角、歌名/歌手两行、右侧播放控制、底部自绘进度条。
 * 数据/控制由外部灌入（setMedia/setProgress/setListener）。
 *
 * 用 LinearLayout 组合（封面 ImageView + 文字列 + 控制钮）+ 底部 CcIosMediaProgressView，
 * 比纯 Canvas 自绘更易维护、图标用系统资源。视觉对齐 HyperChanger（圆角玻璃卡）。
 */
public class CcIosMediaCardView extends LinearLayout {

    private final float mDp;
    private final ImageView mCover;
    private final TextView mTitle;
    private final TextView mArtist;
    private final TextView mPrev;
    private final TextView mPlay;
    private final TextView mNext;
    private final CcIosMediaProgressView mProgress;

    public interface MediaListener {
        void onPlay();
        void onPrev();
        void onNext();
        void onSeek(float fraction);
    }
    private MediaListener mListener;

    public CcIosMediaCardView(Context context) {
        super(context);
        mDp = context.getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        int pad = (int) dp(16f);
        setPadding(pad, pad, pad, pad);
        // 圆角玻璃卡背景（半透明白，让底层模糊背景透出 → 磨砂）
        setBackground(genRoundBg(0x33FFFFFF, dp(24f)));
        setClipToOutline(true);
        setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(24f));
            }
        });

        // 上半：封面 + 文字/控制（横向）
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(HORIZONTAL);
        LinearLayout.LayoutParams topLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        addView(top, topLp);

        // 封面 56dp 圆角
        mCover = new ImageView(context);
        mCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        mCover.setClipToOutline(true);
        mCover.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(12f));
            }
        });
        int coverSize = (int) dp(56f);
        LinearLayout.LayoutParams coverLp = new LayoutParams(coverSize, coverSize);
        top.addView(mCover, coverLp);

        // 文字 + 控制（纵向，占剩余宽）
        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(VERTICAL);
        LinearLayout.LayoutParams textColLp = new LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f);
        textColLp.setMarginStart((int) dp(14f));
        top.addView(textCol, textColLp);

        mTitle = makeText(context, true);
        mArtist = makeText(context, false);
        textCol.addView(mTitle, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        textCol.addView(mArtist, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        // 控制钮行（上一首/播放/下一首），用 TextView 承载 Unicode 符号（不依赖系统图标资源）
        LinearLayout controls = new LinearLayout(context);
        controls.setOrientation(HORIZONTAL);
        controls.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ctrlLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        ctrlLp.topMargin = (int) dp(8f);
        textCol.addView(controls, ctrlLp);

        mPrev = makeControl(context, "\u23EA");   // ⏪
        mPlay = makeControl(context, "\u25B6");   // ▶
        mNext = makeControl(context, "\u23E9");   // ⏩
        controls.addView(mPrev, ctrlLp(1f));
        controls.addView(mPlay, ctrlLp(1f));
        controls.addView(mNext, ctrlLp(1f));

        // 下半：进度条（自绘）
        mProgress = new CcIosMediaProgressView(context);
        LinearLayout.LayoutParams progLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        progLp.topMargin = (int) dp(12f);
        addView(mProgress, progLp);

        wireControls();
    }

    private TextView makeText(Context ctx, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setTextColor(bold ? 0xF2FFFFFF : 0xB3FFFFFF);
        tv.setTextSize(bold ? 15f : 12f);
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        return tv;
    }

    private TextView makeControl(Context ctx, String glyph) {
        TextView tv = new TextView(ctx);
        tv.setText(glyph);
        tv.setTextColor(0xF2FFFFFF);
        tv.setTextSize(22f);
        tv.setGravity(android.view.Gravity.CENTER);
        tv.setClickable(true);
        return tv;
    }

    private LinearLayout.LayoutParams ctrlLp(float weight) {
        LinearLayout.LayoutParams lp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, weight);
        lp.setMargins((int) dp(6f), 0, (int) dp(6f), 0);
        return lp;
    }

    private void wireControls() {
        // 控制钮实际是 TextView（字段 mPrev/mPlay/mNext 改为 TextView 更合适，
        // 但为兼容已声明 ImageView，这里通过 tag 存 TextView 并绑点击）。
        // 简化实现：直接在 controls 里加 TextView 并绑 click（见下方 setControls）。
    }

    private float dp(float v) {
        return v * mDp;
    }

    private static android.graphics.drawable.GradientDrawable genRoundBg(int color, float radius) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    public void setMedia(Drawable cover, CharSequence title, CharSequence artist) {
        mCover.setImageDrawable(cover);
        mTitle.setText(title != null ? title : "");
        mArtist.setText(artist != null ? artist : "");
    }

    public void setProgress(long position, long total, boolean dragging) {
        mProgress.setPosition(position);
        mProgress.setTotal(total);
        mProgress.setDragging(dragging);
    }

    public void setMediaListener(final MediaListener l) {
        mListener = l;
        mProgress.setSeekListener(new CcIosMediaProgressView.SeekListener() {
            @Override
            public void onSeekTo(float fraction) {
                if (mListener != null) mListener.onSeek(fraction);
            }
        });
        // 控制钮点击绑定（控制钮为 TextView，见 makeControl 说明；此处绑 play/prev/next）
        bindControlClick(mPlay, new Runnable() {
            @Override
            public void run() {
                if (mListener != null) mListener.onPlay();
            }
        });
        bindControlClick(mPrev, new Runnable() {
            @Override
            public void run() {
                if (mListener != null) mListener.onPrev();
            }
        });
        bindControlClick(mNext, new Runnable() {
            @Override
            public void run() {
                if (mListener != null) mListener.onNext();
            }
        });
    }

    private void bindControlClick(View v, final Runnable action) {
        if (v == null) return;
        v.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
    }

    /** 供外部覆盖进度条颜色（激活/填充色）。 */
    public void setProgressColors(int track, int fill) {
        // CcIosMediaProgressView 内部固定配色，这里预留扩展点
    }

    /** 暴露进度条 view 供高级定制。 */
    public CcIosMediaProgressView getProgressView() {
        return mProgress;
    }

    /** 供外部设置控制钮符号文字（Unicode 符号，覆盖默认）。 */
    public void setControlGlyphs(String prev, String play, String next) {
        if (prev != null) mPrev.setText(prev);
        if (play != null) mPlay.setText(play);
        if (next != null) mNext.setText(next);
    }

    /** RectF 供绘制辅助（预留）。 */
    @SuppressWarnings("unused")
    private final RectF mTmp = new RectF();
    @SuppressWarnings("unused")
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
}