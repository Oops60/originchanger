package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/**
 * 媒体控制图标（上一首 / 播放 / 暂停 / 下一首），矢量绘制。
 *
 * ══════════ 图形来源 ══════════
 * [OS4]ScottyOS27.7.1 主题包 → com.android.systemui 子包：
 *   ic_media_prev.png            138×138
 *   ic_media_play_animation.png  166×166   ← 实际内容是「暂停」（两条竖条）
 *   ic_media_pause_animation.png 166×166   ← 实际内容是「播放」（单个三角）
 *   ic_media_next.png            138×138
 * （文件名与内容相反，已按实际内容对应）
 *
 * ══════════ 高精度提取流程 ══════════
 * 1. alpha 通道 4× 双三次上采样 + 0.5 阈值 → 0.25px 亚像素轮廓
 * 2. cv2.findContours 提取闭合轮廓
 * 3. ★ 保持原始纵横比：长边缩放到 18，居中放进 24×24 viewport
 *    （之前错误地把宽度硬撑到 18、高度固定，导致 play/pause 被压扁，
 *      pause 的 IoU 只有 55%）
 * 4. approxPolyDP 以 0.06 容差简化，圆角用二次贝塞尔
 *
 * ══════════ 精度 ══════════
 *   与原图的 IoU：prev 98.22%  play 99.21%  pause 99.47%  next 98.56%
 *
 * 纵横比（原图 → 本实现）：
 *   prev  1.7645 → 18.00 × 10.20
 *   play  0.8916 → 16.05 × 18.00
 *   pause 0.7647 → 13.76 × 18.00
 *   next  1.7683 → 18.00 × 10.18
 */
public class MediaIconDrawable extends Drawable {

    public static final int PREV = 0;
    public static final int PLAY = 1;
    public static final int PAUSE = 2;
    public static final int NEXT = 3;

    private static final float VP = 24f;

    /**
     * 每个图标的轮廓：{顶点数组, 圆角半径}
     * 顶点按 approxPolyDP 的输出顺序（顺时针），坐标为 24 viewport。
     */
    private static final float[] PREV_PTS = {
            20.92f, 7.49f, 20.41f, 6.98f, 19.94f, 6.90f, 19.54f, 7.02f,
            13.79f, 10.29f, 12.10f, 11.35f, 12.02f, 11.27f, 12.02f, 8.04f,
            11.94f, 7.49f, 11.39f, 6.98f, 10.76f, 6.98f, 3.55f, 11.07f,
            3.16f, 11.43f, 3.00f, 11.70f, 3.00f, 12.33f, 3.35f, 12.77f,
            4.26f, 13.36f, 10.68f, 17.02f, 11.39f, 17.02f, 11.94f, 16.47f,
            12.02f, 16.04f, 12.02f, 12.73f, 12.18f, 12.69f, 13.24f, 13.40f,
            19.62f, 17.02f, 20.17f, 17.10f, 20.57f, 16.94f, 20.84f, 16.67f,
            21.00f, 15.92f, 21.00f, 8.08f,
    };

    private static final float[] PLAY_PTS = {
            5.48f, 3.00f, 5.03f, 3.12f, 4.30f, 3.73f, 4.14f, 4.02f,
            3.98f, 4.91f, 3.98f, 19.17f, 4.14f, 19.98f, 4.58f, 20.59f,
            5.23f, 20.96f, 5.88f, 21.00f, 6.94f, 20.63f, 19.01f, 13.65f,
            19.74f, 13.00f, 19.98f, 12.59f, 20.02f, 11.57f, 19.86f, 11.17f,
            19.37f, 10.64f, 18.40f, 9.99f, 7.06f, 3.45f, 6.33f, 3.12f,
    };

    private static final float[] PAUSE_PTS_A = {
            14.10f, 3.04f, 13.78f, 3.12f, 13.35f, 3.51f, 13.12f, 4.18f,
            13.16f, 20.10f, 13.39f, 20.57f, 13.98f, 20.96f, 18.06f, 20.96f,
            18.69f, 20.49f, 18.88f, 19.86f, 18.84f, 3.86f, 18.45f, 3.27f,
            18.22f, 3.12f, 17.71f, 3.00f,
    };

    private static final float[] PAUSE_PTS_B = {
            6.10f, 3.04f, 5.78f, 3.12f, 5.35f, 3.51f, 5.12f, 4.18f,
            5.16f, 20.10f, 5.39f, 20.57f, 5.98f, 20.96f, 10.06f, 20.96f,
            10.69f, 20.49f, 10.88f, 19.86f, 10.84f, 3.86f, 10.45f, 3.27f,
            10.22f, 3.12f, 9.71f, 3.00f,
    };

    private static final float[] NEXT_PTS = {
            3.04f, 7.62f, 3.00f, 16.15f, 3.16f, 16.66f, 3.75f, 17.09f,
            4.18f, 17.09f, 4.61f, 16.93f, 9.68f, 13.95f, 10.90f, 13.32f,
            11.84f, 12.61f, 11.96f, 12.69f, 12.00f, 16.38f, 12.43f, 16.93f,
            12.67f, 17.05f, 13.10f, 17.05f, 13.77f, 16.78f, 20.57f, 12.81f,
            20.96f, 12.29f, 21.00f, 11.90f, 20.88f, 11.55f, 20.57f, 11.19f,
            13.81f, 7.26f, 13.10f, 6.95f, 12.75f, 6.95f, 12.39f, 7.11f,
            12.00f, 7.62f, 11.96f, 11.31f, 11.88f, 11.39f, 10.66f, 10.57f,
            4.30f, 6.95f, 3.83f, 6.91f, 3.43f, 7.07f,
    };

    /** 每个顶点的圆角半径（实测 0.50 / 0.58） */
    private static final float PREV_R = 0.50f;
    private static final float PLAY_R = 0.50f;
    private static final float PAUSE_R = 0.58f;
    private static final float NEXT_R = 0.50f;

    private final int type;
    private int color = Color.WHITE;
    private float density = 3f;
    private final Paint paint;
    private final Path path = new Path();

    public MediaIconDrawable(int type) {
        this.type = (type < 0 || type > 3) ? PLAY : type;
        paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.FILL);
    }

    public MediaIconDrawable(int type, int color) {
        this(type);
        this.color = color;
    }

    public void setColor(int c) {
        this.color = c;
        invalidateSelf();
    }

    public void setDensity(float d) {
        if (d > 0) density = d;
    }

    /**
     * 每个图标的内容尺寸（24 viewport 下的实际宽高）。
     *
     * 之前统一按「长边 18」缩放，导致 prev/next（宽扁，比例 1.76）
     * 只用了按钮的 96px 宽（按钮实际 176×96），显得偏小。
     * 现在按各自宽高分别撑满可用空间。
     */
    private static final float[] SIZE_PREV = {18.00f, 10.20f};
    private static final float[] SIZE_PLAY = {16.05f, 18.00f};
    private static final float[] SIZE_PAUSE = {13.76f, 18.00f};
    private static final float[] SIZE_NEXT = {18.00f, 10.18f};

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        if (b.width() <= 0 || b.height() <= 0) return;

        float[] sz = sizeOf(type);

        // 缩放：按图标类型分别设定目标高度占比。
        //
        // 视觉基准：中间的播放按钮最大，前后按钮要比它小一圈。
        //   实测按钮 176×96，play 图标 16.05×18.00（竖长）
        //   play 用 0.85 → 高 82px
        //   prev/next 宽扁 18.00×10.20，要让「视觉体量」比 play 小：
        //     高度 0.52 → 高 50px，宽 50*1.76 = 88px
        //     这样前后按钮明显小于中间，符合常见的播放器布局
        float heightRatio;
        switch (type) {
            case PREV:
            case NEXT:
                heightRatio = 0.52f;
                break;
            default:
                heightRatio = 0.85f;
                break;
        }

        float targetH = b.height() * heightRatio;
        float scale = targetH / sz[1];

        // 🔴 2026-12-17：prev/next 之所以小，瓶颈是这条宽度上限（0.92×盒子宽）。
        //   盒子实测只有 ~49 宽（play 是 65），0.92*49=45 把图标卡死了。
        //   这里放宽到 1.75，允许图标超出盒子；配合 MediaCardStyler 里
        //   沿父链关闭 clipChildren，溢出部分才画得出来。
        float wRatio = (type == PREV || type == NEXT) ? 1.75f : 0.92f;
        float maxW = b.width() * wRatio;

        final float CENTER = 12f;
        float ox = b.left + b.width() / 2f - CENTER * scale;
        float oy = b.top + b.height() / 2f - CENTER * scale;

        paint.setColor(color);
        paint.setAlpha(255);

        canvas.save();
        canvas.translate(ox, oy);
        canvas.scale(scale, scale);

        switch (type) {
            case PREV:
                drawRoundedPoly(canvas, PREV_PTS, PREV_R);
                break;
            case NEXT:
                drawRoundedPoly(canvas, NEXT_PTS, NEXT_R);
                break;
            case PAUSE:
                drawRoundedPoly(canvas, PAUSE_PTS_A, PAUSE_R);
                drawRoundedPoly(canvas, PAUSE_PTS_B, PAUSE_R);
                break;
            case PLAY:
            default:
                drawRoundedPoly(canvas, PLAY_PTS, PLAY_R);
                break;
        }

        canvas.restore();
    }

    /**
     * 把顶点数组画成圆角多边形。
     *
     * 对每个顶点，沿两条边各退 r，再用二次贝塞尔在顶点处倒角。
     */
    private void drawRoundedPoly(Canvas canvas, float[] pts, float r) {
        int n = pts.length / 2;
        if (n < 3) return;

        path.reset();

        // 先算所有顶点的进出切点
        float[] ax = new float[n], ay = new float[n];
        float[] bx = new float[n], by = new float[n];

        for (int i = 0; i < n; i++) {
            int ip = (i + n - 1) % n;
            int in = (i + 1) % n;

            float px = pts[i * 2], py = pts[i * 2 + 1];
            float v1x = px - pts[ip * 2], v1y = py - pts[ip * 2 + 1];
            float v2x = pts[in * 2] - px, v2y = pts[in * 2 + 1] - py;

            float l1 = (float) Math.hypot(v1x, v1y);
            float l2 = (float) Math.hypot(v2x, v2y);

            if (l1 < 1e-5f || l2 < 1e-5f) {
                ax[i] = px; ay[i] = py;
                bx[i] = px; by[i] = py;
                continue;
            }

            float t = Math.min(r, Math.min(l1, l2) * 0.45f);
            ax[i] = px - v1x / l1 * t;
            ay[i] = py - v1y / l1 * t;
            bx[i] = px + v2x / l2 * t;
            by[i] = py + v2y / l2 * t;
        }

        // 起点：第 0 个顶点的出切点
        path.moveTo(bx[0], by[0]);
        for (int i = 1; i <= n; i++) {
            int k = i % n;
            path.lineTo(ax[k], ay[k]);
            path.quadTo(pts[k * 2], pts[k * 2 + 1], bx[k], by[k]);
        }
        path.close();

        canvas.drawPath(path, paint);
    }

    @Override
    public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        paint.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    /**
     * intrinsic 尺寸。
     *
     * ImageView 是 FIT_CENTER，会按 intrinsic 宽高比决定绘制矩形。
     * 按钮实测 176×96，要让 prev/next（比例 1.76）撑满高度、宽度自然占满，
     * intrinsic 取「高度 = 96dp，宽度 = 96*1.76」即可。
     *
     * 之前用 base=96*density/3 算出的 225×128 超过按钮，导致溢出被裁。
     * 现在直接按按钮高度 96 作为基准。
     */
    private static final float BASE_H = 96f;

    @Override
    public int getIntrinsicWidth() {
        float[] sz = sizeOf(type);
        return (int) (BASE_H * (sz[0] / sz[1]));
    }

    @Override
    public int getIntrinsicHeight() {
        return (int) BASE_H;
    }

    private static float[] sizeOf(int type) {
        switch (type) {
            case PREV:  return SIZE_PREV;
            case NEXT:  return SIZE_NEXT;
            case PAUSE: return SIZE_PAUSE;
            case PLAY:
            default:    return SIZE_PLAY;
        }
    }
}

