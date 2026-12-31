package com.android.originchanger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.media.AudioManager;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

/**
 * iOS 风格横向音量条（视觉照搬 MeloX 的 SceneVolumeControl / drawVolumeTrack，
 * 尺寸/间距按用户给的参考图 front-car-low.jpg 实测）：
 *  - 胶囊轨道 白 20%，已填充段 白 82%，无圆球 thumb
 *  - 常态条高 6dp，按住/拖动 8dp（120ms 补间）
 *  - 两侧喇叭用 SF Pro `speaker.wave.2.fill` 真轮廓，高 11dp，白 62%
 *  - 参考图：图标 235..263 / 1136..1199，轨道 320..1087（控件 228..1212）
 *  - 交互：点按不跳值；按住只变粗；左右滑从当前位置相对位移
 *  - 拖到两端之外有橡皮筋拉伸（单侧外鼓 13dp、上下各 5dp，松手弹簧回弹）
 */
final class IosVolumeBar extends View {

    private static final float THICK = 6f;        // dp 常态
    private static final float THICK_ACTIVE = 8f; // dp 按住
    private static final float EXTRA_H = 5f;      // dp 拉伸时单侧增厚
    private static final float EXTRA_W = 13f;     // dp 拉伸时单侧外鼓
    private static final float LEFT_PAD = 23f;    // dp 轨道左端距控件左边（参考图 320-228=92px）
    private static final float RIGHT_PAD = 32f;   // dp 轨道右端距控件右边（参考图 1212-1087=125px）
    private static final float ICON = 11f;        // dp 喇叭高（参考图 44px）
    private static final float ICON_LOW_INSET = 1.75f;   // dp 左喇叭左内缩（参考图 235-228=7px）
    private static final float ICON_HIGH_INSET = 3.25f;  // dp 右喇叭右内缩（参考图 1212-1199=13px）

    private final AudioManager am;
    private final float d;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path lowPath;
    private final Path highPath;
    private final Matrix mtx = new Matrix();
    private final RectF rect = new RectF();

    private float pressF = 0f;       // 0..1 条变粗
    private float stretchPos = 0f;   // -1..1 拉伸位移
    private float stretchVel = 0f;
    private int stretchDir = 1;
    private boolean down = false;
    private boolean dragging = false;
    private float downX = 0f;
    private float startLevel = 0f;
    private final float slop;
    private boolean animating = false;
    private long lastNanos = 0L;

    private final Choreographer.FrameCallback cb = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            long dt = lastNanos == 0L ? 16_000_000L : frameTimeNanos - lastNanos;
            if (dt <= 0L || dt > 60_000_000L) dt = 16_000_000L;
            lastNanos = frameTimeNanos;
            float dtS = dt / 1_000_000_000f;
            float target = down ? 1f : 0f;
            pressF += (target - pressF) * Math.min(1f, dtS * 14f);
            if (!dragging) {
                // 临界阻尼弹簧 ω=30（MeloX 取值：单格约 0.28s 到位）
                float omega = 30f;
                float accel = -omega * omega * stretchPos - 2f * omega * stretchVel;
                stretchVel += accel * dtS;
                stretchPos += stretchVel * dtS;
            }
            invalidate();
            boolean still = Math.abs(stretchPos) > 0.002f || Math.abs(stretchVel) > 0.02f
                    || Math.abs(pressF - target) > 0.01f;
            if (still) {
                Choreographer.getInstance().postFrameCallback(this);
            } else {
                stretchPos = 0f;
                stretchVel = 0f;
                pressF = target;
                animating = false;
                lastNanos = 0L;
                invalidate();
            }
        }
    };

    IosVolumeBar(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        slop = 8f * d;
        am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        lowPath = IosGlyphs.lowPath();
        highPath = IosGlyphs.highPath();
        setClickable(true);
        setFocusable(false);
        setContentDescription("音量");
    }

    private float leftPad() {
        return LEFT_PAD * d;
    }

    private float rightPad() {
        return RIGHT_PAD * d;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float level = 0f;
        if (am != null) {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            level = max > 0 ? cur / (float) max : 0f;
        }

        float s = Math.abs(stretchPos);
        float baseH = (THICK + (THICK_ACTIVE - THICK) * pressF) * d;
        float barH = baseH + EXTRA_H * d * s;
        float extraW = EXTRA_W * d * s;
        float left = leftPad() + (stretchDir >= 0 ? 0f : -extraW);
        float totalW = w - leftPad() - rightPad() + extraW;
        float cy = h / 2f;
        float top = cy - barH / 2f;
        float r = barH / 2f;

        // ① 轨道
        paint.setColor(0x33FFFFFF); // white 20%
        rect.set(left, top, left + totalW, top + barH);
        canvas.drawRoundRect(rect, r, r, paint);

        // ② 已填充段：左端固定半圆，右端平切，仅接近满格时圆角
        float frac = Math.max(0f, Math.min(1f, level));
        float fillW = totalW * frac;
        if (fillW > 0f) {
            paint.setColor(0xD1FFFFFF); // white 82%
            if (fillW < barH) {
                Path p = new Path();
                rect.set(left, top, left + barH, top + barH);
                p.addArc(rect, 90f, 180f);
                p.lineTo(left + fillW, top + barH);
                p.lineTo(left + fillW, top);
                p.close();
                canvas.save();
                canvas.clipRect(left, top, left + fillW, top + barH);
                canvas.drawPath(p, paint);
                canvas.restore();
            } else {
                float tail = Math.max(0f,
                        Math.min(1f, (fillW - (totalW - barH / 2f)) / (barH / 2f)));
                float rr = r * tail;
                Path p = new Path();
                rect.set(left, top, left + fillW, top + barH);
                p.addRoundRect(rect, new float[]{r, r, rr, rr, rr, rr, r, r},
                        Path.Direction.CW);
                canvas.drawPath(p, paint);
            }
        }

        // ③ 两侧喇叭
        glyphPaint.setColor(0x9EFFFFFF); // white 62%
        drawGlyph(canvas, lowPath, IosGlyphs.LOW_ASPECT, ICON * d,
                ICON_LOW_INSET * d, false, cy);
        drawGlyph(canvas, highPath, IosGlyphs.HIGH_ASPECT, ICON * d,
                ICON_HIGH_INSET * d, true, cy);
    }

    /** 以墨迹高度 boxH 等比缩放；inset 是从控件左/右边往里的内缩量。 */
    private void drawGlyph(Canvas c, Path unit, float aspect, float boxH,
                           float inset, boolean right, float cy) {
        float s = boxH;
        float gw = aspect * s;
        float dx = right ? getWidth() - inset - gw : inset;
        float dy = cy - s / 2f;
        mtx.reset();
        mtx.postScale(s, s);
        mtx.postTranslate(dx, dy);
        Path p = new Path(unit);
        p.transform(mtx);
        c.drawPath(p, glyphPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (am == null) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down = true;
                dragging = false;
                stretchVel = 0f;
                downX = e.getX();
                startLevel = currentLevel();
                ensureAnim();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (down) {
                    float dx = e.getX() - downX;
                    if (!dragging && Math.abs(dx) > slop) dragging = true;
                    if (dragging) applyLevel(startLevel + dx / trackW());
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                down = false;
                dragging = false;
                stretchVel = 0f;
                ensureAnim();
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    private float trackW() {
        float w = getWidth() - leftPad() - rightPad();
        return w > 0 ? w : 1f;
    }

    private float currentLevel() {
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        return max > 0 ? cur / (float) max : 0f;
    }

    private void ensureAnim() {
        if (!animating) {
            animating = true;
            lastNanos = 0L;
            Choreographer.getInstance().postFrameCallback(cb);
        }
    }

    /** 目标档位：越界只做橡皮筋拉伸，不回写音量。 */
    private void applyLevel(float raw) {
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        float t = raw < 0f ? 0f : (raw > 1f ? 1f : raw);
        if (max > 0) {
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(t * max), 0);
            } catch (Throwable ignored) {
            }
        }
        if (raw > 1f) {
            float over = raw - 1f;
            stretchPos = (1f - 1f / (1f + over * 2.5f));
            stretchDir = 1;
        } else if (raw < 0f) {
            float over = -raw;
            stretchPos = -(1f - 1f / (1f + over * 2.5f));
            stretchDir = -1;
        } else {
            stretchPos = 0f;
        }
        invalidate();
    }
}
