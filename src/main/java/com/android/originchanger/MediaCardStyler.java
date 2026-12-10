package com.android.originchanger;

import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.widget.ImageButton;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 媒体卡片控制按钮图标替换。
 *
 * 目标：控制中心右侧「音乐」卡片里的三个 ImageButton
 *   ib_prev_song   → 上一首
 *   ib_play_pause  → 播放/暂停
 *   ib_next_song   → 下一首
 *
 * 这些按钮属于独立 APK com.vivo.musicmixcard（/system/app/VivoMusicMixCard），
 * 以插件方式加载进 SystemUI 进程，所以 hook 框架类 ImageView 即可。
 *
 * ★ 关键：不能硬编码资源 ID。
 *   musicmixcard 作为插件加载时资源 ID 会被重映射，
 *   APK 里写的 0x7f0900ff 在运行时对不上。
 *   必须用 getResources().getResourceEntryName(id) 按名字判断。
 */
final class MediaCardStyler {

    private static final String TAG = "QsCard";

    /** 播放/暂停按钮的状态 */
    private static final java.util.Map<View, Boolean> PLAYING =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** ⚠ 2026-11-17 CPU 优化：日志限频计数器 */
    private static final java.util.concurrent.atomic.AtomicInteger DBG =
            new java.util.concurrent.atomic.AtomicInteger();

    /** ⚠ 2026-11-17 CPU 优化：资源 id 名缓存（弱键）。
     * 全局 hook 了 ImageView.setImageDrawable/setImageResource —— 整个
     * SystemUI 进程所有图标设置都会经过这里。旧实现每次都对任何 ImageButton
     * 调 getResourceEntryName（资源表字符串查询），是进程级高频过滤器。
     * 缓存后每个实例只查一次；插件重建 View 时新实例自然重新缓存。 */
    private static final java.util.Map<View, String> IDNAME_CACHE =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** 只关心这三个 id；其它 id 直接短路 */
    private static boolean isMediaButton(String name) {
        return "ib_prev_song".equals(name) || "ib_next_song".equals(name)
                || "ib_play_pause".equals(name);
    }

    private MediaCardStyler() {}

    /** 按 resource-id 名称判断（插件资源 ID 会重映射，不能硬编码数值） */
    private static String idName(View v) {
        String cached = IDNAME_CACHE.get(v);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        String name = null;
        try {
            int id = v.getId();
            if (id == View.NO_ID) {
                // 无 id：缓存占位（空串表示 null），避免每帧再查
                IDNAME_CACHE.put(v, "");
            } else {
                name = v.getResources().getResourceEntryName(id);
                IDNAME_CACHE.put(v, name == null ? "" : name);
            }
        } catch (Throwable t) {
            // 资源表查询失败：也缓存占位，避免重复失败开销
            if (!IDNAME_CACHE.containsKey(v)) IDNAME_CACHE.put(v, "");
        }
        return name;
    }

    static void install(XposedInterface api, LogSink log) {
        try {
            Method m = android.widget.ImageView.class.getDeclaredMethod(
                    "setImageDrawable", Drawable.class);

            final java.util.concurrent.atomic.AtomicInteger hits =
                    new java.util.concurrent.atomic.AtomicInteger();

            api.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof ImageButton) {
                            ImageButton ib = (ImageButton) self;
                            String name = idName(ib);
                            if (!isMediaButton(name)) {
                                return chain.proceed();   // 非媒体按钮直接放行，不查资源名
                            }

                            if ("ib_prev_song".equals(name)) {
                                MediaIconDrawable d =
                                        new MediaIconDrawable(MediaIconDrawable.PREV, pickTint(ib));
                                d.setDensity(ib.getResources().getDisplayMetrics().density);
                                chain.proceed(new Object[]{d});
                                // ⚠ 2026-11-17 CPU 优化：日志限频（原来每次设置都 post+Runnable 打日志）
                                if (DBG.getAndIncrement() < 10) {
                                    final ImageButton fb = ib;
                                    ib.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            Drawable dd = fb.getDrawable();
                                            log.log(Log.INFO, TAG, "prev: btn="
                                                    + fb.getWidth() + "x" + fb.getHeight()
                                                    + " bounds="
                                                    + (dd == null ? "-" : dd.getBounds().width()
                                                    + "x" + dd.getBounds().height())
                                                    + " scaleType=" + fb.getScaleType()
                                                    + " padding=" + fb.getPaddingLeft()
                                                    + "," + fb.getPaddingTop());
                                        }
                                    });
                                }
                                return null;
                            }
                            if ("ib_next_song".equals(name)) {
                                MediaIconDrawable d =
                                        new MediaIconDrawable(MediaIconDrawable.NEXT, pickTint(ib));
                                d.setDensity(ib.getResources().getDisplayMetrics().density);
                                chain.proceed(new Object[]{d});
                                return null;
                            }
                            if ("ib_play_pause".equals(name)) {
                                boolean playing = isPlaying(ib);
                                MediaIconDrawable d = new MediaIconDrawable(
                                        playing ? MediaIconDrawable.PAUSE : MediaIconDrawable.PLAY,
                                        pickTint(ib));
                                d.setDensity(ib.getResources().getDisplayMetrics().density);
                                chain.proceed(new Object[]{d});
                                return null;
                            }
                        }
                    } catch (Throwable t) {
                        log.log(Log.ERROR, TAG, "media icon replace failed: " + t);
                    }
                    return chain.proceed();
                }
            });
            log.log(Log.INFO, TAG, "hooked ImageView.setImageDrawable (media card)");

            // vivo 在 setImageDrawable 之后还会用 setImageResource 覆盖一次，
            // 必须把这个入口也拦掉，否则图标会被还原。
            hookSetImageResource(api, log);

            hookPlayState(api, log);

        } catch (Throwable t) {
            log.log(Log.WARN, TAG, "media card hook skip: " + t);
        }
    }

    /** 拦截 setImageResource（vivo 用它覆盖图标） */
    private static void hookSetImageResource(XposedInterface api, LogSink log) {
        try {
            Method m = android.widget.ImageView.class.getDeclaredMethod(
                    "setImageResource", int.class);
            api.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof ImageButton) {
                            ImageButton ib = (ImageButton) self;
                            String name = idName(ib);
                            if ("ib_prev_song".equals(name)) {
                                log.log(Log.INFO, TAG, "prev blocked setImageResource");
                                MediaIconDrawable d = new MediaIconDrawable(
                                        MediaIconDrawable.PREV, pickTint(ib));
                                d.setDensity(ib.getResources().getDisplayMetrics().density);
                                chain.proceed(new Object[]{0});
                                ib.setImageDrawable(d);
                                return null;
                            }
                            if ("ib_next_song".equals(name)) {
                                MediaIconDrawable d = new MediaIconDrawable(
                                        MediaIconDrawable.NEXT, pickTint(ib));
                                d.setDensity(ib.getResources().getDisplayMetrics().density);
                                chain.proceed(new Object[]{0});
                                ib.setImageDrawable(d);
                                return null;
                            }
                            if ("ib_play_pause".equals(name)) {
                                MediaIconDrawable d = new MediaIconDrawable(
                                        isPlaying(ib) ? MediaIconDrawable.PAUSE
                                                : MediaIconDrawable.PLAY, pickTint(ib));
                                d.setDensity(ib.getResources().getDisplayMetrics().density);
                                chain.proceed(new Object[]{0});
                                ib.setImageDrawable(d);
                                return null;
                            }
                        }
                    } catch (Throwable t) {
                        log.log(Log.ERROR, TAG, "block setImageResource failed: " + t);
                    }
                    return chain.proceed();
                }
            });
            log.log(Log.INFO, TAG, "hooked ImageView.setImageResource (media card)");
        } catch (Throwable t) {
            log.log(Log.WARN, TAG, "setImageResource hook skip: " + t);
        }
    }

    private static boolean isPlaying(ImageButton ib) {
        Boolean v = PLAYING.get(ib);
        return v != null && v;
    }

    private static void hookPlayState(XposedInterface api, LogSink log) {
        try {
            Method m = View.class.getDeclaredMethod("performClick");
            api.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    if (self instanceof ImageButton) {
                        ImageButton ib = (ImageButton) self;
                        if ("ib_play_pause".equals(idName(ib))) {
                            final boolean now = !isPlaying(ib);
                            PLAYING.put(ib, now);
                            ib.post(new Runnable() {
                                @Override
                                public void run() {
                                    ib.setImageDrawable(new MediaIconDrawable(
                                            now ? MediaIconDrawable.PAUSE
                                                    : MediaIconDrawable.PLAY,
                                            pickTint(ib)));
                                }
                            });
                            log.log(Log.INFO, TAG, "play state -> " + now);
                        }
                    }
                    return chain.proceed();
                }
            });
            log.log(Log.INFO, TAG, "hooked performClick (media play state)");
        } catch (Throwable t) {
            log.log(Log.WARN, TAG, "play state hook skip: " + t);
        }
    }

    private static int pickTint(android.widget.ImageView iv) {
        try {
            android.content.res.ColorStateList tint = iv.getImageTintList();
            if (tint != null) {
                int c = tint.getDefaultColor();
                if (c != 0) return c;
            }
        } catch (Throwable ignored) {
        }
        return android.graphics.Color.WHITE;
    }

    interface LogSink {
        void log(int priority, String tag, String msg);
    }
}
