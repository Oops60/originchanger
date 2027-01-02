package com.android.originchanger;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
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
 * 音乐卡片页（page 1）—— iOS 控制中心媒体面板样式。
 *
 * 几何全部取自 1440x3168 参考图，卡片内坐标为「整屏坐标 - (140,712)」：
 *   卡片 1160x2072，圆角 112
 *   封面 984x984 @ (88,88)，圆角 36
 *   标题 @ (90,1169..1218)，··· @ x=961..1035
 *   进度条 x=87..1071 y=1352..1377，时间行 y=1426..1444
 *   控制键 y=1518..1637，音量行 y=1764..1811，隔空播放胶囊 y=1868..1984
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
    private static Typeface sSfTypeface;
    private static boolean sSfTried;

    private static final int WHITE = 0xFFFFFFFF;
    private static final int TRACK = 0xFF8B8B8F;
    private static final int FILL = 0xFFF3F3FC;
    private static final int INACTIVE = 0xFF8C8C92;
    private static final int INACTIVE_WAVES = 0xFF8C8C92;
    // melox 未选中态 = 白色 0.72 透明度（SceneGlyph 里 Color.White.copy(alpha = 0.72f)）
    private static final int PREV_COLOR = 0xB8FFFFFF;
    private static final int NEXT_COLOR = 0xB8FFFFFF;
    private static final int TIME_COLOR = 0xFF9FA6A4;
    private static final int DOTS_COLOR = 0xFFC8C8CC;
    private static final int PILL_BG = 0x1BFFFFFF;

    private CcMusicPage() {}

    /** melox 的 SF Symbols 字体（play.fill / backward.fill / forward.fill 等）。 */
    private static Typeface sfTypeface(Context ctx) {
        if (sSfTried) return sSfTypeface;
        sSfTried = true;
        try {
            Context mctx = CcSevenPage.modCtx(ctx);
            if (mctx != null) {
                sSfTypeface = mctx.getResources().getFont(R.font.sf_pro_vf);
            }
        } catch (Throwable ignored) {}
        if (sSfTypeface == null) {
            try {
                sSfTypeface = ctx.getResources().getFont(R.font.sf_pro_vf);
            } catch (Throwable ignored) {}
        }
        return sSfTypeface;
    }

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
            sLastLog = now;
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
            if (sArtist != null) {
                boolean has = artist != null && artist.length() > 0;
                sArtist.setText(has ? artist : "");
                sArtist.setVisibility(has ? View.VISIBLE : View.GONE);
            }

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
                    // 未在播放：iOS 是空的磨砂方块，不放占位图标
                    sCover.setImageDrawable(null);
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
            if (sCur != null) sCur.setText(dur > 0 ? fmt(pos) : "--:--");
            if (sTotal != null) sTotal.setText(dur > 0 ? fmt(dur) : "--:--");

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
        final float d = ctx.getResources().getDisplayMetrics().density;

        int cardW = Math.round((1160f / 1440f) * W);
        int cardH = Math.round((2072f / 3168f) * H);
        int cardLeft = Math.round((140f / 1440f) * W);
        int cardTop = Math.round((712f / 3168f) * H);
        final float sx = cardW / 1160f;
        final float sy = cardH / 2072f;

        FrameLayout card = new FrameLayout(ctx);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(0x66000000);
        float cardRadius = 0.08f * W;
        bg.setCornerRadius(cardRadius);
        bg.setStroke(Math.max(1, Math.round(d)), 0x26FFFFFF);
        card.setBackground(bg);
        if (CcGlass.apply(ctx, card, cardRadius, true)) card.setBackground(null);

        // ── 封面（正方形，占满卡片内宽）──
        sCoverBox = new FrameLayout(ctx);
        GradientDrawable cbg = new GradientDrawable();
        cbg.setShape(GradientDrawable.RECTANGLE);
        cbg.setColor(0x33FFFFFF);
        cbg.setCornerRadius(36f * sx);
        sCoverBox.setBackground(cbg);
        sCoverBox.setClipToOutline(true);
        sCoverBox.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), 36f * sx);
            }
        });
        sCover = new ImageView(ctx);
        sCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        sCoverBox.addView(sCover, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams coverLp = new FrameLayout.LayoutParams(
                Math.round(984f * sx), Math.round(984f * sy));
        coverLp.leftMargin = Math.round(88f * sx);
        coverLp.topMargin = Math.round(88f * sy);
        card.addView(sCoverBox, coverLp);

        // ── 标题行：左标题 / 右 "···" ──
        LinearLayout titleRow = new LinearLayout(ctx);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        sTitle = new TextView(ctx);
        sTitle.setText("未在播放");
        sTitle.setTextSize(13.2f);
        sTitle.setTextColor(WHITE);
        sTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        sTitle.setSingleLine(true);
        sTitle.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        sTitle.setMarqueeRepeatLimit(-1);
        sTitle.setFocusable(true);
        sTitle.setFocusableInTouchMode(true);
        sTitle.setSelected(true);
        sTitle.setGravity(Gravity.CENTER_VERTICAL);
        sTitle.setIncludeFontPadding(false);
        titleRow.addView(sTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Dots more = new Dots(ctx);
        more.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showOutputSwitcher(lastCtx); }
        });
        titleRow.addView(more, new LinearLayout.LayoutParams(
                Math.round(74f * sx), Math.round(36f * sy)));
        FrameLayout.LayoutParams titleLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, Math.round(70f * sy));
        titleLp.leftMargin = Math.round(88f * sx);
        titleLp.rightMargin = Math.round(124f * sx);
        titleLp.topMargin = Math.round(1184f * sy);
        card.addView(titleRow, titleLp);

        // ── 歌手 ──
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
        sArtist.setVisibility(View.GONE);
        FrameLayout.LayoutParams artistLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        artistLp.leftMargin = Math.round(88f * sx);
        artistLp.rightMargin = Math.round(88f * sx);
        artistLp.topMargin = Math.round(1240f * sy);
        card.addView(sArtist, artistLp);

        // ── 进度条 ──
        int trackH = Math.round(25f * sy);
        sProg = new Progress(ctx, FILL, TRACK, trackH, false);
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
        FrameLayout.LayoutParams progLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, Math.round(64f * sy));
        progLp.leftMargin = Math.round(87f * sx);
        progLp.rightMargin = Math.round(89f * sx);
        progLp.topMargin = Math.round(1332f * sy);
        card.addView(sProg, progLp);

        // ── 时间行 ──
        LinearLayout times = new LinearLayout(ctx);
        times.setOrientation(LinearLayout.HORIZONTAL);
        sCur = new TextView(ctx);
        sCur.setText("--:--");
        sCur.setTextSize(11);
        sCur.setTextColor(TIME_COLOR);
        sTotal = new TextView(ctx);
        sTotal.setText("--:--");
        sTotal.setTextSize(11);
        sTotal.setTextColor(TIME_COLOR);
        sTotal.setGravity(Gravity.END);
        times.addView(sCur, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        times.addView(sTotal, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        FrameLayout.LayoutParams timesLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        timesLp.leftMargin = Math.round(88f * sx);
        timesLp.rightMargin = Math.round(88f * sx);
        timesLp.topMargin = Math.round(1410f * sy);
        card.addView(times, timesLp);

        // ── 播放控制 ──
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
        FrameLayout.LayoutParams ctrlLp = new FrameLayout.LayoutParams(
                Math.round(660f * sx), Math.round(120f * sy));
        ctrlLp.leftMargin = Math.round(256f * sx);
        ctrlLp.topMargin = Math.round(1518f * sy);
        card.addView(sCtrl, ctrlLp);

        // ── 音量行：小喇叭 + 滑条 + 大喇叭 ──
        LinearLayout volRow = new LinearLayout(ctx);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        volRow.setGravity(Gravity.CENTER_VERTICAL);
        Icon spkSmall = new Icon(ctx, Icon.SPEAKER_SMALL, INACTIVE);
        volRow.addView(spkSmall, new LinearLayout.LayoutParams(
                Math.round(32f * sx), Math.round(48f * sy)));
        sVol = new Progress(ctx, FILL, TRACK, trackH, false);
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
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                Math.round(768f * sx), Math.round(25f * sy));
        vlp.leftMargin = Math.round(53f * sx);
        vlp.rightMargin = Math.round(47f * sx);
        volRow.addView(sVol, vlp);
        Icon spkLarge = new Icon(ctx, Icon.SPEAKER_LARGE, INACTIVE_WAVES);
        volRow.addView(spkLarge, new LinearLayout.LayoutParams(
                Math.round(68f * sx), Math.round(50f * sy)));
        FrameLayout.LayoutParams volLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, Math.round(50f * sy));
        volLp.leftMargin = Math.round(95f * sx);
        volLp.rightMargin = Math.round(95f * sx);
        volLp.topMargin = Math.round(1764f * sy);
        card.addView(volRow, volLp);
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                if (max > 0) sVol.setFraction(cur / (float) max);
            }
        } catch (Throwable ignored) {}

        // ── 隔空播放胶囊 ──
        LinearLayout pill = new LinearLayout(ctx);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        GradientDrawable pbg = new GradientDrawable();
        pbg.setShape(GradientDrawable.RECTANGLE);
        pbg.setColor(PILL_BG);
        pbg.setCornerRadius(58f * sy);
        pill.setBackground(pbg);
        pill.setClickable(true);
        Icon ap = new Icon(ctx, Icon.AIRPLAY, 0xFFFFFFFF);
        pill.addView(ap, new LinearLayout.LayoutParams(
                Math.round(48f * sx), Math.round(48f * sy)));
        TextView apt = new TextView(ctx);
        apt.setText("隔空播放");
        apt.setTextSize(11.7f);
        apt.setTextColor(0xFFFFFFFF);
        apt.setIncludeFontPadding(false);
        LinearLayout.LayoutParams atlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        atlp.leftMargin = Math.round(19f * sx);
        pill.addView(apt, atlp);
        pill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showOutputSwitcher(lastCtx); }
        });
        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
                Math.round(338f * sx), Math.round(116f * sy));
        pillLp.leftMargin = Math.round(410f * sx);
        pillLp.topMargin = Math.round(1868f * sy);
        card.addView(pill, pillLp);

        FrameLayout.LayoutParams cplp = new FrameLayout.LayoutParams(cardW, cardH);
        cplp.leftMargin = cardLeft;
        cplp.topMargin = cardTop;
        panel.addView(card, cplp);
        sRoot = card;
    }

    private static void showOutputSwitcher(Context ctx) {
        if (ctx == null) return;
        try {
            android.media.MediaRouter2 mr2 = android.media.MediaRouter2.getInstance(ctx);
            if (mr2 != null) mr2.showSystemOutputSwitcher();
        } catch (Throwable ignored) {}
    }

    // ══════════════════════════════════════════════════════════════
    //  melox 矢量路径（坐标归一化：高度 = 1，y 向下）
    // ══════════════════════════════════════════════════════════════

    /** melox SpeakerLowInkPath（喇叭体，墨迹宽高比 0.6752）。 */
    private static Path SpeakerLowPath() {
        Path p = new Path();
        p.moveTo(0.611f, 1.0f);
        p.quadTo(0.611f, 1.0f, 0.591f, 1.0f);
        p.quadTo(0.574f, 0.991f, 0.556f, 0.983f);
        p.quadTo(0.546f, 0.974f, 0.537f, 0.964f);
        p.lineTo(0.295f, 0.735f);
        p.quadTo(0.29f, 0.73f, 0.281f, 0.73f);
        p.lineTo(0.118f, 0.73f);
        p.quadTo(0.118f, 0.73f, 0.061f, 0.73f);
        p.quadTo(0.031f, 0.699f, 0.0f, 0.668f);
        p.quadTo(0.0f, 0.637f, 0.0f, 0.606f);
        p.lineTo(0.0f, 0.395f);
        p.quadTo(0.0f, 0.395f, 0.0f, 0.334f);
        p.quadTo(0.031f, 0.302f, 0.061f, 0.271f);
        p.quadTo(0.09f, 0.271f, 0.118f, 0.271f);
        p.lineTo(0.281f, 0.271f);
        p.quadTo(0.29f, 0.271f, 0.295f, 0.266f);
        p.lineTo(0.537f, 0.039f);
        p.quadTo(0.537f, 0.039f, 0.559f, 0.019f);
        p.quadTo(0.575f, 0.009f, 0.59f, 0.0f);
        p.quadTo(0.6f, 0.0f, 0.61f, 0.0f);
        p.quadTo(0.61f, 0.0f, 0.639f, 0.0f);
        p.quadTo(0.657f, 0.02f, 0.675f, 0.039f);
        p.quadTo(0.675f, 0.053f, 0.675f, 0.067f);
        p.lineTo(0.675f, 0.937f);
        p.quadTo(0.675f, 0.937f, 0.675f, 0.964f);
        p.quadTo(0.657f, 0.982f, 0.639f, 1.0f);
        p.quadTo(0.625f, 1.0f, 0.611f, 1.0f);
        p.close();
        return p;
    }

    /** melox SpeakerHighInkPath（喇叭体 + 两条声波，墨迹宽高比 1.5016）。 */
    private static Path SpeakerHighPath() {
        Path p = new Path();
        p.moveTo(0.579f, 0.975f);
        p.quadTo(0.579f, 0.975f, 0.56f, 0.975f);
        p.quadTo(0.543f, 0.967f, 0.527f, 0.959f);
        p.quadTo(0.518f, 0.95f, 0.508f, 0.941f);
        p.lineTo(0.28f, 0.724f);
        p.quadTo(0.274f, 0.719f, 0.266f, 0.719f);
        p.lineTo(0.112f, 0.719f);
        p.quadTo(0.112f, 0.719f, 0.058f, 0.719f);
        p.quadTo(0.029f, 0.69f, 0.0f, 0.66f);
        p.quadTo(0.0f, 0.631f, 0.0f, 0.601f);
        p.lineTo(0.0f, 0.402f);
        p.quadTo(0.0f, 0.402f, 0.0f, 0.344f);
        p.quadTo(0.029f, 0.314f, 0.058f, 0.284f);
        p.quadTo(0.085f, 0.284f, 0.112f, 0.284f);
        p.lineTo(0.266f, 0.284f);
        p.quadTo(0.274f, 0.284f, 0.28f, 0.279f);
        p.lineTo(0.508f, 0.065f);
        p.quadTo(0.508f, 0.065f, 0.529f, 0.045f);
        p.quadTo(0.544f, 0.036f, 0.559f, 0.028f);
        p.quadTo(0.568f, 0.028f, 0.578f, 0.028f);
        p.quadTo(0.578f, 0.028f, 0.605f, 0.028f);
        p.quadTo(0.622f, 0.046f, 0.639f, 0.065f);
        p.quadTo(0.639f, 0.078f, 0.639f, 0.091f);
        p.lineTo(0.639f, 0.914f);
        p.quadTo(0.639f, 0.914f, 0.639f, 0.94f);
        p.quadTo(0.623f, 0.957f, 0.606f, 0.975f);
        p.quadTo(0.592f, 0.975f, 0.579f, 0.975f);
        p.moveTo(0.831f, 0.729f);
        p.quadTo(0.831f, 0.729f, 0.815f, 0.718f);
        p.quadTo(0.813f, 0.7f, 0.811f, 0.683f);
        p.quadTo(0.817f, 0.674f, 0.823f, 0.665f);
        p.quadTo(0.823f, 0.665f, 0.846f, 0.633f);
        p.quadTo(0.859f, 0.59f, 0.872f, 0.547f);
        p.quadTo(0.872f, 0.524f, 0.872f, 0.501f);
        p.quadTo(0.872f, 0.501f, 0.872f, 0.454f);
        p.quadTo(0.859f, 0.411f, 0.847f, 0.368f);
        p.quadTo(0.835f, 0.352f, 0.823f, 0.336f);
        p.quadTo(0.823f, 0.336f, 0.81f, 0.319f);
        p.quadTo(0.813f, 0.301f, 0.815f, 0.283f);
        p.quadTo(0.823f, 0.277f, 0.831f, 0.272f);
        p.quadTo(0.831f, 0.272f, 0.845f, 0.262f);
        p.quadTo(0.862f, 0.265f, 0.878f, 0.269f);
        p.quadTo(0.884f, 0.276f, 0.889f, 0.284f);
        p.quadTo(0.889f, 0.284f, 0.92f, 0.325f);
        p.quadTo(0.938f, 0.382f, 0.955f, 0.439f);
        p.quadTo(0.955f, 0.47f, 0.955f, 0.501f);
        p.quadTo(0.955f, 0.501f, 0.955f, 0.562f);
        p.quadTo(0.938f, 0.619f, 0.92f, 0.676f);
        p.quadTo(0.905f, 0.696f, 0.889f, 0.717f);
        p.quadTo(0.889f, 0.717f, 0.878f, 0.732f);
        p.quadTo(0.862f, 0.735f, 0.845f, 0.738f);
        p.quadTo(0.838f, 0.734f, 0.831f, 0.729f);
        p.moveTo(1.03f, 0.869f);
        p.quadTo(1.03f, 0.869f, 1.016f, 0.859f);
        p.quadTo(1.014f, 0.842f, 1.012f, 0.825f);
        p.quadTo(1.017f, 0.817f, 1.023f, 0.809f);
        p.quadTo(1.023f, 0.809f, 1.066f, 0.746f);
        p.quadTo(1.091f, 0.666f, 1.115f, 0.586f);
        p.quadTo(1.115f, 0.543f, 1.115f, 0.501f);
        p.quadTo(1.115f, 0.501f, 1.115f, 0.415f);
        p.quadTo(1.091f, 0.335f, 1.067f, 0.255f);
        p.quadTo(1.045f, 0.223f, 1.023f, 0.192f);
        p.quadTo(1.023f, 0.192f, 1.011f, 0.176f);
        p.quadTo(1.013f, 0.159f, 1.016f, 0.142f);
        p.quadTo(1.023f, 0.137f, 1.03f, 0.132f);
        p.quadTo(1.03f, 0.132f, 1.045f, 0.121f);
        p.quadTo(1.062f, 0.125f, 1.079f, 0.128f);
        p.quadTo(1.084f, 0.136f, 1.089f, 0.143f);
        p.quadTo(1.089f, 0.143f, 1.141f, 0.213f);
        p.quadTo(1.17f, 0.307f, 1.198f, 0.401f);
        p.quadTo(1.198f, 0.451f, 1.198f, 0.501f);
        p.quadTo(1.198f, 0.501f, 1.198f, 0.6f);
        p.quadTo(1.17f, 0.693f, 1.141f, 0.787f);
        p.quadTo(1.115f, 0.822f, 1.089f, 0.858f);
        p.quadTo(1.089f, 0.858f, 1.079f, 0.873f);
        p.quadTo(1.062f, 0.876f, 1.045f, 0.879f);
        p.quadTo(1.038f, 0.874f, 1.03f, 0.869f);
        p.moveTo(1.28f, 0.987f);
        p.quadTo(1.28f, 0.987f, 1.261f, 0.974f);
        p.quadTo(1.258f, 0.951f, 1.255f, 0.929f);
        p.quadTo(1.262f, 0.918f, 1.27f, 0.907f);
        p.quadTo(1.27f, 0.907f, 1.327f, 0.824f);
        p.quadTo(1.359f, 0.719f, 1.392f, 0.614f);
        p.quadTo(1.392f, 0.557f, 1.392f, 0.5f);
        p.quadTo(1.392f, 0.5f, 1.392f, 0.387f);
        p.quadTo(1.36f, 0.281f, 1.328f, 0.176f);
        p.quadTo(1.299f, 0.135f, 1.27f, 0.094f);
        p.quadTo(1.27f, 0.094f, 1.254f, 0.072f);
        p.quadTo(1.257f, 0.049f, 1.261f, 0.027f);
        p.quadTo(1.27f, 0.02f, 1.28f, 0.013f);
        p.quadTo(1.28f, 0.013f, 1.3f, 0.0f);
        p.quadTo(1.322f, 0.004f, 1.344f, 0.009f);
        p.quadTo(1.351f, 0.019f, 1.358f, 0.029f);
        p.quadTo(1.358f, 0.029f, 1.426f, 0.121f);
        p.quadTo(1.464f, 0.245f, 1.502f, 0.369f);
        p.quadTo(1.502f, 0.435f, 1.502f, 0.5f);
        p.quadTo(1.502f, 0.5f, 1.502f, 0.631f);
        p.quadTo(1.464f, 0.755f, 1.426f, 0.878f);
        p.quadTo(1.392f, 0.925f, 1.358f, 0.972f);
        p.quadTo(1.358f, 0.972f, 1.344f, 0.992f);
        p.quadTo(1.322f, 0.996f, 1.3f, 1.0f);
        p.quadTo(1.29f, 0.994f, 1.28f, 0.987f);
        p.close();
        return p;
    }

    // ══════════════════════════════════════════════════════════════
    //  自绘控件
    // ══════════════════════════════════════════════════════════════

    /** 一条带圆角填充的进度条/音量条：点击不定位，长按放大，拖动按相对距离调整。 */
    private static final class Progress extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float frac;
        private final float h;
        private final int track;
        private final boolean knob;
        private OnFraction cb;
        private boolean down;
        private float downX;
        private float startFrac;
        private float scale = 1f;
        private boolean magnified;
        private ValueAnimator scaleAnim;

        private final Runnable longPress = new Runnable() {
            @Override public void run() {
                if (!down) return;
                magnified = true;
                animateScale(2.2f);
            }
        };

        Progress(Context c, int color, int trackColor, int height, boolean knob) {
            super(c);
            h = Math.max(1, height);
            track = trackColor;
            this.knob = knob;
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
            if (scale != 1f) {
                c.save();
                c.translate(w / 2f, y);
                c.scale(scale, scale);
                c.translate(-w / 2f, -y);
            }
            p.setColor(track);
            c.drawRoundRect(0, y - r, w, y + r, r, r, p);
            p.setColor(0xFFFFFFFF);
            float fw = Math.max(0f, w * frac);
            c.drawRoundRect(0, y - r, fw, y + r, r, r, p);
            if (knob) c.drawCircle(fw, y, h * 1.6f, p);
            if (scale != 1f) c.restore();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                down = true;
                downX = e.getX();
                startFrac = frac;
                magnified = false;
                removeCallbacks(longPress);
                postDelayed(longPress, 380L);
                return true;
            }
            if (a == MotionEvent.ACTION_MOVE) {
                float dx = e.getX() - downX;
                if (Math.abs(dx) > 8f) removeCallbacks(longPress);
                if (!magnified && Math.abs(dx) <= 8f) return true;
                frac = clamp(startFrac + dx / Math.max(1, getWidth()));
                invalidate();
                if (cb != null) cb.onFraction(frac, true);
                return true;
            }
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                down = false;
                removeCallbacks(longPress);
                if (magnified) animateScale(1f);
                magnified = false;
                return true;
            }
            return true;
        }

        private void animateScale(float to) {
            if (scaleAnim != null) scaleAnim.cancel();
            scaleAnim = ValueAnimator.ofFloat(scale, to);
            scaleAnim.setDuration(140L);
            scaleAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator a) {
                    scale = (Float) a.getAnimatedValue();
                    invalidate();
                }
            });
            scaleAnim.start();
        }

        private float clamp(float f) { return f < 0 ? 0 : (f > 1 ? 1 : f); }

        interface OnFraction { void onFraction(float f, boolean fromUser); }
    }

    /** 上一首 / 播放暂停 / 下一首。 */
    private static final class Controls extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sfPaint = new Paint(
                Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        private final Rect bounds = new Rect();
        // SF Symbols 码位在辅助平面，必须走 Character.toChars；强转 char 会截断成 0x0284 等乱码。
        private final String playGlyph = new String(Character.toChars(0x100284));
        private final String pauseGlyph = new String(Character.toChars(0x100286));
        private final String prevGlyph = new String(Character.toChars(0x10028A));
        private final String nextGlyph = new String(Character.toChars(0x10028C));
        private boolean playing;
        private int hit = -1;
        private OnAction cb;

        Controls(Context c) {
            super(c);
            setClickable(true);
            Typeface tf = sfTypeface(c);
            if (tf != null) {
                sfPaint.setTypeface(tf);
                sfPaint.setTextAlign(Paint.Align.LEFT);
            }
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
            // 参考图墨迹：上一首 117x74、播放 106x119、下一首 126x71（120 高的控制区内）
            drawGlyph(c, prevGlyph, PREV_COLOR, w * 0.141f, cy, h * 0.617f);
            drawGlyph(c, nextGlyph, NEXT_COLOR, w * 0.849f, cy, h * 0.592f);
            drawGlyph(c, playing ? pauseGlyph : playGlyph, Color.WHITE, cx, cy, h * 0.992f);
        }

        private void drawGlyph(Canvas c, String glyph, int color, float centerX,
                               float centerY, float targetHeight) {
            sfPaint.setColor(color);
            sfPaint.setTextSize(100f);
            sfPaint.getTextBounds(glyph, 0, glyph.length(), bounds);
            float bh = Math.max(1, bounds.bottom - bounds.top);
            float size = 100f * targetHeight / bh;
            if (size <= 0) return;
            sfPaint.setTextSize(size);
            sfPaint.getTextBounds(glyph, 0, glyph.length(), bounds);
            float x = centerX - (bounds.left + bounds.right) / 2f;
            float baseline = centerY - (bounds.top + bounds.bottom) / 2f;
            c.drawText(glyph, x, baseline, sfPaint);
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

    /** 标题行右侧的六个小圆点。 */
    private static final class Dots extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        Dots(Context c) {
            super(c);
            p.setColor(DOTS_COLOR);
            setClickable(true);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            float cy = h / 2f;
            float r = Math.min(w, h) * 0.09f;
            float step = (w - r * 2f) / 5f;
            for (int i = 0; i < 6; i++) {
                c.drawCircle(r + step * i, cy, r, p);
            }
        }
    }

    /** melox 高精度矢量图标：喇叭（小/大）、隔空播放。 */
    private static final class Icon extends View {
        static final int SPEAKER_SMALL = 0;
        static final int SPEAKER_LARGE = 1;
        static final int AIRPLAY = 2;

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int kind;

        Icon(Context c, int kind, int color) {
            super(c);
            this.kind = kind;
            p.setColor(color);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (kind == AIRPLAY) drawAirPlay(c, w, h);
            else drawSpeaker(c, w, h, kind == SPEAKER_LARGE);
        }

        /** melox SpeakerLowInkPath / SpeakerHighInkPath：高 = 1、宽 = 0.6752 / 1.5016。 */
        private void drawSpeaker(Canvas c, float w, float h, boolean waves) {
            float aspect = waves ? 1.5016f : 0.6752f;
            float s = Math.min(w / aspect, h);
            float dx = (w - aspect * s) / 2f;
            float dy = (h - s) / 2f;
            Path path = new Path();
            Matrix m = new Matrix();
            m.postScale(s, s);
            m.postTranslate(dx, dy);
            if (waves) path = new Path(SpeakerHighPath());
            else path = new Path(SpeakerLowPath());
            path.transform(m);
            c.drawPath(path, p);
        }

        /** melox AirPlay：三条同心弧（平切端帽）+ 底部实心圆角三角，墨迹宽高比 1.0348。 */
        private void drawAirPlay(Canvas c, float w, float h) {
            float aspect = 1.0348f;
            float s = Math.min(w / aspect, h);
            float dx = (w - aspect * s) / 2f;
            float dy = (h - s) / 2f;
            float cx = dx + 0.51624f * s;
            float cy = dy + 0.52436f * s;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(0.0789f * s);
            p.setStrokeCap(Paint.Cap.BUTT);
            float[] radii = {0.48376f, 0.33759f, 0.19374f};
            float[] theta = {135.33f, 133.37f, 128.52f};
            for (int i = 0; i < 3; i++) {
                float r = radii[i] * s;
                c.drawArc(new RectF(cx - r, cy - r, cx + r, cy + r),
                        270f - theta[i], 2f * theta[i], false, p);
            }
            p.setStyle(Paint.Style.FILL);
            Path tri = new Path();
            tri.moveTo(dx + 0.54818f * s, dy + 0.60629f * s);
            tri.lineTo(dx + 0.85325f * s, dy + 0.96775f * s);
            tri.quadTo(dx + 0.87852f * s, dy + 0.99768f * s,
                    dx + 0.83935f * s, dy + 0.99768f * s);
            tri.lineTo(dx + 0.19313f * s, dy + 0.99768f * s);
            tri.quadTo(dx + 0.15397f * s, dy + 0.99768f * s,
                    dx + 0.17923f * s, dy + 0.96775f * s);
            tri.lineTo(dx + 0.48430f * s, dy + 0.60629f * s);
            tri.quadTo(dx + 0.51624f * s, dy + 0.56845f * s,
                    dx + 0.54818f * s, dy + 0.60629f * s);
            tri.close();
            c.drawPath(tri, p);
        }
    }
}
