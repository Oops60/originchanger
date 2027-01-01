package com.android.originchanger;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * 音乐卡片页（page 1）。
 *
 * 复刻自 com.haitai.hidecelltype QsToolbar.buildMusic()：
 *   卡片 0.805W × 0.662H，起点 (0.099W, 0.171H)
 *   背景 0x39000000，圆角 0.08W，1dp 描边 0x55FFFFFF
 *   内边距 左右 0.057W / 上 0.029H / 下 0.012H
 *   封面 0.31H 高、圆角 0.06W
 *   标题 23sp 粗白单行跑马灯，歌手 14sp 0x99FFFFFF
 *   进度条 + 时间 + 上一首/播放暂停/下一首 + 音量条
 *
 * 数据来自 MediaSessionManager.getActiveSessions(null)（SystemUI 有权限）。
 */
final class CcMusicPage {

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static final int TICK = 500;

    private static TextView sTitle;
    private static TextView sArtist;
    private static ImageView sCover;
    private static FrameLayout sCoverBox;
    private static Progress sProg;
    private static TextView sCur;
    private static TextView sTotal;
    private static Controls sCtrl;
    private static Progress sVol;
    private static View sRoot;
    private static MediaController sMc;
    private static boolean sAttached;

    private static int sW, sH;
    private static long sLastLog;
    private static String sArtKey;
    private static Bitmap sArt;
    private static boolean sArtSet;

    private CcMusicPage() {}

    /** 第 1 页的进度条 / 音量条命中区：落在上面时切页手势不接管，否则滑条拖不动。 */
    static boolean barHit(MotionEvent ev) {
        return hit(sProg, ev) || hit(sVol, ev);
    }

    private static boolean hit(View v, MotionEvent ev) {
        if (v == null || !v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0) return false;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        float rx = ev.getRawX(), ry = ev.getRawY();
        return rx >= loc[0] && rx < loc[0] + v.getWidth()
                && ry >= loc[1] && ry < loc[1] + v.getHeight();
    }

    static FrameLayout build(final Context ctx) {
        final FrameLayout panel = new FrameLayout(ctx);
        panel.setClickable(true);
        panel.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                int w = r - l, h = b - t;
                if (w <= 0 || h <= 0) return;
                if (sRoot != null && w == sW && h == sH) return;
                sW = w;
                sH = h;
                buildInto(panel, ctx, w, h);
            }
        });
        // 立刻用屏幕尺寸建一次：不要等 layout（面板初始是 GONE，第一次可见的 layout
        // 有可能拿到 0 尺寸，导致卡片永远是空的）
        try {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            sW = dm.widthPixels;
            sH = dm.heightPixels;
            buildInto(panel, ctx, sW, sH);
        } catch (Throwable t) {
            CcFlowProbe.append("ccpages.mark", "music build err " + t + "\n");
        }
        return panel;
    }

    static void refresh(Context ctx) {
        if (ctx == null || sRoot == null) return;
        try {
            MediaController mc = controller(ctx);
            if (mc != sMc) {
                sMc = mc;
                if (mc != null) {
                    mc.registerCallback(new MediaController.Callback() {
                        @Override public void onPlaybackStateChanged(PlaybackState s) { tick(); }
                        @Override public void onMetadataChanged(MediaMetadata m) { tick(); }
                        @Override public void onSessionDestroyed() { sMc = null; }
                    }, H);
                }
            }
            tick();
        } catch (Throwable ignored) {}
    }

    static void onVisible(boolean vis) {
        sAttached = vis;
        H.removeCallbacks(sTick);
        if (vis) {
            refresh(lastCtx);
            H.postDelayed(sTick, TICK);
        }
    }

    private static Context lastCtx;
    private static final Runnable sTick = new Runnable() {
        @Override public void run() {
            if (!sAttached) return;
            try { tick(); } catch (Throwable ignored) {}
            H.postDelayed(this, TICK);
        }
    };

    private static MediaController controller(Context ctx) {
        try {
            MediaSessionManager msm =
                    (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            List<MediaController> list = msm.getActiveSessions(null);
            int n = list == null ? 0 : list.size();
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - sLastLog > 5000L) {
                sLastLog = now;
                CcFlowProbe.append("ccpages.mark", "music sessions=" + n + "\n");
            }
            if (list == null || list.isEmpty()) return null;
            MediaController best = null;
            int bestScore = -1;
            for (MediaController mc : list) {
                try {
                    PlaybackState st = mc.getPlaybackState();
                    MediaMetadata md = mc.getMetadata();
                    int score = 0;
                    if (st != null) {
                        int s = st.getState();
                        if (s == PlaybackState.STATE_PLAYING) score += 100;
                        else if (s == PlaybackState.STATE_PAUSED) score += 50;
                        else if (s == PlaybackState.STATE_BUFFERING
                                || s == PlaybackState.STATE_CONNECTING) score += 40;
                        else if (s == PlaybackState.STATE_STOPPED
                                || s == PlaybackState.STATE_NONE) score += 1;
                    }
                    if (md != null && md.getString(MediaMetadata.METADATA_KEY_TITLE) != null) {
                        score += 20;
                    }
                    if (score > bestScore) {
                        bestScore = score;
                        best = mc;
                    }
                } catch (Throwable ignored) {}
            }
            return best;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void tick() {
        try {
            MediaController mc = sMc;
            MediaMetadata md = mc != null ? mc.getMetadata() : null;
            PlaybackState st = mc != null ? mc.getPlaybackState() : null;

            String title = md != null ? md.getString(MediaMetadata.METADATA_KEY_TITLE) : null;
            String artist = md != null ? md.getString(MediaMetadata.METADATA_KEY_ARTIST) : null;
            if (sTitle != null) sTitle.setText(title == null ? "未在播放" : title);
            if (sArtist != null) sArtist.setText(artist == null ? "" : artist);

            Bitmap art = null;
            if (md != null) {
                // 封面位图经 binder 传过来，每 500ms 拉一次会明显掉帧；只在曲目变化时取一次。
                String artKey = md.getString(MediaMetadata.METADATA_KEY_TITLE) + "\u0001"
                        + md.getString(MediaMetadata.METADATA_KEY_ARTIST) + "\u0001"
                        + md.getLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER);
                if (!artKey.equals(sArtKey)) {
                    sArtKey = artKey;
                    sArt = null;
                    try { sArt = md.getBitmap(MediaMetadata.METADATA_KEY_ART); } catch (Throwable ignored) {}
                    if (sArt == null) {
                        try { sArt = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART); } catch (Throwable ignored) {}
                    }
                    sArtSet = false;
                }
                art = sArt;
            } else {
                sArtKey = null;
                sArt = null;
                sArtSet = false;
            }
            if (sCover != null) {
                if (art != null) {
                    if (!sArtSet) { sCover.setImageBitmap(art); sCover.setAlpha(1f); sArtSet = true; }
                } else if (!sArtSet) {
                    try {
                        Context m = CcSevenPage.modCtx(sCover.getContext());
                        if (m != null) {
                            Drawable dd = m.getResources().getDrawable(R.drawable.rail1, m.getTheme());
                            if (dd != null) sCover.setImageDrawable(dd);
                        }
                    } catch (Throwable ignored) {}
                    sCover.setAlpha(0.35f);
                    sArtSet = true;
                }
            }

            long dur = md != null ? md.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L;
            long pos = 0L;
            int state = PlaybackState.STATE_NONE;
            if (st != null) {
                state = st.getState();
                pos = st.getPosition();
                float speed = st.getPlaybackSpeed();
                if (state == PlaybackState.STATE_PLAYING && speed > 0f) {
                    pos += (long) (speed * (android.os.SystemClock.elapsedRealtime() - st.getLastPositionUpdateTime()));
                }
            }
            if (pos < 0) pos = 0;
            if (dur > 0 && pos > dur) pos = dur;

            if (sProg != null && dur > 0) {
                sProg.setFraction(Math.min(1f, Math.max(0f, pos / (float) dur)));
            } else if (sProg != null) {
                sProg.setFraction(0f);
            }
            if (sCur != null) sCur.setText(fmt(pos));
            if (sTotal != null) sTotal.setText(fmt(dur));

            if (sCtrl != null) {
                sCtrl.setPlaying(state == PlaybackState.STATE_PLAYING);
            }
        } catch (Throwable ignored) {}
    }

    private static String fmt(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000L;
        return String.format("%d:%02d", s / 60L, s % 60L);
    }

    // ══════════════════════════════════════════════════════════════
    //  构建
    // ══════════════════════════════════════════════════════════════

    private static void buildInto(FrameLayout panel, Context ctx, int W, int H) {
        panel.removeAllViews();
        lastCtx = ctx;
        CcFlowProbe.append("ccpages.mark", "music build " + W + "x" + H + "\n");
        final float d = ctx.getResources().getDisplayMetrics().density;

        FrameLayout card = new FrameLayout(ctx);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(0x39000000);
        bg.setCornerRadius(0.08f * W);
        bg.setStroke(Math.max(1, Math.round(d)), 0x55FFFFFF);
        card.setBackground(bg);
        if (CcGlass.apply(ctx, card, 0.08f * W)) card.setBackground(null);

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(Math.round(0.057f * W), Math.round(0.029f * H),
                Math.round(0.057f * W), Math.round(0.012f * H));
        col.setClipChildren(false);
        col.setClipToPadding(false);

        // 封面
        sCoverBox = new FrameLayout(ctx);
        GradientDrawable cbg = new GradientDrawable();
        cbg.setShape(GradientDrawable.RECTANGLE);
        cbg.setColor(0x23000000);
        cbg.setCornerRadius(0.06f * W);
        sCoverBox.setBackground(cbg);
        sCoverBox.setClipToOutline(true);
        sCoverBox.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), 0.06f * W);
            }
        });
        sCover = new ImageView(ctx);
        sCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        sCoverBox.addView(sCover, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        col.addView(sCoverBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(0.31f * H)));

        // 标题
        sTitle = new TextView(ctx);
        sTitle.setText("未在播放");
        sTitle.setTextSize(23);
        sTitle.setTextColor(0xFFFFFFFF);
        sTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        sTitle.setSingleLine(true);
        sTitle.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        sTitle.setMarqueeRepeatLimit(-1);
        sTitle.setFocusable(true);
        sTitle.setFocusableInTouchMode(true);
        sTitle.setSelected(true);
        sTitle.setGravity(Gravity.CENTER_VERTICAL);
        sTitle.setIncludeFontPadding(false);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(0.04f * H));
        col.addView(sTitle, tlp);

        // 歌手
        sArtist = new TextView(ctx);
        sArtist.setText("");
        sArtist.setTextSize(14);
        sArtist.setTextColor(0x99FFFFFF);
        sArtist.setSingleLine(true);
        sArtist.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        sArtist.setMarqueeRepeatLimit(-1);
        sArtist.setFocusable(true);
        sArtist.setFocusableInTouchMode(true);
        sArtist.setSelected(true);
        sArtist.setGravity(Gravity.CENTER_VERTICAL);
        sArtist.setIncludeFontPadding(false);
        col.addView(sArtist, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(0.02f * H)));

        // 进度条
        int trackH = Math.round(0.007f * H);
        sProg = new Progress(ctx, 0xFFFFFFFF, trackH);
        sProg.setOnFractionListener(new Progress.OnFraction() {
            @Override public void onFraction(float f, boolean fromUser) {
                if (fromUser && sMc != null) {
                    try {
                        long dur = sMc.getMetadata() != null
                                ? sMc.getMetadata().getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L;
                        if (dur > 0) {
                            sMc.getTransportControls().seekTo((long) (dur * f));
                        }
                    } catch (Throwable ignored) {}
                }
            }
        });
        col.addView(sProg, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(0.035f * H)));

        // 时间行
        LinearLayout times = new LinearLayout(ctx);
        times.setOrientation(LinearLayout.HORIZONTAL);
        sCur = new TextView(ctx);
        sCur.setText("0:00");
        sCur.setTextSize(12);
        sCur.setTextColor(0x99FFFFFF);
        sTotal = new TextView(ctx);
        sTotal.setText("0:00");
        sTotal.setTextSize(12);
        sTotal.setTextColor(0x99FFFFFF);
        times.addView(sCur, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        times.addView(sTotal, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        ((LinearLayout.LayoutParams) sTotal.getLayoutParams()).gravity = Gravity.END;
        col.addView(times, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 控制按钮
        sCtrl = new Controls(ctx);
        sCtrl.setOnAction(new Controls.OnAction() {
            @Override public void prev() {
                if (sMc != null) try { sMc.getTransportControls().skipToPrevious(); } catch (Throwable ignored) {}
            }
            @Override public void playPause() {
                if (sMc == null) return;
                try {
                    PlaybackState st = sMc.getPlaybackState();
                    if (st != null && st.getState() == PlaybackState.STATE_PLAYING) {
                        sMc.getTransportControls().pause();
                    } else {
                        sMc.getTransportControls().play();
                    }
                } catch (Throwable ignored) {}
            }
            @Override public void next() {
                if (sMc != null) try { sMc.getTransportControls().skipToNext(); } catch (Throwable ignored) {}
            }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(0.062f * H));
        clp.setMargins(0, Math.round(0.01f * H), 0, Math.round(0.017f * H));
        col.addView(sCtrl, clp);

        // 音量条
        sVol = new Progress(ctx, 0xFFFFFFFF, trackH);
        final Context fctx = ctx;
        sVol.setOnFractionListener(new Progress.OnFraction() {
            @Override public void onFraction(float f, boolean fromUser) {
                if (!fromUser) return;
                try {
                    AudioManager am = (AudioManager) fctx.getSystemService(Context.AUDIO_SERVICE);
                    if (am != null) {
                        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(f * max), 0);
                    }
                } catch (Throwable ignored) {}
            }
        });
        col.addView(sVol, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(0.045f * H)));
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                if (max > 0) sVol.setFraction(cur / (float) max);
            }
        } catch (Throwable ignored) {}

        card.addView(col, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                Math.round(0.805f * W), Math.round(0.662f * H));
        plp.leftMargin = Math.round(0.099f * W);
        plp.topMargin = Math.round(0.171f * H);
        panel.addView(card, plp);
        sRoot = card;
    }

    // ══════════════════════════════════════════════════════════════
    //  自绘控件
    // ══════════════════════════════════════════════════════════════

    /** 一条带圆角填充的进度条/音量条，可点可拖。 */
    private static final class Progress extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float frac;
        private final float h;
        private OnFraction cb;
        private boolean down;

        Progress(Context c, int color, int height) {
            super(c);
            h = Math.max(1, height);
            p.setColor(color);
            setClickable(true);
        }

        void setFraction(float f) {
            if (down) return;
            if (Math.abs(f - frac) < 0.0005f) return;
            frac = f;
            invalidate();
        }

        void setOnFractionListener(OnFraction f) { cb = f; }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), y = getHeight() / 2f;
            float r = h / 2f;
            p.setAlpha(60);
            c.drawRoundRect(0, y - r, w, y + r, r, r, p);
            p.setAlpha(255);
            float fw = Math.max(0f, w * frac);
            c.drawRoundRect(0, y - r, fw, y + r, r, r, p);
            c.drawCircle(fw, y, h * 1.6f, p);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                down = true;
                frac = clamp(e.getX() / Math.max(1, getWidth()));
                invalidate();
                if (cb != null) cb.onFraction(frac, true);
                return true;
            }
            if (a == MotionEvent.ACTION_MOVE) {
                frac = clamp(e.getX() / Math.max(1, getWidth()));
                invalidate();
                if (cb != null) cb.onFraction(frac, true);
                return true;
            }
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                down = false;
                return true;
            }
            return true;
        }

        private float clamp(float f) { return f < 0 ? 0 : (f > 1 ? 1 : f); }

        interface OnFraction { void onFraction(float f, boolean fromUser); }
    }

    /** 上一首 / 播放暂停 / 下一首。 */
    private static final class Controls extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private boolean playing;
        private int hit = -1;
        private OnAction cb;

        Controls(Context c) {
            super(c);
            p.setColor(Color.WHITE);
            setClickable(true);
        }

        void setPlaying(boolean v) {
            if (v == playing) return;
            playing = v;
            invalidate();
        }

        void setOnAction(OnAction a) { cb = a; }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            float r = h * 0.16f;
            float gap = w * 0.17f;

            // 上一首
            drawPrev(c, cx - gap, cy, r);
            // 下一首
            drawNext(c, cx + gap, cy, r);
            // 播放/暂停
            if (playing) {
                float bw = r * 0.42f;
                c.drawRoundRect(cx - r * 0.55f, cy - r, cx - r * 0.55f + bw, cy + r, bw / 2f, bw / 2f, p);
                c.drawRoundRect(cx + r * 0.55f - bw, cy - r, cx + r * 0.55f, cy + r, bw / 2f, bw / 2f, p);
            } else {
                path.reset();
                path.moveTo(cx - r * 0.6f, cy - r);
                path.lineTo(cx + r * 0.85f, cy);
                path.lineTo(cx - r * 0.6f, cy + r);
                path.close();
                c.drawPath(path, p);
            }
        }

        private void drawPrev(Canvas c, float cx, float cy, float r) {
            c.drawRect(cx - r * 1.1f, cy - r, cx - r * 0.85f, cy + r, p);
            path.reset();
            path.moveTo(cx + r * 0.7f, cy - r);
            path.lineTo(cx - r * 0.7f, cy);
            path.lineTo(cx + r * 0.7f, cy + r);
            path.close();
            c.drawPath(path, p);
        }

        private void drawNext(Canvas c, float cx, float cy, float r) {
            c.drawRect(cx + r * 0.85f, cy - r, cx + r * 1.1f, cy + r, p);
            path.reset();
            path.moveTo(cx - r * 0.7f, cy - r);
            path.lineTo(cx + r * 0.7f, cy);
            path.lineTo(cx - r * 0.7f, cy + r);
            path.close();
            c.drawPath(path, p);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                hit = idx(e.getX());
                return true;
            }
            if (a == MotionEvent.ACTION_UP) {
                int i = idx(e.getX());
                if (i == hit && cb != null) {
                    if (i == 0) cb.prev();
                    else if (i == 1) cb.playPause();
                    else if (i == 2) cb.next();
                }
                hit = -1;
                return true;
            }
            if (a == MotionEvent.ACTION_CANCEL) hit = -1;
            return true;
        }

        private int idx(float x) {
            float w = getWidth();
            if (x < w * 0.33f) return 0;
            if (x > w * 0.67f) return 2;
            return 1;
        }

        interface OnAction {
            void prev();
            void playPause();
            void next();
        }
    }
}
