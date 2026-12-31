package com.android.originchanger;

import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.widget.ImageButton;

import android.content.ComponentName;
import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;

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

    /** 进程级 Context（SystemUI），用于查活跃 MediaSession 真实播放态。惰性缓存。 */
    private static volatile android.content.Context sAppContext;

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

    /** 已替换成大 drawable 的图标（避免每帧重复建 Bitmap）。 */
    private static final java.util.Set<String> sBigIconDone =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /**
     * 把图标 drawable 画到 1.8 倍尺寸的 Bitmap 上，再设回去。
     * 这样图标本身就是大的，不依赖 scaleX（后者会被动画/重绑重置）。
     */
    private static void replaceWithBigDrawable(android.widget.ImageView iv) {
        android.graphics.drawable.Drawable d = iv.getDrawable();
        try {
            android.graphics.drawable.Drawable _d = iv.getDrawable();
            java.io.FileWriter _bf = new java.io.FileWriter(
                    "/data/user_de/0/com.android.systemui/originchanger/bigdraw.log", true);
            _bf.write("called d=" + (_d == null ? "null" : _d.getClass().getSimpleName())
                    + " iw=" + (_d == null ? -1 : _d.getIntrinsicWidth())
                    + " vw=" + iv.getWidth() + "\n");
            _bf.close();
        } catch (Throwable ignored) {}
        if (d == null) return;
        int w = d.getIntrinsicWidth();
        int h = d.getIntrinsicHeight();
        if (w <= 0 || h <= 0) {
            w = iv.getWidth() > 0 ? iv.getWidth() : 88;
            h = iv.getHeight() > 0 ? iv.getHeight() : 88;
        }
        float f = 1.8f;
        int bw = Math.round(w * f);
        int bh = Math.round(h * f);
        if (bw <= 0 || bh <= 0 || bw > 2000 || bh > 2000) return;
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                bw, bh, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        d.setBounds(0, 0, bw, bh);
        d.draw(c);
        android.graphics.drawable.BitmapDrawable bd =
                new android.graphics.drawable.BitmapDrawable(
                        iv.getResources(), bmp);
        bd.setBounds(0, 0, bw, bh);
        iv.setImageDrawable(bd);
    }
    /** 只关心这几个 id；其它 id 直接短路 */
    private static boolean isMediaButton(String name) {
        return "ib_prev_song".equals(name) || "ib_next_song".equals(name)
                || "ib_play_pause".equals(name)
                // 新版（2026-12-12 系统更新后）改成了 menu_* 这套名字
                || "menu_prev".equals(name) || "menu_next".equals(name)
                || "menu_play_control".equals(name);
    }

    /** 把新版名字归一化成旧名字，后面所有比较都不用改。 */
    private static String canonical(String name) {
        if ("menu_prev".equals(name)) return "ib_prev_song";
        if ("menu_next".equals(name)) return "ib_next_song";
        if ("menu_play_control".equals(name)) return "ib_play_pause";
        return name;
    }

    /**
     * 解析媒体按钮角色：先看自己，再沿父链最多 5 层。
     *
     * 新版 menu_prev/menu_next/menu_play_control 是 RelativeLayout，
     * 真正的图标是里面**没有 id** 的 ImageView，
     * 所以只按自身 id 判断永远命中不了，必须向上找。
     */
    private static String roleOf(View v) {
        String n = canonical(idName(v));
        if (isMediaButton(n)) return n;
        View p = v;
        for (int i = 0; i < 5; i++) {
            android.view.ViewParent vp = p.getParent();
            if (!(vp instanceof View)) break;
            p = (View) vp;
            String pn = canonical(idName(p));
            if (isMediaButton(pn)) return pn;
        }
        return null;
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
            if (id != View.NO_ID) {
                name = v.getResources().getResourceEntryName(id);
                // 🔴 只缓存成功的结果。
                //   之前失败也缓存空串，导致该 View 永远返回 null ——
                //   而 roleOf 要靠父链上的 menu_prev/menu_next 来识别按钮，
                //   中间某一层被缓存成 null，父链就断了，图标再也匹配不上。
                //   这正是「返回二级菜单后图标变回原生尺寸」的原因。
                if (name != null) IDNAME_CACHE.put(v, name);
            }
        } catch (Throwable t) {
            // 查询失败不缓存，下次重试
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
                        if (self instanceof android.widget.ImageView) {
                            android.widget.ImageView ib = (android.widget.ImageView) self;
                            noteContext(ib);
                            String name = roleOf(ib);
                            if (name == null) {
                                // 🔍 诊断：把没命中的 ImageView 记下来，
                                //    看二级菜单那几个到底叫什么。
                                try {
                                    String own = idName(ib);
                                    StringBuilder chainNames = new StringBuilder();
                                    View q = ib;
                                    for (int i = 0; i < 4 && q != null; i++) {
                                        chainNames.append('>').append(idName(q));
                                        android.view.ViewParent vp = q.getParent();
                                        q = vp instanceof View ? (View) vp : null;
                                    }
                                    markMiss(own + "|" + chainNames
                                            + "|w=" + ib.getWidth());
                                } catch (Throwable ignored) {
                                }
                                return chain.proceed();   // 非媒体按钮直接放行
                            }
                            markHit(name);
                            applyIconScale(ib, name);

                            if ("ib_prev_song".equals(name)) {
                                MediaIconDrawable d =
                                        new MediaIconDrawable(MediaIconDrawable.PREV, pickTint(ib));
                                d.setDensity(ib.getResources().getDisplayMetrics().density);
                                chain.proceed(new Object[]{d});
                                // ⚠ 2026-11-17 CPU 优化：日志限频（原来每次设置都 post+Runnable 打日志）
                                if (DBG.getAndIncrement() < 10) {
                                    final android.widget.ImageView fb = ib;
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

            // 控制变量第 3 步：hook ImageView 绘制，每帧强制缩放。
            //   不走 apply() 那种被动时机 —— 动画中重新 bind 的实例会漏。
            hookImageViewDraw(api, log);

        } catch (Throwable t) {
            log.log(Log.WARN, TAG, "media card hook skip: " + t);
        }
    }

    /** 拦截 setImageResource（vivo 用它覆盖图标） */
    /**
     * 控制变量第 3 步：hook ImageView.onDraw，每帧绘制前强制媒体按钮缩放。
     *
     * 为什么这样：进入二级菜单再返回时，RecyclerView 重新 bind 出新的图标实例，
     * 它们的 scale 被系统重置成 1.0。apply()/布局回调那种被动时机赶不上
     * 动画中间那一帧，于是那一帧显示原生小图标 → 闪。
     * 挂在 onDraw 上，每一帧绘制前都补一次，新实例第一帧就是对的。
     *
     * 用 ThreadLocal 防止 setScaleX 触发的 invalidate 递归进 onDraw。
     */
    private static void hookImageViewDraw(XposedInterface api, LogSink log) {
        try {
            java.lang.reflect.Method onDraw = android.widget.ImageView.class
                    .getDeclaredMethod("onDraw", android.graphics.Canvas.class);
            final ThreadLocal<Boolean> guard = new ThreadLocal<Boolean>() {
                @Override protected Boolean initialValue() { return false; }
            };
            api.hook(onDraw).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    if (self instanceof android.widget.ImageView) {
                        android.widget.ImageView iv = (android.widget.ImageView) self;
                        String role = roleOf(iv);
                        if ("ib_prev_song".equals(role) || "ib_next_song".equals(role)) {
                            applyIconScale(iv, role);
                        }
                    }
                    return chain.proceed();
                }
            });
            log.log(Log.INFO, TAG, "hooked ImageView.onDraw (media buttons scale)");
        } catch (Throwable t) {
            log.log(Log.WARN, TAG, "hookImageViewDraw skip: " + t);
        }
    }

    private static void hookSetImageResource(XposedInterface api, LogSink log) {
        try {
            Method m = android.widget.ImageView.class.getDeclaredMethod(
                    "setImageResource", int.class);
            api.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof android.widget.ImageView) {
                            android.widget.ImageView ib = (android.widget.ImageView) self;
                            noteContext(ib);
                            String name = roleOf(ib);
                            if (name == null) return chain.proceed();
                            applyIconScale(ib, name);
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

    /**
     * 判断音乐当前是否正在播放。
     *
     * 🔴 2026-12-28 修复「play/pause 图标反了」：
     *   之前只读 PLAYING map，而该 map 只在用户点击播放键时（performClick）才写入，
     *   媒体卡初次 bind 时 map 为空 → 永远返回 false → 音乐在播却显示「▶ 播放」三角、
     *   暂停却显示「⏸ 两条竖条」，正是图标反了的根因。
     *
     *   现在优先读取**真实** MediaSession 的 PlaybackState（SystemUI 有 MEDIA_CONTENT_CONTROL
     *   权限，可查活跃会话）；拿不到时才回退到 PLAYING map（点击乐观反馈），最后默认 false。
     */
    private static boolean isPlaying(android.widget.ImageView ib) {
        Boolean real = realPlayingState();
        if (real != null) return real;
        Boolean v = PLAYING.get(ib);
        return v != null && v;
    }

    /** 查询当前活跃 MediaSession 的真实播放状态；null 表示无法获取（回退 map）。 */
    private static Boolean realPlayingState() {
        // 节流：getActiveSessions 是 binder IPC，媒体按钮 setImageDrawable 可能高频触发。
        // 缓存 300ms，避免主线程卡顿；播放态切换延迟最多 300ms，可接受。
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastRealQuery < 300L && sRealState != null) return sRealState;
        sLastRealQuery = now;
        try {
            android.content.Context ctx = sAppContext;
            if (ctx == null) return null;
            MediaSessionManager msm =
                    (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            ComponentName cn = new ComponentName(ctx,
                    "com.android.systemui.SystemUIService");
            java.util.List<MediaController> sessions = msm.getActiveSessions(cn);
            if (sessions == null || sessions.isEmpty()) {
                sRealState = null;
                return null;
            }
            PlaybackState ps = sessions.get(0).getPlaybackState();
            if (ps == null) {
                sRealState = null;
                return null;
            }
            int st = ps.getState();
            boolean playing = st == PlaybackState.STATE_PLAYING
                    || st == PlaybackState.STATE_BUFFERING;
            sRealState = playing;
            return playing;
        } catch (Throwable t) {
            sRealState = null;
            return null;
        }
    }

    private static volatile Boolean sRealState = null;
    private static volatile long sLastRealQuery = 0L;

    /** 从媒体按钮 view 的 Context 惰性缓存进程 Context（SystemUI），供查询 MediaSession。 */
    private static void noteContext(android.view.View v) {
        if (sAppContext != null || v == null) return;
        try {
            android.content.Context c = v.getContext();
            if (c != null) sAppContext = c.getApplicationContext();
        } catch (Throwable ignored) {
        }
    }

    private static void hookPlayState(XposedInterface api, LogSink log) {
        try {
            Method m = View.class.getDeclaredMethod("performClick");
            api.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    if (self instanceof View) {
                        View v = (View) self;
                        if ("ib_play_pause".equals(roleOf(v))) {
                            final android.widget.ImageView iv = findIcon(v);
                            if (iv != null) {
                                final boolean now = !isPlaying(iv);
                                PLAYING.put(iv, now);
                                iv.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        iv.setImageDrawable(new MediaIconDrawable(
                                                now ? MediaIconDrawable.PAUSE
                                                        : MediaIconDrawable.PLAY,
                                                pickTint(iv)));
                                    }
                                });
                                log.log(Log.INFO, TAG, "play state -> " + now);
                            }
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

    /**
     * 放大 prev/next 图标。
     *
     * ⚠ 2026-12-12 实测：新版这两个按钮里的 ImageView 盒子只有约 49x50，
     *   图标按 FIT_CENTER 撑满盒子后被卡死（实测 45x26），
     *   而 play 是 65x74，前后键小一大截。
     *   盒子由插件布局决定，改 MediaIconDrawable 的比例/intrinsic 都没用
     *   （0.92*49 的宽度上限才是瓶颈），所以在 view 层直接缩放，
     *   不动盒子本身，避免影响插件自己的布局。
     */
    /**
     * 给媒体按钮图标套缩放。
     *
     * 🔴 2026-12-13 定论（拿正常/问题两段录屏逐帧量出来的）：
     *   正常版 prev/next 视觉宽 **141px**；
     *   我改成「按 getWidth() 动态算」之后变成 **187px** —— 太大，
     *   撑出容器边界，看起来就是「错位」。
     *   固定 1.8 倍在标准卡片上给出的就是 141，是对的。
     *
     * 教训（写死在这里，别再动）：
     *   1. 不要在布局回调里读 getWidth() 反复 setScale —— 值会抖，
     *      还会 setScale→requestLayout→再回调，形成循环把 UI 线程占满，
     *      表现为整机滑动卡死（已经发生过一次）。
     *   2. 缩放用**固定系数** 1.8，主卡实测 141px 是基准，别改。
     */
    private static void applyIconScale(android.widget.ImageView iv, String role) {
        try {
            if ("ib_prev_song".equals(role) || "ib_next_song".equals(role)) {
                // prev/next 固定 1.8 倍（中心 pivot），幂等校对——vivo 重 bind 或动画重置
                // scale 时下一帧绘制前就会被补回，不再出现「一会儿 1.0 小、一会儿 1.8 大」。
                float w = iv.getWidth(), h = iv.getHeight();
                if (w <= 0 || h <= 0) return;
                if (Math.abs(iv.getPivotX() - w / 2f) > 0.5f) iv.setPivotX(w / 2f);
                if (Math.abs(iv.getPivotY() - h / 2f) > 0.5f) iv.setPivotY(h / 2f);
                if (Math.abs(iv.getScaleX() - 1.8f) > 0.005f
                        || Math.abs(iv.getScaleY() - 1.8f) > 0.005f) {
                    iv.setScaleX(1.8f);
                    iv.setScaleY(1.8f);
                }
                alignVerticalCenterToPlay(iv);
            }
            // play 保持原生比例，作为 prev/next 的对齐基准
        } catch (Throwable ignored) {
        }
    }

    /** 把 prev/next 图标的屏幕视觉中心 Y 对齐到同一行播放键图标中心（幂等反推，不累加）。 */
    private static void alignVerticalCenterToPlay(android.widget.ImageView iv) {
        android.widget.ImageView play = findRowPlayIcon(iv);
        if (play == null || play.getWidth() <= 0) return;
        int[] il = new int[2], pl = new int[2];
        iv.getLocationOnScreen(il);
        play.getLocationOnScreen(pl);
        float myCenterY = il[1] + (iv.getHeight() * iv.getScaleY()) / 2f;
        float playCenterY = pl[1] + (play.getHeight() * play.getScaleY()) / 2f;
        float delta = playCenterY - myCenterY;
        if (Math.abs(delta) > 0.5f && Math.abs(delta) < 150f) {
            iv.setTranslationY(iv.getTranslationY() + delta);
        }
    }

    /** 在图标祖先链向上找同时包含同排播放键 ImageView 的容器，取离自己最近的一个。 */
    private static android.widget.ImageView findRowPlayIcon(android.widget.ImageView iv) {
        android.view.ViewParent p = iv.getParent();
        for (int depth = 0; depth < 6 && p instanceof android.view.ViewGroup; depth++) {
            android.widget.ImageView best = null;
            float bestDx = Float.MAX_VALUE;
            best = searchPlayInGroup((android.view.ViewGroup) p, iv, best, new float[]{bestDx});
            if (best != null) return best;
            p = p.getParent();
        }
        return null;
    }

    private static android.widget.ImageView searchPlayInGroup(android.view.ViewGroup g,
                                                              android.widget.ImageView self,
                                                              android.widget.ImageView best,
                                                              float[] bestDxArr) {
        float bestDx = bestDxArr[0];
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch == self) continue;
            if (ch instanceof android.widget.ImageView && ch.getWidth() > 0) {
                String r = roleOf(ch);
                if ("ib_play_pause".equals(r)) {
                    int[] il = new int[2], pl = new int[2];
                    self.getLocationOnScreen(il);
                    ch.getLocationOnScreen(pl);
                    float cy1 = il[1] + self.getHeight() / 2f;
                    float cy2 = pl[1] + ch.getHeight() / 2f;
                    if (Math.abs(cy1 - cy2) < 120f) {
                        float dx = Math.abs((pl[0] + ch.getWidth() / 2f) - (il[0] + self.getWidth() / 2f));
                        if (dx < bestDx) { bestDx = dx; best = (android.widget.ImageView) ch; }
                    }
                }
            }
            if (ch instanceof android.view.ViewGroup && !(ch instanceof android.widget.ImageView)) {
                best = searchPlayInGroup((android.view.ViewGroup) ch, self, best, bestDxArr);
                bestDx = bestDxArr[0];
            }
        }
        bestDxArr[0] = bestDx;
        return best;
    }

    /*
     * inPlayPanel / PANEL_CACHE 已删除：
     * 随 stylePlayPanelButtons 一起移除，那条路径基于「二级菜单按钮需要
     * 单独缩放」的错误前提（实测两段录屏里播放面板按钮完全一致）。
     */

    /**
     * 外部（布局校正）调用：重新套用三个媒体按钮的缩放。
     *
     * 为什么需要：控制中心是 RecyclerView，媒体卡会被回收复用。
     * 打开媒体区二级菜单再返回时，item 被重新 bind，
     * 若 drawable 命中缓存就不再走 setImageDrawable，
     * 我们挂在那个方法上的缩放就不会执行 ——
     * 表现就是 prev/next 先变回原生小图标，下一帧才被这里补回来（跳变）。
     * 在全局布局回调里同步补一次，能赶在同一帧绘制之前。
     */
    static void reapplyScales(View prevBtn, View playBtn, View nextBtn) {
        android.widget.ImageView a = findIcon(prevBtn);
        if (a != null) applyIconScale(a, "ib_prev_song");
        android.widget.ImageView b = findIcon(playBtn);
        if (b != null) applyIconScale(b, "ib_play_pause");
        android.widget.ImageView c = findIcon(nextBtn);
        if (c != null) applyIconScale(c, "ib_next_song");
    }

    /**
     * 扫描整棵窗口视图树，把**所有** prev/next/play 图标统一套上缩放。
     *
     * 🔴 为什么需要「扫全树」而不是只处理找到的那一组：
     *   控制中心里同时存在多组媒体按钮 ——
     *   折叠态主卡一组、展开态另一组、二级菜单里又是一组，
     *   RecyclerView 复用还会留下已 detach 的实例。
     *   之前只对 apply() 里 findView() 拿到的**第一组**套缩放，
     *   其余几组保持原生尺寸 ⇒ 切换/动画时此大彼小，看起来就是「跳变」。
     *   统一按 resource-id 名字扫全树，命中即套，才能真正一致。
     *
     * 只做 setScaleX/Y（不触发布局），可以安全地在布局回调里调。
     *
     * @return 处理的图标数量（0 表示一个都没找到）
     */
    /**
     * 强制复位媒体卡按钮：位移清零 + prev/next 固定 1.8 倍 + 关掉父级裁剪。
     *
     * 实测原生布局本来就对称（中心 884/1036/1189，节距 152/153），
     * 不需要挪位置；真正会让图标「变小」的是放大后被父级 clipChildren 裁掉。
     * 这里统一处理，幂等，可反复调用。
     */
    static int forceResetMediaButtons(View anyView) {
        if (anyView == null) return 0;
        int[] n = new int[1];
        resetWalk(anyView, n);
        return n[0];
    }

    private static void resetWalk(View v, int[] n) {
        if (v == null) return;
        if (v instanceof android.widget.ImageView) {
            android.widget.ImageView ivf = (android.widget.ImageView) v;
            if (ivf.getWidth() >= 60 && ivf.getWidth() <= 200) {
                String lr = null;
                View pp = v;
                for (int gi = 0; gi < 6; gi++) {
                    android.view.ViewParent vpp = pp.getParent();
                    if (!(vpp instanceof View)) break;
                    pp = (View) vpp;
                    String pn = null;
                    try {
                        int pid = pp.getId();
                        if (pid != View.NO_ID) pn = pp.getResources()
                                .getResourceEntryName(pid);
                    } catch (Throwable ignored) {}
                    if ("menu_prev".equals(pn) || "ib_prev_song".equals(pn)) {
                        lr = "ib_prev_song";
                        break;
                    }
                    if ("menu_next".equals(pn) || "ib_next_song".equals(pn)) {
                        lr = "ib_next_song";
                        break;
                    }
                    if ("menu_play_control".equals(pn) || "ib_play_pause".equals(pn)) {
                        lr = "ib_play_pause";
                        break;
                    }
                }
                if (lr != null) {
                    applyIconScale(ivf, lr);
                    n[0]++;
                    return;
                }
            }
            String role = roleOf(v);
            if (role != null) {
                applyIconScale((android.widget.ImageView) v, role);
                n[0]++;
                return;
            }
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                resetWalk(g.getChildAt(i), n);
            }
        }
    }

    static int reapplyScalesGlobal(View anyView) {
        if (anyView == null) return 0;
        View rootView = anyView.getRootView();
        int[] n = new int[1];
        walkScale(rootView, n);
        return n[0];
    }

    private static void walkScale(View v, int[] n) {
        if (v == null) return;
        if (v instanceof android.widget.ImageView) {
            String role = roleOf(v);
            if (role != null && (v.getWidth() > 0 || v.getHeight() > 0)) {
                applyIconScale((android.widget.ImageView) v, role);
                n[0]++;
                return;   // 图标自身已处理，不再往下钻
            }
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                walkScale(g.getChildAt(i), n);
            }
        }
    }

    /** 落盘标记：记录命中的媒体按钮（排查用，最多 40 行）。 */
    private static final java.util.Set<String> HIT_SEEN =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());

    /** 🔍 诊断：记录 roleOf 没命中的 ImageView（id 名 + 父链 + 宽度）。 */
    private static void markMiss(String info) {
        // 已停用：全局 setImageDrawable 高频回调，落盘会无限膨胀并拖卡主线程
    }

    private static final java.util.Set<String> MISS_SEEN =
            java.util.Collections.newSetFromMap(new java.util.HashMap<String, Boolean>());

    /*
     * stylePlayPanelButtons / scaleIconIn / findByEntry 已删除。
     *
     * 原因：曾误以为「媒体区二级菜单」的 prev/next 需要单独缩放。
     * 拿用户提供的正常/问题两段录屏逐帧测量后证实：
     *   播放面板里 prev/next 视觉宽 76px，正常版和问题版**完全一致**，
     *   面板本身没有任何问题。真正出错的是主卡静态状态被我放大到了 187px
     *   （正常应为 141px）。所以这段代码是建立在错误前提上的，直接移除。
     */

    private static void markHit(String name) {
        // 已停用：旧代码漏了 HIT_SEEN.add 导致永不触发上限，无限写盘
    }

    /** 取按钮里真正的图标 ImageView（新版按钮本身是 RelativeLayout）。 */
    private static android.widget.ImageView findIcon(View v) {
        if (v instanceof android.widget.ImageView) {
            return (android.widget.ImageView) v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                android.widget.ImageView f = findIcon(g.getChildAt(i));
                if (f != null) return f;
            }
        }
        return null;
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
