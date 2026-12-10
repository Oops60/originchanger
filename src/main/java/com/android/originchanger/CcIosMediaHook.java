package com.android.originchanger;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/**
 * iOS 风格媒体播放卡 hook（阶段②）—— 把原生媒体卡换成自绘 CcIosMediaCardView。
 *
 * 注入点（子代理逆向确认）：VivoQs4x2MixWidgetController.set4x2MixWidget(View)Z
 *   p1 = 外部传入的音乐卡真实 View（跨进程 musicwidgetmix RemoteView）。
 *   本插件只承载它给的 View，歌名/封面等数据在 musicwidgetmix 进程（R8 抽空，无法 hook 赋值点）。
 *
 * 数据策略：改用**标准 Android MediaSessionManager**（SystemUI 有权限，独立于 vivo AIDL）
 *   —— 监听活跃 MediaSession，取 Metadata（歌名/歌手/封面）+ PlaybackState（播放态/进度）。
 *   失败优雅降级为空卡（不崩、不影响原生）。
 *
 * 逻辑（复用磁贴 overlay 模式）：
 *   · 拦 set4x2MixWidget，先 proceed（原生正常 setup），再对根容器叠自绘媒体卡
 *   · 原生容器隐藏，自绘填满；控制钮 → 反射调用原生播放控制（或 MediaController transport）
 *   · MediaSessionManager 回调 → setMedia/setProgress 更新自绘卡
 *
 * 硬规则：作用在原生控制中心内，隐藏非双渲染，不改色不叠可见层。全程 try/catch + Safety。
 */
public final class CcIosMediaHook {

    private static final String TAG = "CcIosMedia";
    private static final String CLS_MIX_CONTROLLER =
            "com.vivo.systemuiplugin.systemui.qs.VivoQs4x2MixWidgetController";

    private static volatile MediaSessionManager sMediaSessionMgr;
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    /** 当前活跃 MediaController（用于 transport 控制）。 */
    private static volatile MediaController sActiveController;

    /** realView/容器 → 自绘媒体卡（防重复 + 更新）。 */
    private static final java.util.WeakHashMap<View, CcIosMediaCardView> MIRROR =
            new java.util.WeakHashMap<>();
    private static final java.util.WeakHashMap<View, Boolean> OVERLAID =
            new java.util.WeakHashMap<>();

    public interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcIosMediaHook() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> ctrlCls = Class.forName(CLS_MIX_CONTROLLER, false, pluginCl);
            Method set4x2 = ctrlCls.getDeclaredMethod("set4x2MixWidget", View.class);
            xposed.hook(set4x2).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();   // 原生先正常 setup（拿到真实 View 容器）
                    try {
                        Object self = chain.getThisObject();
                        View arg0 = argAsView(chain, 0);
                        if (self instanceof View) {
                            overlayMediaCard((View) self, arg0, pluginCl, sink);
                        } else if (arg0 instanceof ViewGroup) {
                            // self 非 View 时退化为对传入 View 的父容器操作
                            View parent = (View) arg0.getParent();
                            if (parent instanceof ViewGroup) {
                                overlayMediaCard(parent, arg0, pluginCl, sink);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-media-setup", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "CcIosMediaHook installed (set4x2MixWidget)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcIosMediaHook install skip: " + t);
        }
    }

    private static View argAsView(XposedInterface.Chain chain, int idx) {
        try {
            Object a = chain.getArg(idx);
            if (a instanceof View) return (View) a;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 对媒体卡根容器叠自绘 CcIosMediaCardView。 */
    private static void overlayMediaCard(final View rootView, final View nativeCard,
                                         final ClassLoader pluginCl, final LogSink sink) {
        if (!(rootView instanceof ViewGroup)) return;
        final ViewGroup container = (ViewGroup) rootView;
        // 防重复：容器或 nativeCard 已 overlay 过就跳过
        if (OVERLAID.containsKey(container) || OVERLAID.containsKey(nativeCard)) return;
        try {
            Context ctx = container.getContext();
            final CcIosMediaCardView card = new CcIosMediaCardView(ctx);

            card.setMediaListener(new CcIosMediaCardView.MediaListener() {
                @Override
                public void onPlay() { transportToggle(); }
                @Override
                public void onPrev() { transportSkipToPrevious(); }
                @Override
                public void onNext() { transportSkipToNext(); }
                @Override
                public void onSeek(float fraction) { transportSeek(fraction); }
            });

            // 原生卡片隐藏（仍挂载），自绘填满
            nativeCard.setVisibility(View.INVISIBLE);
            OVERLAID.put(container, Boolean.TRUE);
            OVERLAID.put(nativeCard, Boolean.TRUE);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            container.addView(card, lp);
            MIRROR.put(container, card);
            sink.log(Log.INFO, TAG, "media card overlaid");

            // 注册 MediaSessionManager 数据源，驱动自绘卡
            setupMediaData(ctx, card, sink);
        } catch (Throwable t) {
            Safety.fail("cc-media-overlay", t);
        }
    }

    // ------------------------------------------------------------ 数据源：MediaSessionManager

    private static void setupMediaData(final Context ctx, final CcIosMediaCardView card,
                                       final LogSink sink) {
        try {
            MediaSessionManager msm = getMediaSessionManager(ctx);
            if (msm == null) {
                sink.log(Log.WARN, TAG, "MediaSessionManager unavailable, media card empty");
                return;
            }
            sMediaSessionMgr = msm;
            android.content.ComponentName cn = new android.content.ComponentName(ctx,
                    "com.android.systemui.SystemUIService");
            MediaSessionManager.OnActiveSessionsChangedListener listener =
                    new MediaSessionManager.OnActiveSessionsChangedListener() {
                        @Override
                        public void onActiveSessionsChanged(List<MediaController> controllers) {
                            updateFromControllers(card, controllers);
                        }
                    };
            msm.addOnActiveSessionsChangedListener(listener, cn, sMain);
            // 初始拉一次
            List<MediaController> cur = msm.getActiveSessions(cn);
            updateFromControllers(card, cur);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "setupMediaData failed: " + t);
        }
    }

    private static MediaSessionManager getMediaSessionManager(Context ctx) {
        try {
            Object svc = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (svc instanceof MediaSessionManager) return (MediaSessionManager) svc;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void updateFromControllers(final CcIosMediaCardView card,
                                              List<MediaController> controllers) {
        if (card == null || controllers == null || controllers.isEmpty()) {
            sMain.post(new Runnable() {
                @Override
                public void run() {
                    card.setMedia(null, "", "");
                }
            });
            return;
        }
        // 取第一个活跃 session
        final MediaController mc = controllers.get(0);
        sActiveController = mc;
        MediaMetadata meta = mc.getMetadata();
        PlaybackState ps = mc.getPlaybackState();
        CharSequence title = meta != null ? meta.getText(MediaMetadata.METADATA_KEY_TITLE) : null;
        CharSequence artist = meta != null ? meta.getText(MediaMetadata.METADATA_KEY_ARTIST) : null;
        Bitmap coverBmp = meta != null ? meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) : null;
        Drawable cover = coverBmp != null ? new BitmapDrawable(coverBmp) : null;
        final CharSequence t = title != null ? title : "";
        final CharSequence a = artist != null ? artist : "";
        final long pos = ps != null ? ps.getPosition() : 0L;
        final long dur = (meta != null) ? meta.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L;
        sMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    card.setMedia(cover, t, a);
                    card.setProgress(pos, dur, false);
                } catch (Throwable ignored) {
                }
            }
        });
        // 进度轮询（简化：注册 Controller.Callback 更新播放态/进度）
        registerProgressUpdates(mc, card);
    }

    private static void registerProgressUpdates(final MediaController mc,
                                                final CcIosMediaCardView card) {
        try {
            mc.registerCallback(new MediaController.Callback() {
                @Override
                public void onPlaybackStateChanged(PlaybackState state) {
                    final long pos = state != null ? state.getPosition() : 0L;
                    sMain.post(new Runnable() {
                        @Override
                        public void run() {
                            try { card.setProgress(pos, lastDuration(), false); } catch (Throwable ignored) {}
                        }
                    });
                }

                @Override
                public void onMetadataChanged(MediaMetadata metadata) {
                    if (metadata == null) return;
                    final CharSequence title = metadata.getText(MediaMetadata.METADATA_KEY_TITLE);
                    final CharSequence artist = metadata.getText(MediaMetadata.METADATA_KEY_ARTIST);
                    Bitmap bmp = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                    final Drawable cover = bmp != null ? new BitmapDrawable(bmp) : null;
                    final long dur = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    sMain.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                card.setMedia(cover, title != null ? title : "",
                                        artist != null ? artist : "");
                                lastDur = dur;
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static volatile long lastDur = 0L;
    private static long lastDuration() {
        return lastDur;
    }

    // ------------------------------------------------------------ transport 控制

    private static void transportToggle() {
        MediaController mc = sActiveController;
        if (mc == null) return;
        try {
            mc.getTransportControls().play();
        } catch (Throwable ignored) {
        }
    }

    private static void transportSkipToPrevious() {
        MediaController mc = sActiveController;
        if (mc == null) return;
        try {
            mc.getTransportControls().skipToPrevious();
        } catch (Throwable ignored) {
        }
    }

    private static void transportSkipToNext() {
        MediaController mc = sActiveController;
        if (mc == null) return;
        try {
            mc.getTransportControls().skipToNext();
        } catch (Throwable ignored) {
        }
    }

    private static void transportSeek(float fraction) {
        MediaController mc = sActiveController;
        if (mc == null) return;
        try {
            PlaybackState ps = mc.getPlaybackState();
            long dur = lastDur;
            if (dur > 0) {
                mc.getTransportControls().seekTo((long) (fraction * dur));
            }
        } catch (Throwable ignored) {
        }
    }
}