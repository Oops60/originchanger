package com.android.originchanger;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 媒体卡背景取专辑封面主色。
 *
 * 用户要求：播放音乐时整张媒体卡用专辑主色做背景，
 * 而不是现在的「透壁纸玻璃」。
 *
 * 实现要点
 * --------
 * 1) 颜色来源：MediaSessionManager 的活跃会话元数据（ALBUM_ART）。
 *    不走 cover 视图的 drawable —— 那个 view 的类不固定，
 *    且插件可能用自定义 Drawable，取不到 Bitmap。
 *
 * 2) 上色位置：玻璃是由 VivoQsMixMusicContainer（VivoEffectView）自己画的，
 *    直接改它的 background 会被玻璃盖住。所以把颜色铺在它的**父容器**
 *    mix_music_container 上，玻璃半透明 → 颜色透上来，等于给玻璃染色。
 *    父容器也要给同样的圆角，否则四角会露出方形色块。
 *
 * 3) 没在播放 / 取不到封面 → 颜色置 0，恢复父容器原本的 background
 *    （实测原本是 null），卡片回到普通玻璃。
 */
final class MediaAlbumTint {

    private static final String TAG = "OriginChanger";

    /** 🔴 实验开关：把内容层 foreground 涂成纯红，确认层级用。测完改回 false。 */
    private static final boolean SOLID_FG_TEST = false;

    /** 调参文件：sat,val,alpha，改了折叠再展开控制中心即生效，不用重启。 */
    private static final String PARAM_FILE = "/data/local/tmp/cc_album.txt";

    private static volatile int sColor;
    private static volatile String sKey = "";
    private static boolean sInstalled;

    private static final Set<MediaController> sWatched =
            Collections.newSetFromMap(new WeakHashMap<MediaController, Boolean>());

    private static final java.util.Map<View, Drawable> sOrigBg =
            new WeakHashMap<View, Drawable>();

    private MediaAlbumTint() {
    }

    /** 装一次即可；重复调用无害。 */
    static void install(final Context ctx, final CcBigCardCorner.LogSink log) {
        if (sInstalled) return;
        sInstalled = true;
        try {
            final MediaSessionManager msm = (MediaSessionManager)
                    ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            dlog("install enter, msm=" + (msm == null ? "null" : "ok"));
            if (msm == null) {
                log.log(Log.WARN, TAG, "album tint: no MediaSessionManager");
                return;
            }
            final ComponentName cn = new ComponentName(ctx,
                    "com.android.systemui.SystemUIService");
            Handler h = new Handler(Looper.getMainLooper());
            msm.addOnActiveSessionsChangedListener(
                    new MediaSessionManager.OnActiveSessionsChangedListener() {
                        @Override
                        public void onActiveSessionsChanged(List<MediaController> cs) {
                            update(cs, log);
                        }
                    }, cn, h);
            try {
                List<MediaController> init = msm.getActiveSessions(cn);
                dlog("getActiveSessions ok, size=" + (init == null ? -1 : init.size()));
                update(init, log);
                // 会话可能稍后才出现（SystemUI 刚启动时播放器还没注册），
                // 轮询几次直到拿到，避免「启动瞬间为空 → 永远不重算」。
                if (init == null || init.isEmpty()) {
                    Handler ph = new Handler(Looper.getMainLooper());
                    for (int i = 1; i <= 12; i++) {
                        final int delay = i * 1000;
                        ph.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    MediaSessionManager m = (MediaSessionManager)
                                            ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
                                    List<MediaController> c2 = m.getActiveSessions(cn);
                                    if (c2 != null && !c2.isEmpty()) {
                                        dlog("poll got " + c2.size());
                                        update(c2, log);
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        }, delay);
                    }
                }
            } catch (Throwable t) {
                dlog("getActiveSessions FAIL: " + t);
                log.log(Log.WARN, TAG, "album tint: getActiveSessions failed: " + t);
            }
            log.log(Log.INFO, TAG, "album tint installed");
        } catch (Throwable t) {
            log.log(Log.WARN, TAG, "album tint install failed: " + t);
        }
    }

    /** 已挂接的卡片（颜色更新后需要重新上色）。弱引用，避免内存泄漏。 */
    private static final java.util.List<java.lang.ref.WeakReference<View>> sTargets =
            new java.util.ArrayList<>();

    /** 卡片挂接时登记，颜色一变就重涂。 */
    static void register(View v) {
        if (v == null) return;
        synchronized (sTargets) {
            // 清掉已回收的引用，避免列表无限增长
            java.util.Iterator<java.lang.ref.WeakReference<View>> it = sTargets.iterator();
            while (it.hasNext()) {
                View x = it.next().get();
                if (x == null) {
                    it.remove();
                } else if (x == v) {
                    return;
                }
            }
            sTargets.add(new java.lang.ref.WeakReference<>(v));
        }
    }

    /** 颜色更新后，把所有登记过的卡片重新上色。 */
    private static void repaintAll() {
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    java.util.List<View> vs = new java.util.ArrayList<>();
                    synchronized (sTargets) {
                        java.util.Iterator<java.lang.ref.WeakReference<View>> it =
                                sTargets.iterator();
                        while (it.hasNext()) {
                            View v = it.next().get();
                            if (v == null) {
                                it.remove();
                            } else {
                                vs.add(v);
                            }
                        }
                    }
                    for (View v : vs) {
                        try {
                            applyTo(v, Math.round(28f
                                    * v.getResources().getDisplayMetrics().density));
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }
    private static void dlog(String s) {
        try {
            java.io.FileWriter w = new java.io.FileWriter("/data/user_de/0/com.android.systemui/batteryhollow/tintdbg.log", true);
            w.write(s + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }
    private static void update(List<MediaController> cs, CcBigCardCorner.LogSink log) {
        dlog("update cs=" + (cs == null ? "null" : String.valueOf(cs.size())));
        try {
            if (cs == null || cs.isEmpty()) {
                sColor = 0;
                sKey = "";
                return;
            }
            final MediaController mc = cs.get(0);
            if (sWatched.add(mc)) {
                try {
                    mc.registerCallback(new MediaController.Callback() {
                        @Override
                        public void onMetadataChanged(MediaMetadata md) {
                            applyMeta(md, log);
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            applyMeta(mc.getMetadata(), log);
        } catch (Throwable t) {
            log.log(Log.WARN, TAG, "album tint update failed: " + t);
        }
    }

    private static void applyMeta(MediaMetadata md, CcBigCardCorner.LogSink log) {
        dlog("applyMeta md=" + (md == null ? "null" : "ok"));
        if (md == null) {
            sColor = 0;
            sKey = "";
            return;
        }
        String title = String.valueOf(md.getText(MediaMetadata.METADATA_KEY_TITLE));
        String artist = String.valueOf(md.getText(MediaMetadata.METADATA_KEY_ARTIST));

        // 🔍 诊断：把 metadata 的关键字段打出来
        try {
            java.io.FileWriter _w = new java.io.FileWriter("/data/user_de/0/com.android.systemui/batteryhollow/tintdbg.log", false);
            _w.write("title=" + title + "\n");
            _w.write("artist=" + artist + "\n");
            android.graphics.Bitmap _a1 = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            android.graphics.Bitmap _a2 = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
            android.graphics.Bitmap _a3 = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
            _w.write("albumArt=" + (_a1==null?"null":_a1.getWidth()+"x"+_a1.getHeight()) + "\n");
            _w.write("art=" + (_a2==null?"null":_a2.getWidth()+"x"+_a2.getHeight()) + "\n");
            _w.write("displayIcon=" + (_a3==null?"null":_a3.getWidth()+"x"+_a3.getHeight()) + "\n");
            _w.close();
        } catch (Throwable _t) {}        String key = title + '\u0001' + artist;
        Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (art == null) {
            // 部分播放器只给 ART 不给 ALBUM_ART
            art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
        }
        dlog("art=" + (art == null ? "null" : art.getWidth() + "x" + art.getHeight()));
        if (art == null || art.isRecycled()) {
            sColor = 0;
            sKey = key;
            return;
        }
        if (key.equals(sKey) && sColor != 0) return;   // 同一首，不重算
        sKey = key;
        int c = 0;
        try {
            c = dominant(art);
        } catch (Throwable t) {
            dlog("dominant FAIL: " + t);
        }
        dlog("dominant -> #" + Integer.toHexString(c));
        sColor = c;
        repaintAll();
        log.log(Log.INFO, TAG, "album tint: " + title + " -> #"
                + Integer.toHexString(c));
    }

    /** 当前应该用的背景色；0 = 没在播放/取不到封面。 */
    static int color() {
        // 🔴 2026-12-13 停用自研取色。
        // 用户反馈「现在什么歌都是金色，明显不对」——我重写的取色
        // （12 格色相加权取占比最大）有系统性偏差：大量封面的暖色
        // 都落进金褐那一格，导致不管什么歌都偏金。
        // 原生卡片本来就会按封面给玻璃上色，正确做法是用原生的，
        // 不是另算一套去盖。这里先返回 0 让原生颜色显出来，
        // 确认原生是什么色之后再决定怎么铺满。
        if (NATIVE_COLOR_ONLY) return 0;
        return sColor;
    }

    private static final boolean NATIVE_COLOR_ONLY = true;

    /**
     * 把专辑色铺到卡片上（铺在玻璃容器后面）。
     *
     * @param card    mix_music_container（VivoQsMixMusicContainer 的父容器）
     * @param radiusPx 与卡片圆角一致
     */
    static void applyTo(View card, int radiusPx) {
        if (card == null) return;
        register(card);
        if (!sOrigFg.containsKey(card)) sOrigFg.put(card, card.getForeground());
        // ⚠ 必须读 color()，不能读 sColor —— 上一版这里直接读 sColor，
        //   导致 NATIVE_COLOR_ONLY 开关对 applyTo 完全无效，黄色一直关不掉。
        int c = color();
        Object applied = sApplied.get(card);
        if (applied instanceof Integer && ((Integer) applied) == c) return;  // 没变，别反复换 Drawable
        sApplied.put(card, c);
        if (c == 0) {
            // 没在播放/取不到封面：恢复原生玻璃，清掉我铺的颜色。
            card.setBackground(null);
            // 容器上我铺的圆角色块也要清掉，否则停播后残留上一首的颜色。
            card.setClipToOutline(false);
            dlog("applyTo clear (c=0)");
            return;
        }
        if (false) {
            // 直接清成 null，回到原生状态。
            // ⚠ 不要恢复 sOrigBg：那里面存的「原背景」可能就是我自己上一轮
            //   画的颜色（sOrigBg 只在第一次遇到这张 View 时记录，而第一次
            //   往往已经是我上过色的状态），恢复它等于把黄色又画回去。
            card.setBackground(null);
            return;
        }
        // 🔴 分层关系（实测，别再搞错）：
        //   background  → 在内容**之下** ✅ 可以上色，不会挡内容
        //   foreground  → 在内容**之上** ❌ 上纯色会把封面/文字/按钮全盖住
        //                  （2026-12-13 试过，整张卡变成纯色块）
        //   所以：background 铺专辑色 + foreground 去掉玻璃（设 null），
        //   玻璃就没了、颜色能透出来，内容也正常显示。
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(c);
        g.setCornerRadius(Math.max(0, radiusPx));
        card.setForeground(null);
        card.setBackground(g);
        dlog("applyTo w=" + card.getWidth() + " bg=#" + Integer.toHexString(c));
    }

    private static final java.util.Map<View, Drawable> sOrigFg =
            new WeakHashMap<View, Drawable>();

    /**
     * 在容器的 dispatchDraw 里补画专辑色（canvas 坐标是容器本地坐标）。
     *
     * 画法：先铺满整块圆角矩形，中间再挖空 —— 等等，不行，
     * 中间挖空的话中间还是玻璃。正确做法是**整块铺满专辑色**，
     * 但那样会盖住封面和文字，因为这是在子 View 之后画的。
     *
     * 折中：只补最外一圈 ringPx。玻璃露出来的就是内边距那圈（约 14px），
     * 环宽给足 7dp(28px)，把玻璃完全盖住，同时碰不到内容
     * （封面在 48px 处，按钮行底边距卡片底 >20px）。
     */
    static void drawOver(View v, Canvas canvas) {
        int c = color();
        if (c == 0 || v == null || canvas == null) return;
        int w = v.getWidth(), h = v.getHeight();
        if (w <= 0 || h <= 0) return;
        float density = v.getResources().getDisplayMetrics().density;
        float radius = 28f * density;
        float ring = 7f * density;
        if (ring * 2f >= Math.min(w, h)) return;

        int save = canvas.save();
        try {
            sPath.reset();
            sRect.set(0, 0, w, h);
            float r = Math.min(radius, Math.min(w, h) / 2f);
            sPath.addRoundRect(sRect, r, r, android.graphics.Path.Direction.CW);
            sInner.set(ring, ring, w - ring, h - ring);
            float ri = Math.max(0f, r - ring);
            sPath.addRoundRect(sInner, ri, ri, android.graphics.Path.Direction.CCW);
            sPaint.setColor(c);
            canvas.drawPath(sPath, sPaint);
        } finally {
            canvas.restoreToCount(save);
        }
    }

    private static final android.graphics.Path sPath = new android.graphics.Path();
    private static final android.graphics.RectF sRect = new android.graphics.RectF();
    private static final android.graphics.RectF sInner = new android.graphics.RectF();
    private static final android.graphics.Paint sPaint =
            new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

    /**
     * 在内容层（media_parent）的 foreground 上叠一圈专辑色边环。
     *
     * 为什么要这圈：media_parent 在 media_parent_panel 之后绘制，
     * 它自带的 foreground（混淆类名 b）在左右各压掉约 12px 的宽度，
     * 壁纸偏暗时那两条就是「黑条」。只给 panel 上色盖不住它，
     * 而直接替换 foreground 又会盖住封面和文字（ViewGroup 的
     * foreground 画在所有子 View 之上）。
     * 边环只画最外 ringPx，中间是空的，碰不到内容（封面在 48px 处）。
     */
    static void applyRing(View content, int radiusPx, int ringPx) {
        if (content == null) return;
        // 🔴 实验开关：true 时直接把整层涂红，用来确认这层到底在不在最上面。
        if (SOLID_FG_TEST) {
            if (!sAppliedRing.containsKey(content)) {
                GradientDrawable g = new GradientDrawable();
                g.setColor(0xFFFF0000);
                content.setForeground(g);
                sAppliedRing.put(content, -1);
            }
            return;
        }
        int c = color();
        if (!sOrigFg.containsKey(content)) sOrigFg.put(content, content.getForeground());
        Object applied = sAppliedRing.get(content);
        if (applied instanceof Integer && ((Integer) applied) == c) return;
        sAppliedRing.put(content, c);
        if (c == 0) {
            // 同样不能恢复 sOrigFg（记录的可能就是我上一轮设的 ring）
            content.setForeground(null);
            return;
        }
        RingDrawable ring = new RingDrawable(c, radiusPx, ringPx);
        content.setForeground(ring);
    }

    private static final java.util.Map<View, Integer> sAppliedRing =
            new WeakHashMap<View, Integer>();

    /** 只画最外一圈的圆角环（中间挖空）。 */
    static final class RingDrawable extends Drawable {
        private final android.graphics.Paint paint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final float radius;
        private final float ring;
        private final android.graphics.Path path = new android.graphics.Path();
        private final android.graphics.RectF rect = new android.graphics.RectF();
        private final android.graphics.RectF inner = new android.graphics.RectF();

        RingDrawable(int color, float radiusPx, float ringPx) {
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setColor(color);
            this.radius = Math.max(0f, radiusPx);
            this.ring = Math.max(1f, ringPx);
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            if (b.isEmpty()) return;
            path.reset();
            rect.set(b);
            float r = Math.min(radius, Math.min(b.width(), b.height()) / 2f);
            path.addRoundRect(rect, r, r, android.graphics.Path.Direction.CW);
            inner.set(b.left + ring, b.top + ring, b.right - ring, b.bottom - ring);
            float ri = Math.max(0f, r - ring);
            path.addRoundRect(inner, ri, ri, android.graphics.Path.Direction.CCW);
            canvas.drawPath(path, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter cf) {
            paint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    private static final java.util.Map<View, Integer> sApplied =
            new WeakHashMap<View, Integer>();

    // ------------------------------------------------------------------ 取色

    /**
     * 从封面取「有代表性的主色」。
     *
     * 🔴 2026-12-13 重写。旧版是 8x8 全图求平均 + 「亮度上限 0.45」，
     *   结果深色封面被压成 #211207 这种近黑褐色，用户明确骂过
     *   「换到了跟黑色相近的褐色」。近黑是个硬缺陷，不能靠调参掩盖。
     *
     * 新做法：
     *  1) 缩到 12x12，按「饱和度 × 亮度」加权，只统计有颜色的像素；
     *     全图平均会被大片黑边/白边拉灰，加权后主色调才压得住。
     *  2) 亮度和饱和度都改成**区间夹逼**，不是单边上限：
     *     V 夹在 [0.45, 0.72]，S 夹在 [0.55, 1.0]。
     *     下限保证永远不是近黑，上限保证白字还能看清。
     *  3) 兜底：算出来仍不合格（几乎无彩色）就退回固定紫 #2E1F6B，
     *     绝不把近黑/灰当主色。
     */
    private static int dominant(Bitmap src) {
        final int N = 12;
        Bitmap small = null;
        // 按色相加权累计：把色相环 12 等分，找占比最大的那一格
        double[] wr = new double[12], wg = new double[12], wb = new double[12];
        double[] wsum = new double[12];
        float[] hsv = new float[3];
        try {
            small = Bitmap.createScaledBitmap(src, N, N, false);
            for (int y = 0; y < N; y++) {
                for (int x = 0; x < N; x++) {
                    int p = small.getPixel(x, y);
                    int a = (p >>> 24) & 0xFF;
                    if (a < 40) continue;                 // 透明像素不参与
                    int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                    Color.RGBToHSV(r, g, b, hsv);
                    // 太暗/太灰的像素权重趋近 0，避免黑边白边把主色拉灰
                    double w = hsv[1] * hsv[2];
                    if (w <= 0.02) continue;
                    int bin = ((int) (hsv[0] / 30f)) % 12;
                    wr[bin] += r * w;
                    wg[bin] += g * w;
                    wb[bin] += b * w;
                    wsum[bin] += w;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (small != null && small != src) small.recycle();
        }
        int best = -1;
        double bestW = 0;
        for (int i = 0; i < 12; i++) {
            if (wsum[i] > bestW) {
                bestW = wsum[i];
                best = i;
            }
        }
        if (best < 0 || bestW <= 1e-3) {
            // 封面几乎无彩色 —— 固定紫，绝不给近黑
            return 0xFF2E1F6B;
        }
        float r = (float) (wr[best] / bestW);
        float g = (float) (wg[best] / bestW);
        float b = (float) (wb[best] / bestW);
        Color.RGBToHSV(Math.round(r), Math.round(g), Math.round(b), hsv);
        float[] p = params();          // sat 下限 / val 上限 / alpha
        hsv[1] = clamp(hsv[1], p[0], 1f);
        // 亮度改成双向夹逼：上限用参数，下限硬编码 0.45 保底不近黑
        hsv[2] = clamp(hsv[2], 0.45f, p[1]);
        if (hsv[2] < 0.45f) hsv[2] = 0.45f;
        int alpha = (int) clamp(p[2], 0f, 255f);
        return Color.HSVToColor(alpha, hsv);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** sat 下限, val 上限, alpha；缺省 0.55 / 0.72 / 255。 */
    private static float[] params() {
        float[] d = {0.55f, 0.72f, 255f};
        try {
            File f = new File(PARAM_FILE);
            if (!f.exists()) return d;
            BufferedReader br = new BufferedReader(new FileReader(f));
            try {
                String line = br.readLine();
                if (line == null) return d;
                String[] parts = line.split(",");
                for (int i = 0; i < 3 && i < parts.length; i++) {
                    float v = Float.parseFloat(parts[i].trim());
                    if (v >= 0f) d[i] = v;
                }
            } finally {
                br.close();
            }
        } catch (Throwable ignored) {
        }
        return d;
    }
}
