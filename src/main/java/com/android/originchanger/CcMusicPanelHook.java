package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.Properties;

import io.github.libxposed.api.XposedInterface;

/**
 * 媒体区二级页面（MusicCard 大卡片，进程 com.vivo.musicwidgetmix）：
 * 位置 / 尺寸 / 圆角 可配置。
 *
 * 实测（jadx 反编译 com.vivo.musicwidgetmix 17.0.13.2）：
 *   MusicPlayPanelContainer.initViews()  inflate music_card_container_music_play
 *        → music_container（RelativeLayout，LP 带 addRule(14) 水平居中 + addRule(12) 贴底）
 *   n8.u0.n1() 里 setMargins(0,0,0, steep_music_panel_margin_bottom=40dp)
 *   setRoundCorner(v) → utils.g3.T0(32dp*4.0, 4, v)
 *        → l.f14796h = {0.33, 1.0, 1.4, 1.96}，systemFilletLevel=2 → 32dp*1.4 = 44.8dp(179px)
 *        → com.originui.core.utils.b.C(view, radius) 设 outline+clipToOutline
 *   玻璃材质圆角：l.i(32dp, 4) → 同一个 1.4 倍率 → k6.G(radius)
 *
 * 参数从 /data/user_de/0/com.vivo.musicwidgetmix/cache/mw_geom.txt 读（key=value）：
 *   w_dp=   面板宽（原 288）
 *   h_dp=   面板高（原 525）
 *   bottom_dp= 底距（原 40）
 *   r_dp=   圆角（原 44.8 = 32*1.4）
 * 文件不存在 → 什么都不改。
 */
final class CcMusicPanelHook {

    private static final String PKG = "com.vivo.musicwidgetmix";
    private static final String CFG =
            "/data/user_de/0/com.vivo.musicwidgetmix/cache/mw_geom.txt";
    private static final String LOG =
            "/data/user_de/0/com.vivo.musicwidgetmix/cache/mw_panel_log.txt";

    private static final String CLS_G3 = "com.vivo.musicwidgetmix.utils.g3";
    private static final String CLS_L = "com.vivo.musicwidgetmix.utils.l";
    private static final String CLS_BC = "com.originui.core.utils.b";

    private static volatile int containerId = -1;
    private static int logCount = 0;
    private static volatile IosSeekOverlay sSeekOverlay = null;
    private static volatile IosVolumeBar sVolumeBar = null;
    private static volatile View sSeekWidget = null;   // play_time_seekbar 本体
    private static volatile boolean sSeekTouching = false;
    private static volatile float sSeekTouchOffset = 0f;
    private static boolean sVolReceiver = false;
    private static boolean sBarsLayoutListener = false;
    private static boolean sInSetupBars = false;

    private CcMusicPanelHook() {}

    static void install(XposedInterface xposed, ClassLoader cl) {
        sXposed = xposed;
        try {
            // 1) 尺寸 / 位置：hook View.setLayoutParams，只拦 music_container
            Method slp = View.class.getDeclaredMethod("setLayoutParams",
                    ViewGroup.LayoutParams.class);
            xposed.hook(slp).intercept(chain -> {
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof View) {
                        View v = (View) self;
                        if (isContainer(v)) {
                            Object[] args = chain.getArgs().toArray();
                            Object lp = args.length > 0 ? args[0] : null;
                            if (lp instanceof ViewGroup.MarginLayoutParams) {
                                if (applyGeom(v, (ViewGroup.MarginLayoutParams) lp)) {
                                    return chain.proceed(args);
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    log("slp err " + t);
                }
                return chain.proceed();
            });
            log("installed setLayoutParams hook");

            // 2) 圆角：com.originui.core.utils.b.C(View, float) —— outline + clipToOutline
            try {
                Class<?> bc = Class.forName(CLS_BC, false, cl);
                Method c = bc.getDeclaredMethod("C", View.class, float.class);
                c.setAccessible(true);
                xposed.hook(c).intercept(chain -> {
                    try {
                        Object[] args = chain.getArgs().toArray();
                        View v = (View) args[0];
                        if (v != null && isContainer(v)) {
                            float want = cfgRadiusPx(v);
                            float r = ((Number) args[1]).floatValue();
                            if (want > 0f && Math.abs(r - want) > 0.5f) {
                                args[1] = Float.valueOf(want);
                                log("b.C " + r + " -> " + want);
                                return chain.proceed(args);
                            }
                        }
                    } catch (Throwable t) {
                        log("b.C err " + t);
                    }
                    return chain.proceed();
                });
                log("installed b.C hook");
            } catch (Throwable t) {
                log("b.C install FAIL " + t);
            }

            // 3) 玻璃材质圆角：utils.l.i(int basePx, int level) —— base=32dp(128px), level=4
            try {
                Class<?> lc = Class.forName(CLS_L, false, cl);
                Method i = lc.getDeclaredMethod("i", int.class, int.class);
                i.setAccessible(true);
                xposed.hook(i).intercept(chain -> {
                    try {
                        Object[] args = chain.getArgs().toArray();
                        int base = ((Number) args[0]).intValue();
                        int lvl = ((Number) args[1]).intValue();
                        float want = cfgRadiusPxRaw();
                        if (want > 0f && lvl == 4 && base == 128) {
                            log("l.i " + base + "/" + lvl + " -> " + want);
                            return Float.valueOf(want);
                        }
                    } catch (Throwable t) {
                        log("l.i err " + t);
                    }
                    return chain.proceed();
                });
                log("installed l.i hook");
            } catch (Throwable t) {
                log("l.i install FAIL " + t);
            }

            // 4) g3.T0(int basePx, int type, View) —— 改传给 outline 的 base
            try {
                Class<?> g3 = Class.forName(CLS_G3, false, cl);
                Method t0 = g3.getDeclaredMethod("T0", int.class, int.class, View.class);
                t0.setAccessible(true);
                xposed.hook(t0).intercept(chain -> {
                    try {
                        Object[] args = chain.getArgs().toArray();
                        View v = (View) args[2];
                        int base = ((Number) args[0]).intValue();
                        int type = ((Number) args[1]).intValue();
                        float want = cfgRadiusPxRaw();
                        if (v != null && isContainer(v) && want > 0f
                                && type == 4 && base == 128) {
                            int newBase = Math.round(want / 1.4f);
                            args[0] = Integer.valueOf(newBase);
                            log("g3.T0 base " + base + " -> " + newBase);
                            return chain.proceed(args);
                        }
                    } catch (Throwable t) {
                        log("g3.T0 err " + t);
                    }
                    return chain.proceed();
                });
                log("installed g3.T0 hook");
            } catch (Throwable t) {
                log("g3.T0 install FAIL " + t);
            }

            // 5) 进场/退场远程动画的圆角终点：utils.l.P(int basePx, int type, int sysLevel)
            //    remoteani/b.h() 里 l.P(32dp, 4, level) 算出动画 endRadius（原厂 179.2px），
            //    而真实面板是 152px → 动画结束时跳一下。把它也压到目标值。
            try {
                Class<?> lc = Class.forName(CLS_L, false, cl);
                Method pm = lc.getDeclaredMethod("P", int.class, int.class, int.class);
                pm.setAccessible(true);
                xposed.hook(pm).intercept(chain -> {
                    try {
                        Object[] args = chain.getArgs().toArray();
                        int base = ((Number) args[0]).intValue();
                        int type = ((Number) args[1]).intValue();
                        int lv = ((Number) args[2]).intValue();
                        float want = cfgRadiusPxRaw();
                        if (want > 0f && type == 4 && base == 128) {
                            log("l.P " + base + "/" + type + "/" + lv + " -> " + want);
                            return Float.valueOf(want);
                        }
                    } catch (Throwable t) {
                        log("l.P err " + t);
                    }
                    return chain.proceed();
                });
                log("installed l.P hook");
            } catch (Throwable t) {
                log("l.P install FAIL " + t);
            }

            // 6) 封面占位「音符」图标：把 defalut_cover_dark/light、default_cover_*_no_border
            //    这些资源取出来时设成 alpha=0（类型不变，避免调用方强转 NPE）。
            //    二级页面（MusicPlayPanel.setDefaultCover）与进场动画（RemoteClient.R）
            //    都从 Resources.getDrawable 取这几张图。
            try {
                Class<?> res = Class.forName("android.content.res.Resources", false, cl);
                hookNoteDrawable(xposed, res.getDeclaredMethod("getDrawable", int.class));
                hookNoteDrawable(xposed, res.getDeclaredMethod("getDrawable", int.class,
                        android.content.res.Resources.Theme.class));
                try {
                    hookNoteDrawable(xposed, res.getDeclaredMethod("getDrawableForDensity",
                            int.class, int.class, android.content.res.Resources.Theme.class));
                } catch (Throwable ignored) {
                }
                log("installed note-drawable hook");
            } catch (Throwable t) {
                log("note-drawable install FAIL " + t);
            }

            // 7) 二级页面 iOS 化排版：
            //    a. 顶部三按钮（iv_output / iv_loop_mode / iv_setting）隐藏
            //    b. 关闭二级大卡片封面取色：ImmersiveBigCardManager.calImageColors 之后把
            //       topTintColor/bottomTintColor/mTopBtnColor 归零
            //    c. mIvSongCover 改成 iOS 式圆角矩形（裁切圆角，可配尺寸）
            try {
                Class<?> mgr = Class.forName(
                        "com.vivo.musicwidgetmix.view.steep.cardview.albumblur.ImmersiveBigCardManager",
                        false, cl);
                Method cal = mgr.getDeclaredMethod("calImageColors", android.graphics.Bitmap.class);
                cal.setAccessible(true);
                java.lang.reflect.Field tf = mgr.getDeclaredField("topTintColor");
                java.lang.reflect.Field bf = mgr.getDeclaredField("bottomTintColor");
                java.lang.reflect.Field tb = mgr.getDeclaredField("mTopBtnColor");
                tf.setAccessible(true);
                bf.setAccessible(true);
                tb.setAccessible(true);
                xposed.hook(cal).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        tf.setInt(self, 0);
                        bf.setInt(self, 0);
                        tb.setInt(self, 0);
                        if (logCount < 300) { logCount++; log("calImageColors zeroed"); }
                    } catch (Throwable ignored) {
                    }
                    return r;
                });
                // 7d) 播放歌曲时原生会把专辑图做成"沉浸大卡"模糊背景（专辑取色）铺满二级页面 ->
                //     直接拦掉 buildImmersiveHomeBitmap / buildImmersiveOtherBitmap，不再生成专辑底图，
                //     二级页面保持我们的玻璃底 + 封面显示在设定的圆角框里。
                try {
                    Class<?> mgr2 = Class.forName(
                            "com.vivo.musicwidgetmix.view.steep.cardview.albumblur.ImmersiveBigCardManager",
                            false, cl);
                    String[] names = {"buildImmersiveHomeBitmap", "buildImmersiveOtherBitmap"};
                    for (String mn : names) {
                        try {
                            Method mm = mgr2.getDeclaredMethod(mn, android.graphics.Bitmap.class,
                                    String.class, java.util.function.Consumer.class);
                            mm.setAccessible(true);
                            final String nm = mn;
                            xposed.hook(mm).intercept(chain -> {
                                if (logCount < 300) { logCount++; log("album bg blocked " + nm); }
                                return null;
                            });
                            log("installed album-bg block " + mn);
                        } catch (Throwable t2) {
                            log("album-bg block skip " + mn + " " + t2);
                        }
                    }
                } catch (Throwable t) {
                    log("album-bg install FAIL " + t);
                }
                // 7e) 播放时原生会进入"沉浸大卡"模式（专辑图做成模糊底 + 封面缩到 79%）->
                //     把开关 utils.h1.e() 打回 false：走普通封面路径，封面铺满我们设定的框，页面不取专辑颜色。
                try {
                    Class<?> h1 = Class.forName("com.vivo.musicwidgetmix.utils.h1", false, cl);
                    Method he = h1.getDeclaredMethod("e");
                    he.setAccessible(true);
                    xposed.hook(he).intercept(chain -> {
                        if (logCount < 300) { logCount++; log("h1.e forced false (no immersive big card)"); }
                        return Boolean.FALSE;
                    });
                    log("installed immersive-switch hook");
                } catch (Throwable t) {
                    log("immersive-switch install FAIL " + t);
                }
                // 7f) 彻底禁用歌词：LrcHelper.showLrcView(...)（n8.s.i0）直接返回，歌词页永远不显示
                try {
                    Class<?> lrc = Class.forName("n8.s", false, cl);
                    for (Method m : lrc.getDeclaredMethods()) {
                        if ("i0".equals(m.getName()) && m.getParameterCount() == 3) {
                            m.setAccessible(true);
                            xposed.hook(m).intercept(chain -> {
                                if (logCount < 300) { logCount++; log("showLrcView blocked"); }
                                return null;
                            });
                            log("installed lrc block " + m);
                        }
                    }
                } catch (Throwable t) {
                    log("lrc block install FAIL " + t);
                }
                // 7g) 进度条进度变化 -> 刷新 iOS 覆盖层
                try {
                    Class<?> sbcls = Class.forName(
                            "com.originui.widget.vgearseekbar.VSeekbarBaseCompat", false, cl);
                    for (Method m : sbcls.getDeclaredMethods()) {
                        String mn = m.getName();
                        if (mn.equals("setProgress") || mn.equals("setMax")
                                || mn.equals("setProgressChangeImmediately")) {
                            m.setAccessible(true);
                            xposed.hook(m).intercept(chain -> {
                                Object r = chain.proceed();
                                IosSeekOverlay ov = sSeekOverlay;
                                if (ov != null) ov.invalidate();
                                return r;
                            });
                        }
                    }
                    log("installed seekbar invalidate hook");
                } catch (Throwable t) {
                    log("seekbar invalidate install FAIL " + t);
                }
                // 进度条触摸改成「相对位移」：点按不跳值、长按只变粗、左右滑从当前位置移动。
                // VProgressSeekbarCompat 的触摸落在子控件 VBaseSeekbar（ProgressBar 子类，
                // 未重写 onTouchEvent → 走 ProgressBar 的绝对定位）。做法：DOWN 时算出
                // 「当前进度对应的 x」，把整串事件平移过去，绝对定位就等价于相对位移，
                // 点按落在原位置 → 不跳值。
                try {
                    Method pte = null;
                    Class<?> pc = android.widget.ProgressBar.class;
                    while (pc != null && pte == null) {
                        for (Method mm : pc.getDeclaredMethods()) {
                            if (mm.getName().equals("onTouchEvent")
                                    && mm.getParameterTypes().length == 1
                                    && android.view.MotionEvent.class
                                    .isAssignableFrom(mm.getParameterTypes()[0])) {
                                pte = mm;
                                break;
                            }
                        }
                        pc = pc.getSuperclass();
                    }
                    if (pte == null) {
                        log("progressbar touch hook: no onTouchEvent found");
                    } else {
                    log("progressbar touch hook target=" + pte.getDeclaringClass().getName()
                            + " params=" + java.util.Arrays.toString(pte.getParameterTypes()));
                    xposed.hook(pte).intercept(chain -> {
                        Object self = chain.getThisObject();
                        Object a0 = chain.getArg(0);
                        if (self instanceof View && a0 instanceof android.view.MotionEvent
                                && isInSeekWidget((View) self)) {
                            android.view.MotionEvent ev = (android.view.MotionEvent) a0;
                            int act = ev.getActionMasked();
                            if (act == android.view.MotionEvent.ACTION_DOWN) {
                                sSeekTouchOffset = seekAnchorX((View) self) - ev.getX();
                                sSeekTouching = true;
                                IosSeekOverlay.setPressedState(true);
                            }
                            if (sSeekTouching) {
                                android.view.MotionEvent cp = android.view.MotionEvent.obtain(ev);
                                cp.offsetLocation(sSeekTouchOffset, 0f);
                                boolean r = (boolean) chain.proceed(new Object[]{cp});
                                cp.recycle();
                                if (act == android.view.MotionEvent.ACTION_UP
                                        || act == android.view.MotionEvent.ACTION_CANCEL) {
                                    sSeekTouching = false;
                                    IosSeekOverlay.setPressedState(false);
                                }
                                return r;
                            }
                        }
                        return chain.proceed();
                    });
                    log("installed progressbar touch-relative hook");
                    }
                } catch (Throwable t) {
                    log("progressbar touch hook FAIL " + t);
                }
                log("installed cover-tint hook");
            } catch (Throwable t) {
                log("cover-tint install FAIL " + t);
            }

            // c) mIvSongCover：圆角矩形 + 隐藏顶部三按钮
            try {
                // c0) 兜底：任何 View 设成 VISIBLE 时，若它是顶部三按钮之一则改成 GONE
                Method sv = View.class.getDeclaredMethod("setVisibility", int.class);
                xposed.hook(sv).intercept(chain -> {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof View) {
                            View v = (View) self;
                            int id = v.getId();
                            if (id > 0) {
                                String nm = v.getResources().getResourceEntryName(id);
                                if (isHideName(nm) || (isTopBtnName(nm)
                                        && (v.getTag() == null || !(v.getTag() instanceof String)))) {
                                    Object[] args = chain.getArgs().toArray();
                                    if (((Number) args[0]).intValue() != View.GONE) {
                                        if (logCount < 300) { logCount++; log("hide forced GONE " + nm); }
                                        return chain.proceed(new Object[]{View.GONE});
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                });
                log("installed topbtn-visibility hook");
            } catch (Throwable t) {
                log("topbtn-visibility install FAIL " + t);
            }

            // c00) 二级页面封面始终可见：mIvSongCover 被 setVisibility(8) 时改成 VISIBLE
            try {
                Method sv2 = View.class.getDeclaredMethod("setVisibility", int.class);
                xposed.hook(sv2).intercept(chain -> {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof android.widget.ImageView) {
                            android.widget.ImageView iv = (android.widget.ImageView) self;
                            int id = iv.getId();
                            if (id > 0) {
                                String nm = iv.getResources().getResourceEntryName(id);
                                if ("iv_song_cover".equals(nm)) {
                                    Object[] args = chain.getArgs().toArray();
                                    if (((Number) args[0]).intValue() != View.VISIBLE) {
                                        if (logCount < 200) { logCount++; log("cover visibility forced VISIBLE (was " + args[0] + ")"); }
                                        return chain.proceed(new Object[]{View.VISIBLE});
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                });
                log("installed cover-visibility hook");
            } catch (Throwable t) {
                log("cover-visibility install FAIL " + t);
            }

            // c01) mIvSongCover 被重新 setImageDrawable / setImageBitmap / setAlpha(0) 时也要兜住
            try {
                Method sid = android.widget.ImageView.class.getDeclaredMethod("setImageDrawable",
                        android.graphics.drawable.Drawable.class);
                xposed.hook(sid).intercept(chain -> {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof android.widget.ImageView) {
                            android.widget.ImageView iv = (android.widget.ImageView) self;
                            if (isCoverView(iv)) {
                                Object[] args = chain.getArgs().toArray();
                                android.graphics.drawable.Drawable d = (android.graphics.drawable.Drawable) args[0];
                                if (isOurCover(d)) return chain.proceed();   // 我们自己铺的，原样放行（防自我触发循环）
                                if (logCount < 200) { logCount++; log("cover setDrawable " + vid(iv) + " " + (d == null ? "null"
                                        : d.getClass().getName() + " a=" + d.getAlpha())); }
                                if (d != null && d.getAlpha() == 0) d.setAlpha(255);
                                // 原生默认封面（音符 LayerDrawable / 白色占位位图）→ 用 proceed(newArgs) 换成我们的材质。
                                // 注意：getArgs() 是 List，toArray() 是副本，改 args[0] 不生效，必须走 proceed(Object[])。
                                if (d == null || d instanceof android.graphics.drawable.LayerDrawable
                                        || isBlankWhite(d) || isMostlyWhite(d)) {
                                    android.graphics.drawable.Drawable ours = ourCoverDrawable(iv);
                                    if (logCount < 200) { logCount++; log("cover default -> material " + vid(iv) + " arg=" + (ours != null)); }
                                    if (ours != null) {
                                        if (iv.getBackground() != null) iv.setBackground(null);
                                        return chain.proceed(new Object[]{ours});
                                    }
                                    return chain.proceed(new Object[]{null});
                                }
                                if (!(d instanceof android.graphics.drawable.GradientDrawable)) {
                                    if (iv.getBackground() != null) iv.setBackground(null);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                });
                Method sbg = View.class.getDeclaredMethod("setBackground", android.graphics.drawable.Drawable.class);
                xposed.hook(sbg).intercept(chain -> {
                    try {
                        Object self = chain.getThisObject();
                        if (COVER_SET_DEPTH.get() > 0) return chain.proceed();
                        if (self instanceof android.widget.ImageView && isCoverView((android.widget.ImageView) self)) {
                            Object[] args = chain.getArgs().toArray();
                            android.graphics.drawable.Drawable d = (android.graphics.drawable.Drawable) args[0];
                            if (d == null || d instanceof android.graphics.drawable.LayerDrawable
                                                                || isBlankWhite(d) || isMostlyWhite(d)) {
                                                            // 不再直接替换 args[0]，改由 coverMaterialRunnable 在下一帧通过 setImageBitmap 设置默认封面
                                                            coverMaterialRunnable((android.widget.ImageView) self);
                                                            if (logCount < 200) { logCount++; log("cover bg -> default material (via runnable)"); }
                                                        }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                });
                Method sir = android.widget.ImageView.class.getDeclaredMethod("setImageResource", int.class);
                xposed.hook(sir).intercept(chain -> {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof android.widget.ImageView && isCoverView((android.widget.ImageView) self)) {
                            Object[] args = chain.getArgs().toArray();
                            Object r = chain.proceed();
                            if (logCount < 200) { logCount++; log("cover setImageResource " + args[0]); }
                            return r;
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                });
                Method sbr = View.class.getDeclaredMethod("setBackgroundResource", int.class);
                xposed.hook(sbr).intercept(chain -> {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof android.widget.ImageView && isCoverView((android.widget.ImageView) self)) {
                            Object[] args = chain.getArgs().toArray();
                            if (logCount < 200) { logCount++; log("cover setBgResource " + args[0]); }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                });
                Method sib = android.widget.ImageView.class.getDeclaredMethod("setImageBitmap",
                        android.graphics.Bitmap.class);
                xposed.hook(sib).intercept(chain -> {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof android.widget.ImageView) {
                            android.widget.ImageView iv = (android.widget.ImageView) self;
                            if (isCoverView(iv)) {
                                Object[] args = chain.getArgs().toArray();
                                if (args[0] == sCoverBmp) return chain.proceed();  // 我们自己设的，原样放行
                                if (args[0] == null || (args[0] instanceof android.graphics.Bitmap
                                        && isBlankWhiteBmp((android.graphics.Bitmap) args[0]))) {
                                    android.graphics.Bitmap ours = coverDefaultMaterial(iv);
                                    if (ours != null) {
                                        if (logCount < 200) { logCount++; log("cover bitmap blank -> replaced " + vid(iv)); }
                                        if (iv.getBackground() != null) iv.setBackground(null);
                                        return chain.proceed(new Object[]{ours});
                                    }
                                }
                                if (iv.getBackground() != null) iv.setBackground(null);
                                if (logCount < 200) { logCount++; log("cover bitmap real " + vid(iv)); }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                });
                Method sa = View.class.getDeclaredMethod("setAlpha", float.class);
                xposed.hook(sa).intercept(chain -> {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof android.widget.ImageView) {
                            android.widget.ImageView iv = (android.widget.ImageView) self;
                            int id = iv.getId();
                            if (id > 0 && "iv_song_cover".equals(
                                    iv.getResources().getResourceEntryName(id))) {
                                Object[] args = chain.getArgs().toArray();
                                float a = ((Number) args[0]).floatValue();
                                if (a < 1f) {
                                    if (logCount < 200) { logCount++; log("cover alpha forced 1 (was " + a + ")"); }
                                    return chain.proceed(new Object[]{1f});
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                });
                // c02) 封面的前景层：原生会塞白色前景把我们的封面盖成白板 -> 直接拦掉
                try {
                    Method sfg = View.class.getDeclaredMethod("setForeground",
                            android.graphics.drawable.Drawable.class);
                    xposed.hook(sfg).intercept(chain -> {
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof android.widget.ImageView
                                    && isCoverView((android.widget.ImageView) self)) {
                                Object[] args = chain.getArgs().toArray();
                                if (args[0] != null) {
                                    if (logCount < 200) { logCount++; log("cover foreground dropped"); }
                                    return chain.proceed(new Object[]{null});
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
                } catch (Throwable t) {
                    log("cover-foreground install FAIL " + t);
                }
                // c03) 点击封面会走 enterLrc() → mIvSongCover.setAlpha(0)，封面消失且再点回不来 -> 直接拦掉
                try {
                    String[] panels = {
                        "com.vivo.musicwidgetmix.view.steep.cardview.MusicPlayPanel",
                        "com.vivo.musicwidgetmix.view.steep.cardview.MusicPlayPanelFlip",
                        "com.vivo.musicwidgetmix.view.steep.cardview.MusicPlayPanelLand"
                    };
                    for (String pn : panels) {
                        try {
                            Class<?> pc = Class.forName(pn, false, cl);
                            Method m = pc.getDeclaredMethod("enterLrc");
                            m.setAccessible(true);
                            xposed.hook(m).intercept(chain -> {
                                if (logCount < 200) { logCount++; log("enterLrc blocked " + pn); }
                                return null;
                            });
                            log("installed enterLrc block " + pn);
                        } catch (Throwable t2) {
                            log("enterLrc block skip " + pn + " " + t2);
                        }
                    }
                } catch (Throwable t) {
                }
                log("installed cover-alpha hook");
            } catch (Throwable t) {
                log("cover-alpha install FAIL " + t);
            }

            try {
                Class<?> panel = Class.forName(
                        "com.vivo.musicwidgetmix.view.steep.cardview.MusicPlayPanel", false, cl);
                final Method[] ms = panel.getDeclaredMethods();
                Method target = null;
                for (Method mm : ms) {
                    if (mm.getName().equals("refreshImmersiveIconStyle") && mm.getParameterCount() == 0) {
                        target = mm;
                        break;
                    }
                }
                if (target == null) {
                    for (Method mm : ms) {
                        if (mm.getName().equals("setDefaultCover") && mm.getParameterCount() == 0) {
                            target = mm;
                            break;
                        }
                    }
                }
                if (target != null) {
                    target.setAccessible(true);
                    xposed.hook(target).intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            applyIosLayout(chain.getThisObject());
                        } catch (Throwable t2) {
                            if (logCount < 300) { logCount++; log("ios layout FAIL " + t2); }
                        }
                        return r;
                    });
                    log("installed cover-shape hook " + target.getName());
} else {
                    log("cover-shape: target not found");
                }
                // c1) 兜底：doOnAlphaAnimationEnd / doOnAlphaAnimationStart 之后再应用一次
                for (Method mm : ms) {
                    String nm = mm.getName();
                    if ((nm.equals("doOnAlphaAnimationEnd") || nm.equals("doOnAlphaAnimationStart"))
                            && mm.getParameterCount() >= 1) {
                        mm.setAccessible(true);
                        xposed.hook(mm).intercept(chain -> {
                            Object r = chain.proceed();
                            try {
                                applyIosLayout(chain.getThisObject());
                            } catch (Throwable t2) {
                                if (logCount < 300) { logCount++; log("ios layout FAIL " + t2); }
                            }
                            return r;
                        });
                        log("installed cover-shape hook " + nm);
                    }
                }
            } catch (Throwable t) {
                log("cover-shape install FAIL " + t);
            }
        } catch (Throwable t) {
            log("install FAIL " + t);
        }
    }

    private static final String[] NOTE_NAMES = {
            "defalut_cover_dark", "default_cover_light",
            "default_cover_dark_no_border", "default_cover_light_no_border",
            "default_cover_center",
            "ic_steep_widget_default_cover_dark", "ic_steep_widget_default_cover_light"
    };
    private static int[] noteIds;

    private static boolean isNoteId(android.content.res.Resources res, int id) {
        try {
            int[] ids = noteIds;
            if (ids == null) {
                int[] tmp = new int[NOTE_NAMES.length];
                int n = 0;
                for (String nm : NOTE_NAMES) {
                    int i = res.getIdentifier(nm, "drawable", PKG);
                    if (i > 0) tmp[n++] = i;
                }
                ids = new int[n];
                System.arraycopy(tmp, 0, ids, 0, n);
                noteIds = ids;
            }
            for (int v : ids) if (v == id) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void hookNoteDrawable(XposedInterface xposed, Method m) {
        m.setAccessible(true);
        xposed.hook(m).intercept(chain -> {
            Object[] args = chain.getArgs().toArray();
            Object r;
            try {
                r = chain.proceed();
            } catch (Throwable t) {
                log("note hook err " + t);
                return null;
            }
            try {
                if (r instanceof android.graphics.drawable.Drawable
                        && chain.getThisObject() instanceof android.content.res.Resources) {
                    int id = ((Number) args[0]).intValue();
                    if (isNoteId((android.content.res.Resources) chain.getThisObject(), id)) {
                        ((android.graphics.drawable.Drawable) r).setAlpha(0);
                        if (logCount < 200) {
                            logCount++;
                            log("note drawable hidden " + m.getName() + " id=" + id);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return r;
        });
    }

    private static float densityFromBase(int base) {
        // base 是 32dp 的 px 值
        return base > 0 ? base / 32f : 4f;
    }

    private static boolean isContainer(View v) {
        try {
            int id = containerId;
            if (id < 0) {
                id = v.getResources().getIdentifier("music_container", "id", PKG);
                if (id <= 0) return false;
                containerId = id;
            }
            return v.getId() == id;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Properties cfg() {
        Properties p = new Properties();
        try {
            File f = new File(CFG);
            if (!f.exists()) return p;
            FileInputStream in = new FileInputStream(f);
            try {
                p.load(in);
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            log("cfg err " + t);
        }
        return p;
    }

    private static float num(Properties p, String k, float def) {
        try {
            String s = p.getProperty(k);
            if (s == null) return def;
            return Float.parseFloat(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    /** 圆角目标 px（按 density 换算）。返回 <=0 表示不改。 */
    private static float cfgRadiusPx(View v) {
        try {
            Properties p = cfg();
            float dp = num(p, "r_dp", -1f);
            if (dp <= 0f) return -1f;
            return dp * v.getResources().getDisplayMetrics().density;
        } catch (Throwable t) {
            return -1f;
        }
    }

    private static float cfgRadiusPxRaw() {
        Properties p = cfg();
        float dp = num(p, "r_dp", -1f);
        if (dp <= 0f) return -1f;
        // density 固定 4.0（iQOO 15）
        return dp * 4f;
    }

    private static boolean applyGeom(View v, ViewGroup.MarginLayoutParams mlp) {
        try {
            Properties p = cfg();
            float wdp = num(p, "w_dp", -1f);
            float hdp = num(p, "h_dp", -1f);
            float bdp = num(p, "bottom_dp", -1f);
            if (wdp <= 0f && hdp <= 0f && bdp < 0f) return false;
            float d = v.getResources().getDisplayMetrics().density;
            int ow = mlp.width, oh = mlp.height, ob = mlp.bottomMargin;
            boolean ch = false;
            if (wdp > 0f) {
                int nw = Math.round(wdp * d);
                if (mlp.width != nw) {
                    mlp.width = nw;
                    ch = true;
                }
            }
            if (hdp > 0f) {
                int nh = Math.round(hdp * d);
                if (mlp.height != nh) {
                    mlp.height = nh;
                    ch = true;
                }
            }
            if (bdp >= 0f) {
                int nb = Math.round(bdp * d);
                if (mlp.bottomMargin != nb) {
                    mlp.bottomMargin = nb;
                    ch = true;
                }
            }
            if (ch && logCount < 40) {
                logCount++;
                log("geom w " + ow + "->" + mlp.width + " h " + oh + "->" + mlp.height
                        + " bm " + ob + "->" + mlp.bottomMargin);
            }
            return ch;
        } catch (Throwable t) {
            log("geom err " + t);
            return false;
        }
    }

    /**
     * iOS 式排版：隐藏顶部三按钮；封面改成圆角矩形（裁切圆角、灰底占位）。
     * 在 MusicPlayPanel.refreshImmersiveIconStyle 之后调用（此时 view 已 inflate）。
     */
    private static void applyIosLayout(Object self) {
        if (self == null) return;
        Class<?> c = self.getClass();
        if (logCount < 300) { logCount++; log("ios layout enter"); }
        // 1) 隐藏顶部三按钮（只隐藏，不改 layout 结构，避免 k1 空指针）
        try {
            java.lang.reflect.Field f = c.getDeclaredField("mView");
            f.setAccessible(true);
            Object v = f.get(self);
            if (v instanceof View) {
                View root = (View) v;
                try {
                    setupIosBars(root);
                    root.post(() -> setupIosBars(root));
                    try { armCoverZoom(root); } catch (Throwable ignored3) { }
                } catch (Throwable ignored2) {
                }
                boolean idleNow = false;
                try {
                    View tvv0 = findView(root, "tv_trackname");
                    if (tvv0 != null) {
                        java.lang.reflect.Field lf0 = findField(tvv0.getClass(), "mLastText");
                        lf0.setAccessible(true);
                        Object lv0 = lf0.get(tvv0);
                        String tx0 = lv0 == null ? "" : lv0.toString().trim();
                        idleNow = tx0.isEmpty() || tx0.equals("未在播放") || tx0.equals("酷我音乐")
                                || tx0.equals("--") || tx0.equals("未知歌曲")
                                || tx0.equals("原子随身听") || tx0.equals("Origin Player");
                    }
                } catch (Throwable ignored) {
                }
                hideById(root, "iv_output");
                hideById(root, "iv_loop_mode");
                hideById(root, "iv_setting");
                hideById(root, "iv_output_bg");
                hideById(root, "vb_output_bg");
                // iOS 排版：清理播放列表（标题行保留，按 iOS 样式重排）
                hideById(root, "list_layout");
                hideById(root, "tv_lrc");
                hideById(root, "lrc_content_layout");
                hideById(root, "lrc_click_layout");
                // 空闲态：封面下移 70dp，把标题/进度整体压到 iOS 位置；歌词/歌手在空闲态隐藏
                try {
                    View cov = findView(root, "iv_song_cover");
                    if (cov != null) {
                        ViewGroup.LayoutParams clp = cov.getLayoutParams();
                        if (clp instanceof android.widget.RelativeLayout.LayoutParams) {
                            android.widget.RelativeLayout.LayoutParams rl =
                                    (android.widget.RelativeLayout.LayoutParams) clp;
                            int want = 0;
                            if (rl.topMargin != want) {
                                rl.topMargin = want;
                                cov.setLayoutParams(rl);
                                if (logCount < 300) { logCount++; log("idle cover topMargin " + want); }
                            }
                        }
                    }
                    View mc = findView(root, "music_control_panel");
                    if (mc != null) {
                        ViewGroup.LayoutParams ml2 = mc.getLayoutParams();
                        if (ml2 instanceof android.widget.LinearLayout.LayoutParams) {
                            android.widget.LinearLayout.LayoutParams llp =
                                    (android.widget.LinearLayout.LayoutParams) ml2;
                            int wantH = idleNow ? (int) (518 * android.content.res.Resources
                                    .getSystem().getDisplayMetrics().density) - 70 * 4 : 0;
                            if (wantH > 0 && llp.height != wantH) {
                                llp.height = wantH;
                                mc.setLayoutParams(llp);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                // 取色背景保持原样（此前 alpha=0 / 去饱和 都会让大卡片消失）
                hideById(root, "iv_list_current");
                hideById(root, "iv_list_up");
                hideById(root, "iv_list_down");
                hideById(root, "iv_list_favorite");
                hideById(root, "iv_list_local");
                // iOS 标题：字号 14sp（参考图字形高 50px），"酷我音乐"占位改 "未在播放"
                try {
                    View tvv = findView(root, "tv_trackname");
                    if (tvv != null) {
                        Class<?> tc = tvv.getClass();
                        String tx = "";
                        try {
                            java.lang.reflect.Field lf = findField(tc, "mLastText");
                            lf.setAccessible(true);
                            Object lv = lf.get(tvv);
                            tx = lv == null ? "" : lv.toString().trim();
                        } catch (Throwable ignored) {
                        }
                        boolean idle = tx.isEmpty() || tx.equals("酷我音乐") || tx.equals("原子随身听")
                                || tx.equals("Origin Player");
                        if (idle) {
                            if (!"未在播放".equals(tx)) {
                                try {
                                    java.lang.reflect.Method ms = tc.getMethod("setText", String.class);
                                    ms.invoke(tvv, "未在播放");
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                        View ar = findView(root, "tv_artistname");
                        if (idle && ar != null && ar.getVisibility() != View.GONE) ar.setVisibility(View.GONE);
                        View tvc0 = findView(root, "tv_card");
                        if (idle && tvc0 != null && tvc0.getVisibility() != View.GONE) tvc0.setVisibility(View.GONE);
                        if (!idle && tvc0 != null && tvc0.getVisibility() == View.GONE) tvc0.setVisibility(View.VISIBLE);
                        if (!idle && ar != null && ar.getVisibility() == View.GONE) ar.setVisibility(View.VISIBLE);
                        View lr = findView(root, "tv_lrc");
                        if (lr != null && lr.getVisibility() != View.GONE) lr.setVisibility(View.GONE);
                        try {
                            java.lang.reflect.Method msz = tc.getMethod("setTextSizeSp", float.class);
                            msz.invoke(tvv, 13.5f);
                            tintText(tvv, 0xFFFFFFFF);
                            if (ar != null && !idle) {
                                try {
                                    ar.getClass().getMethod("setTextSizeSp", float.class).invoke(ar, 12f);
                                } catch (Throwable ignored) {
                                }
                                tintText(ar, 0xB3FFFFFF);
                                if (ar.getLayoutParams() instanceof android.widget.LinearLayout.LayoutParams) {
                                    android.widget.LinearLayout.LayoutParams alp =
                                            (android.widget.LinearLayout.LayoutParams) ar.getLayoutParams();
                                    if (alp.bottomMargin != 0) {
                                        alp.bottomMargin = 0;
                                        ar.setLayoutParams(alp);
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        View tvc = findView(root, "tv_card");
                        if (tvc != null && tvc.getLayoutParams() instanceof android.widget.RelativeLayout.LayoutParams) {
                            android.widget.RelativeLayout.LayoutParams lp =
                                    (android.widget.RelativeLayout.LayoutParams) tvc.getLayoutParams();
                            int wantTop = idle ? 0 : 0;
                            int wantBm = 0;
                            if (lp.bottomMargin != wantBm || lp.topMargin != wantTop || lp.getMarginStart() != 88) {
                                lp.bottomMargin = wantBm;
                                lp.topMargin = wantTop;
                                lp.setMarginStart(88);
                                lp.setMarginEnd(88);
                                tvc.setLayoutParams(lp);
                            }
                            if (tvc.getTranslationY() != 0f) tvc.setTranslationY(0f);
                        }
                    }
                    View ll = findView(root, "list_layout");
                    if (logCount < 300) { logCount++; log("list_layout " + (ll == null ? "null"
                            : ("vis=" + ll.getVisibility())) + " tv=" + (tvv == null ? "null" : tvv.getClass().getSimpleName())); }
                } catch (Throwable t) {
                    log("ios title err " + t);
                }
                // 记录关键 view 位置便于核对
                if (logCount < 300) {
                    String[] ids = {"iv_song_cover", "tv_card", "layout_seekbar",
                            "music_control_panel", "seekbar_area"};
                    StringBuilder sb = new StringBuilder("ios rects");
                    int[] loc = new int[2];
                    for (String nm : ids) {
                        int id = root.getResources().getIdentifier(nm, "id", PKG);
                        View vv = id > 0 ? root.findViewById(id) : null;
                        if (vv == null) { sb.append(" ").append(nm).append("=null"); continue; }
                        vv.getLocationOnScreen(loc);
                        sb.append(" ").append(nm).append("=[")
                                .append(loc[0]).append(",").append(loc[1]).append(" ")
                                .append(vv.getWidth()).append("x").append(vv.getHeight()).append("]");
                    }
                    logCount++;
                    log(sb.toString());
                }
            }
        } catch (Throwable ignored) {
        }
        // 2) 封面圆角矩形 + 始终可见（iOS 封面区）
        try {
            java.lang.reflect.Field f = findField(c, "mIvSongCover");
            f.setAccessible(true);
            Object v = f.get(self);
            if (logCount < 300) { logCount++; log("ios cover field " + (v == null ? "null" : v.getClass().getName())); }
            if (v instanceof android.widget.ImageView) {
                android.widget.ImageView cover = (android.widget.ImageView) v;
                int rad = (int) (18f * android.content.res.Resources
                        .getSystem().getDisplayMetrics().density);
                cover.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
                cover.setClipToOutline(true);
                final int r2 = rad;
                cover.setOutlineProvider(new android.view.ViewOutlineProvider() {
                    @Override
                    public void getOutline(android.view.View view,
                                           android.graphics.Outline outline) {
                        outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r2);
                    }
                });
                cover.invalidateOutline();
                // iOS 封面几何：246dp 方形，距卡片左/上各 22dp（参考图 984px @4x）
                try {
                    ViewGroup.LayoutParams rawLp = cover.getLayoutParams();
                    if (rawLp instanceof android.widget.RelativeLayout.LayoutParams) {
                        android.widget.RelativeLayout.LayoutParams lp =
                                (android.widget.RelativeLayout.LayoutParams) rawLp;
                        float d = cover.getResources().getDisplayMetrics().density;
                        int size = (int) (246f * d);
                        int m = (int) (22f * d);
                        if (lp.width != size || lp.height != size || lp.topMargin != m
                                || lp.getMarginStart() != m || lp.getMarginEnd() != m) {
                            lp.width = size;
                            lp.height = size;
                            lp.removeRule(android.widget.RelativeLayout.CENTER_HORIZONTAL);
                            lp.setMarginStart(m);
                            lp.setMarginEnd(m);
                            lp.topMargin = m;
                            cover.setLayoutParams(lp);
                            if (logCount < 300) { logCount++; log("ios cover lp " + size + " m=" + m); }
                        }
                    }
                } catch (Throwable ignored) {
                }
                // 默认封面态：铺一级页面同款默认封面材质（ic_steep_widget_default_cover_*），有真实专辑图则原样显示
                try {
                    android.graphics.drawable.Drawable cur2 = cover.getDrawable();
                    boolean isDefault = cur2 == null
                            || cur2 instanceof android.graphics.drawable.LayerDrawable
                            || isBlankWhite(cur2) || isMostlyWhite(cur2);
                    if (isDefault) {
                        coverMaterialRunnable(cover);
                    } else {
                        cover.setBackground(null);
                    }
                } catch (Throwable ignored) {
                }
                try {
                    // iOS 排版：进度条与播放控制上移到参考图位置
                    View rt = (View) self;
                    View sk = findView(rt, "layout_seekbar");
                    if (sk != null && sk.getLayoutParams() instanceof android.widget.RelativeLayout.LayoutParams
                            && ((android.widget.RelativeLayout.LayoutParams) sk.getLayoutParams()).bottomMargin != 636) {
                        android.widget.RelativeLayout.LayoutParams slp =
                                (android.widget.RelativeLayout.LayoutParams) sk.getLayoutParams();
                        slp.bottomMargin = 636;
                        sk.setLayoutParams(slp);
                    }
                    View sa = findView(rt, "seekbar_area");
                    if (sa != null && sa.getLayoutParams() instanceof android.widget.RelativeLayout.LayoutParams
                            && ((android.widget.RelativeLayout.LayoutParams) sa.getLayoutParams()).bottomMargin != 596) {
                        android.widget.RelativeLayout.LayoutParams lp2 =
                                (android.widget.RelativeLayout.LayoutParams) sa.getLayoutParams();
                        lp2.bottomMargin = 596;
                        sa.setLayoutParams(lp2);
                    }
                    View cp = findView(rt, "music_control_panel");
                    if (cp != null && cp.getLayoutParams() instanceof android.widget.RelativeLayout.LayoutParams
                            && ((android.widget.RelativeLayout.LayoutParams) cp.getLayoutParams()).bottomMargin != 331) {
                        android.widget.RelativeLayout.LayoutParams lp3 =
                                (android.widget.RelativeLayout.LayoutParams) cp.getLayoutParams();
                        lp3.bottomMargin = 331;
                        cp.setLayoutParams(lp3);
                        if (logCount < 300) { logCount++; log("ios controls lp shifted"); }
                    }
                } catch (Throwable ignored) {
                }
                try {
                    android.graphics.drawable.Drawable dd = cover.getDrawable();
                    if (logCount < 200) { logCount++; String extra = "";
                        if (dd instanceof android.graphics.drawable.BitmapDrawable) {
                            android.graphics.Bitmap bb = ((android.graphics.drawable.BitmapDrawable) dd).getBitmap();
                            if (bb != null) extra = " px=" + Integer.toHexString(bb.getPixel(bb.getWidth() / 2, bb.getHeight() / 2))
                                    + " our=" + (bb == sCoverBmp) + " " + bb.getWidth() + "x" + bb.getHeight();
                        }
                        log("ios cover drawable " + (dd == null ? "null"
                            : dd.getClass().getName() + " a=" + dd.getAlpha()
                            + " vis=" + dd.isVisible() + " b=" + dd.getBounds().toShortString()
                            + " fg=" + (cover.getForeground() != null) + " bg=" + (cover.getBackground() != null) + extra)); }
                    if (dd instanceof android.graphics.drawable.LayerDrawable) {
                        android.graphics.drawable.LayerDrawable ld = (android.graphics.drawable.LayerDrawable) dd;
                        int bgId = cover.getResources().getIdentifier("default_cover_bg_layer", "id", PKG);
                        android.graphics.drawable.Drawable bg = bgId > 0 ? ld.findDrawableByLayerId(bgId) : ld.getDrawable(0);
                        if (bg != null) {
                            if (logCount < 200) { logCount++; log("ios bg layer " + bg.getClass().getName()
                                    + " a=" + bg.getAlpha()); }
                            bg.setAlpha(255);
                        }
                    } else if (dd.getAlpha() == 0) {
                        dd.setAlpha(255);
                        if (logCount < 200) { logCount++; log("ios cover alpha restored"); }
                    }
                } catch (Throwable ignored) {}
                cover.setColorFilter(null);
                // 二级页面：始终显示封面（iOS 大封面），被 hide 后拉回 VISIBLE
                cover.setVisibility(android.view.View.VISIBLE);
                if (logCount < 300) { logCount++; log("ios cover shown " + cover.getVisibility()
                        + " w=" + cover.getWidth() + " h=" + cover.getHeight()); }
                // 延迟复查已移除：原生默认封面是"透明音符 LayerDrawable 叠在浅色底上"，
                // 每次 setImageDrawable 都会重新赋值，若在这里延迟再判一次会把已铺好的渐变材质覆盖成白底。
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 二级页底部：iOS 风格横向音量条 + 放大的进度条（同一套尺寸：轨道 12dp / 滑块 28dp）。
     * 进度条：原生 VProgressSeekbarCompat 负责触摸与进度，设 alpha=0 隐藏其视觉，
     *         上面盖一层 IosSeekOverlay 重画（触摸穿透给下面的 SeekBar）。
     * 音量条：自绘 IosVolumeBar，拖动调 STREAM_MUSIC。
     */
    private static void setupIosBars(View root) {
        try {
            if (root == null) return;
            if (sInSetupBars) return;
            if (logCount < 300) { logCount++; log("ios bars enter"); }
            View container = findView(root, "music_container");
            if (!(container instanceof ViewGroup)) {
                View cov0 = findView(root, "iv_song_cover");
                container = cov0 != null ? (View) cov0.getParent() : null;
            }
            if (!(container instanceof ViewGroup)) {
                log("ios bars: no container");
                return;
            }
            ViewGroup vg = (ViewGroup) container;
            float d = root.getResources().getDisplayMetrics().density;

            View seek = findView(root, "play_time_seekbar");
            View cover = findView(root, "iv_song_cover");
            View play = findView(root, "menu_play_control");
            // 布局没到位就不加（否则先出现在错误位置再跳一下）
            if (seek == null || cover == null || play == null
                    || !seek.isLaidOut() || seek.getWidth() <= 0
                    || !cover.isLaidOut() || cover.getWidth() <= 0
                    || !play.isLaidOut() || play.getHeight() <= 0) {
                return;
            }
            sInSetupBars = true;
            sSeekWidget = seek;
            if (!sBarsLayoutListener) {
                sBarsLayoutListener = true;
                vg.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
                    if (l != ol || t != ot || r != orr || b != ob) setupIosBars(root);
                });
            }
            // 只用 layout 坐标（getLeft/getTop 累加）：打开动画期间容器可能带 translation/scale，
            // getLocationOnScreen 会算进这些变换，导致双条先出现在错误位置再跳回。
            int[] kLoc = new int[2];
            layoutPos(cover, vg, kLoc);
            int[] sLoc = new int[2];
            layoutPos(seek, vg, sLoc);

            // --- 0) 进度条控件对齐到封面宽度（参考图：进度条 228..1212 == 封面宽） ---
            try {
                View par = (View) seek.getParent();
                if (par != null) {
                    int[] pLoc0 = new int[2];
                    layoutPos(par, vg, pLoc0);
                    int ml = kLoc[0] - pLoc0[0];
                    int mr = (pLoc0[0] + par.getWidth()) - (kLoc[0] + cover.getWidth());
                    ViewGroup.LayoutParams lp0 = seek.getLayoutParams();
                    if (lp0 instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp0;
                        if (mlp.leftMargin != ml || mlp.rightMargin != mr) {
                            mlp.leftMargin = ml;
                            mlp.rightMargin = mr;
                            seek.setLayoutParams(mlp);
                            log("ios seek align " + ml + "/" + mr);
                        }
                    }
                }
            } catch (Throwable ignored0) {
            }

            // --- 1) 进度条覆盖层（原生 seekbar 只留触摸/进度） ---
            int left = kLoc[0];
            int w = cover.getWidth();
            int oh = (int) (20f * d);
            int top = sLoc[1] + seek.getHeight() / 2 - oh / 2;
            if (sSeekOverlay == null || sSeekOverlay.getParent() != vg) {
                IosSeekOverlay ov = new IosSeekOverlay(root.getContext(), seek);
                android.widget.RelativeLayout.LayoutParams lp =
                        new android.widget.RelativeLayout.LayoutParams(w, oh);
                lp.leftMargin = left;
                lp.topMargin = top;
                ov.setVisibility(View.INVISIBLE);
                vg.addView(ov, lp);
                sSeekOverlay = ov;
                ov.setVisibility(View.VISIBLE);
                log("ios seek overlay added w=" + w + " top=" + top);
            } else {
                android.view.ViewGroup.LayoutParams lp0 = sSeekOverlay.getLayoutParams();
                if (lp0 instanceof android.widget.RelativeLayout.LayoutParams) {
                    android.widget.RelativeLayout.LayoutParams lp =
                            (android.widget.RelativeLayout.LayoutParams) lp0;
                    if (lp.leftMargin != left || lp.topMargin != top
                            || lp.width != w || lp.height != oh) {
                        lp.leftMargin = left;
                        lp.topMargin = top;
                        lp.width = w;
                        lp.height = oh;
                        sSeekOverlay.setLayoutParams(lp);
                    }
                }
            }
            if (seek.getAlpha() != 0f) seek.setAlpha(0f);

            // --- 2) 音量条：控制行下方 51.75dp（参考图：图标中心 +207px） ---
            int[] pLoc = new int[2];
            layoutPos(play, vg, pLoc);
            int playCy = pLoc[1] + play.getHeight() / 2;
            View icon = null;
            if (play instanceof ViewGroup) {
                ViewGroup pg = (ViewGroup) play;
                for (int i = 0; i < pg.getChildCount(); i++) {
                    View ch = pg.getChildAt(i);
                    if (ch.getVisibility() == View.VISIBLE && ch.getHeight() > 0) {
                        icon = ch;
                        break;
                    }
                }
            }
            if (icon != null) {
                int[] iLoc = new int[2];
                layoutPos(icon, vg, iLoc);
                playCy = iLoc[1] + icon.getHeight() / 2;
            }
            int vh = (int) (24f * d);
            int vtop = playCy + (int) (51.75f * d) - vh / 2;
            if (sVolumeBar == null || sVolumeBar.getParent() != vg) {
                IosVolumeBar bar = new IosVolumeBar(root.getContext());
                android.widget.RelativeLayout.LayoutParams lp =
                        new android.widget.RelativeLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, vh);
                lp.leftMargin = (int) (22f * d);
                lp.rightMargin = (int) (22f * d);
                lp.topMargin = vtop;
                bar.setVisibility(View.INVISIBLE);
                vg.addView(bar, lp);
                sVolumeBar = bar;
                bar.setVisibility(View.VISIBLE);
                log("ios volume bar added top=" + vtop);
            } else {
                android.view.ViewGroup.LayoutParams lp0 = sVolumeBar.getLayoutParams();
                if (lp0 instanceof android.widget.RelativeLayout.LayoutParams) {
                    android.widget.RelativeLayout.LayoutParams lp =
                            (android.widget.RelativeLayout.LayoutParams) lp0;
                    if (lp.topMargin != vtop || lp.height != vh) {
                        lp.topMargin = vtop;
                        lp.height = vh;
                        sVolumeBar.setLayoutParams(lp);
                    }
                }
                sVolumeBar.invalidate();
            }
            if (!sVolReceiver) {
                sVolReceiver = true;
                try {
                    android.content.Context ctx = root.getContext()
                            .getApplicationContext();
                    android.content.IntentFilter f = new android.content.IntentFilter(
                            "android.media.VOLUME_CHANGED_ACTION");
                    ctx.registerReceiver(new android.content.BroadcastReceiver() {
                        @Override
                        public void onReceive(android.content.Context c2,
                                              android.content.Intent i2) {
                            IosVolumeBar b2 = sVolumeBar;
                            if (b2 != null) b2.invalidate();
                        }
                    }, f);
                } catch (Throwable ignored4) {
                }
            }
        } catch (Throwable t) {
            log("ios bars err " + t);
        } finally {
            sInSetupBars = false;
        }
    }

    private static volatile XposedInterface sXposed;
    private static final java.util.WeakHashMap<View, Boolean> sCoverVisible = new java.util.WeakHashMap<>();
    private static volatile long sLastZoomAt = 0L;
    private static volatile View sCoverView;
    private static volatile View sCoverRoot;
    private static volatile boolean sCoverVisHooked = false;

    /**
     * 面板每次「打开」（封面被置为 VISIBLE）时，封面从一级封面位置/尺寸放大到二级封面位置/尺寸（一镜到底）。
     * 面板窗口是复用的（关闭时只是把封面设为 INVISIBLE），所以挂在 View.setVisibility 上而不是 attach。
     */
    private static void armCoverZoom(View root) {
        try {
            final View cover = findView(root, "iv_song_cover");
            if (cover == null) return;
            sCoverRoot = root;
            // 面板每次打开：封面从 GONE 变 VISIBLE（applyIosLayout 会被多次调用，用状态翻转判断）
            try {
                boolean vis = cover.getVisibility() == View.VISIBLE && cover.isShown();
                Boolean prev = sCoverVisible.get(cover);
                sCoverVisible.put(cover, vis);
                if (vis && !Boolean.TRUE.equals(prev)) {
                    // 一次「打开」只起一次：面板打开过程中封面会反复可见/不可见，
                    // 不加时间去抖就会在面板已经到位后再展开一次（用户看到的「多了一个再次展开」）。
                    triggerCoverZoom(cover);
                }
            } catch (Throwable t) {
                log("cover zoom arm2 err " + t);
            }
            if (sCoverView != cover) {
                sCoverView = cover;
                cover.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) {
                        if (v.getVisibility() == View.VISIBLE) triggerCoverZoom(v);
                    }
                    @Override public void onViewDetachedFromWindow(View v) { }
                });
            }
            if (!sCoverVisHooked) {
                sCoverVisHooked = true;
                try {
                    Method sv = View.class.getDeclaredMethod("setVisibility", int.class);
                    sXposed.hook(sv).intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            if (self == sCoverView) {
                                int vis = ((Number) chain.getArgs().toArray()[0]).intValue();
                                View v = (View) self;
                                if (vis == View.VISIBLE) {
                                    triggerCoverZoom(v);
                                }
                                // 注意：这里不能复位 scale/translation。
                                // 面板打开过程中封面会 GONE→VISIBLE，复位会直接打断刚开始的放大动画。
                            }
                        } catch (Throwable t) {
                            log("cover vis hook err " + t);
                        }
                        return r;
                    });
                    log("cover vis hook installed");
                } catch (Throwable t) {
                    log("cover vis hook fail " + t);
                }
                // 系统换图时会 setScaleType(FIT_CENTER)，非 1:1 专辑图会留黑边 → 强制铺满
                try {
                    Method sst = android.widget.ImageView.class
                            .getDeclaredMethod("setScaleType", android.widget.ImageView.ScaleType.class);
                    sXposed.hook(sst).intercept(chain -> {
                        try {
                            if (chain.getThisObject() == sCoverView) {
                                Object[] a = chain.getArgs().toArray();
                                if (a.length > 0) {
                                    a[0] = android.widget.ImageView.ScaleType.CENTER_CROP;
                                    return chain.proceed(a);
                                }
                            }
                        } catch (Throwable t) {
                            log("cover scale hook err " + t);
                        }
                        return chain.proceed();
                    });
                    log("cover scaleType hook installed");
                } catch (Throwable t) {
                    log("cover scaleType hook fail " + t);
                }
            }
        } catch (Throwable t) {
            log("cover zoom arm err " + t);
        }
    }

    /** 一级封面（控制中心媒体卡）在 1440x3168 下的实测几何：x 801 y 570 边长 187 */
    /** 去抖：面板一次打开过程中多处信号（可见性翻转 / attach / setVisibility）只触发一次 */
    private static void triggerCoverZoom(View cover) {
        try {
            long now = android.os.SystemClock.uptimeMillis();
            int[] k = new int[2];
            layoutPos(cover, null, k);
            String st = "trigger x=" + k[0] + " y=" + k[1] + " w=" + cover.getWidth()
                    + " h=" + cover.getHeight() + " dt=" + (now - sLastZoomAt);
            if (now - sLastZoomAt < 900L) {
                log(st + " -> debounce");
                return;
            }
            if (!coverZoomOn()) {
                log(st + " -> off");
                return;
            }
            sLastZoomAt = now;
            log(st + " -> run");
            // 2026-12-30：不能 post（会晚一帧，那一帧面板自己的动画已经把封面摆到位，
            // 于是看到「先到位置、又缩回一级位置再长大一次」=「封面还出现一次」）。
            // 但同帧跑又有个坑：面板打开的第一帧布局还没走完，封面还在 x≈1512（屏幕外），
            // 这一帧直接跑会被 offscreen 分支吞掉，于是只能等布局稳定——而"等"的那一帧
            // 面板动画已经把它摆到位了，还是二次出现。
            // 折中：同帧先落起始状态（把封面钉在一级位置），布局稳定后再真正起动画；
            // 起始状态先落下，用户就不会看到"先到位再跳回"。
            try {
                primeCoverZoom(cover);
                cover.post(() -> runCoverZoom(cover));
            } catch (Throwable t) {
                log("cover zoom prime err " + t);
            }
        } catch (Throwable t) {
            log("cover zoom trigger err " + t);
        }
    }

    /** 同帧把封面钉回一级位置（只落起始状态，不起动画）。 */
    private static void primeCoverZoom(View cover) {
        try {
            if (cover == null || cover.getWidth() <= 0) return;
            if (cover.getVisibility() != View.VISIBLE) return;
            int[] k = new int[2];
            layoutPos(cover, null, k);
            float sw = cover.getResources().getDisplayMetrics().widthPixels;
            float sh = cover.getResources().getDisplayMetrics().heightPixels;
            float w1 = sw * (187f / 1440f);
            float x1 = sw * (801f / 1440f);
            float y1 = sh * (570f / 3168f);
            float sc = w1 / cover.getWidth();
            float tx = x1 - k[0];
            float ty = y1 - k[1];
            boolean off = k[0] < 0 || k[0] > sw * 0.30f || k[1] < sh * 0.15f || k[1] > sh * 0.60f;
            if (off || sc <= 0.01f || sc > 1f) {
                log("prime skip off=" + off + " sc=" + sc + " x=" + k[0] + " y=" + k[1]);
                return;
            }
            cover.animate().cancel();
            cover.setPivotX(0f);
            cover.setPivotY(0f);
            cover.setScaleX(sc);
            cover.setScaleY(sc);
            cover.setTranslationX(tx);
            cover.setTranslationY(ty);
            log("prime sc=" + sc + " tx=" + tx + " ty=" + ty);
        } catch (Throwable t) {
            log("prime err " + t);
        }
    }

    /** 一镜到底开关：/data/local/tmp/oc_coverzoom 存在即启用（默认关，面板自己的展开动画已经够用）。 */
    private static boolean coverZoomOn() {
        try {
            return new java.io.File("/data/local/tmp/oc_coverzoom").exists();
        } catch (Throwable t) {
            return true;
        }
    }

    private static void runCoverZoom(View cover) {
        runCoverZoom(cover, 0);
    }

    private static void runCoverZoom(View cover, int attempt) {
        try {
            if (cover == null || cover.getWidth() <= 0 || cover.getVisibility() != View.VISIBLE) return;
            int[] k = new int[2];
            layoutPos(cover, null, k);
            // 加上祖先（含面板根）的 translation，得到真正的视觉位置
            try {
                ViewParent p = cover.getParent();
                float tx0 = 0f, ty0 = 0f;
                int guard = 0;
                while (p instanceof View && guard++ < 32) {
                    View pv = (View) p;
                    tx0 += pv.getTranslationX();
                    ty0 += pv.getTranslationY();
                    p = pv.getParent();
                }
                k[0] = Math.round(k[0] + tx0);
                k[1] = Math.round(k[1] + ty0);
            } catch (Throwable ignored) {
            }
            float sw = cover.getResources().getDisplayMetrics().widthPixels;
            float sh = cover.getResources().getDisplayMetrics().heightPixels;
            float w1 = sw * (187f / 1440f);
            float x1 = sw * (801f / 1440f);
            float y1 = sh * (570f / 3168f);
            float sc = w1 / cover.getWidth();
            float tx = x1 - k[0];
            float ty = y1 - k[1];
            // 面板打开过程中会先出现一个临时布局（封面 x≈1512，在屏幕外），那时起跳位置是错的
            // → 等布局稳定再起；等不到就跳过，宁可不动也不要闪一下
            boolean off = k[0] < 0 || k[0] > sw * 0.30f || k[1] < sh * 0.15f || k[1] > sh * 0.60f;
            if (off) {
                if (attempt < 6) {
                    cover.postDelayed(() -> runCoverZoom(cover, attempt + 1), 50L);
                } else {
                    // 放弃：把 prime 钉住的状态还原，别让封面留在一级位置（否则会一直缩在那儿）
                    try {
                        cover.setScaleX(1f);
                        cover.setScaleY(1f);
                        cover.setTranslationX(0f);
                        cover.setTranslationY(0f);
                    } catch (Throwable ignored) {
                    }
                    log("cover zoom skip offscreen (reset) x=" + k[0] + " y=" + k[1]);
                }
                return;
            }
            if (sc <= 0.01f || sc > 1f) { log("cover zoom skip sc=" + sc); return; }
            cover.animate().cancel();
            cover.setPivotX(0f);
            cover.setPivotY(0f);
            cover.setScaleX(sc);
            cover.setScaleY(sc);
            cover.setTranslationX(tx);
            cover.setTranslationY(ty);
            android.animation.TimeInterpolator ip;
            try {
                ip = new android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f);
            } catch (Throwable t) {
                ip = new android.view.animation.AccelerateDecelerateInterpolator();
            }
            cover.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f)
                    .setDuration(420L).setInterpolator(ip).start();
            log("cover zoom start sc=" + sc + " tx=" + tx + " ty=" + ty + " w=" + cover.getWidth());
        } catch (Throwable t) {
            log("cover zoom err " + t);
        }
    }

    /** 累加 getLeft/getTop 得到相对 ancestor 的 layout 坐标（不含 translation/scale） */
    private static void layoutPos(View v, View ancestor, int[] out) {
        int x = 0, y = 0, guard = 0;
        View p = v;
        while (p != null && p != ancestor && guard++ < 32) {
            x += p.getLeft();
            y += p.getTop();
            ViewParent vp = p.getParent();
            p = vp instanceof View ? (View) vp : null;
        }
        out[0] = x;
        out[1] = y;
    }

    /** 判断 View 是否就是（或位于）二级页进度条控件内部 */
    private static boolean isInSeekWidget(View v) {
        View w = sSeekWidget;
        if (w == null || v == null) return false;
        View p = v;
        for (int i = 0; i < 4 && p != null; i++) {
            if (p == w) return true;
            if (!(p.getParent() instanceof View)) break;
            p = (View) p.getParent();
        }
        return false;
    }

    /** 当前进度在子控件坐标系里对应的 x（ProgressBar 的绝对定位公式：padLeft + frac*avail） */
    private static float seekAnchorX(View v) {
        float frac = 0f;
        try {
            View w = sSeekWidget;
            if (w != null) {
                Method gp = w.getClass().getMethod("getProgress");
                Method gm = w.getClass().getMethod("getMax");
                int p = ((Number) gp.invoke(w)).intValue();
                int m = ((Number) gm.invoke(w)).intValue();
                frac = m > 0 ? p / (float) m : 0f;
            }
        } catch (Throwable ignored) {
        }
        if (frac < 0f) frac = 0f;
        if (frac > 1f) frac = 1f;
        int padL = v.getPaddingLeft();
        int padR = v.getPaddingRight();
        float avail = v.getWidth() - padL - padR;
        return padL + frac * avail;
    }

    private static java.lang.reflect.Field findField(Class<?> c, String name) {
        Class<?> k = c;
        while (k != null && k != Object.class) {
            try {
                return k.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                k = k.getSuperclass();
            }
        }
        throw new RuntimeException("no field " + name + " in " + c);
    }

    /** 命中二级页大封面 ImageView（按 id 名或视图 tag/包路径兜底） */
    /**
     * 一级「连接区」媒体卡（com.vivo.musicmixcard）的无歌占位封面材质：
     * ic_light_cover_defalt = #ebebeb @0.15 矩形 + 0.95 的白色渐变(#14f7f7f7→#0cf7f7f7) + 0.7 音符；
     * 按用户要求**去掉音符**，只保留 矩形 + 白色渐变（叠在模糊底上即一级那种「模糊弥散」）。
     * 深色模式：矩形 #ebebeb@0.15 + 白色 @0.35。
     * 结果按 (宽x高, 深浅色) 缓存复用 —— 每帧重建 984x984 位图会导致动画卡顿。
     */
    private static volatile android.graphics.Bitmap sCoverBmp;
    private static volatile String sCoverBmpKey;

    private static android.graphics.Bitmap coverDefaultMaterial(android.widget.ImageView cover) {
        try {
            int nightMode = cover.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            boolean isDark = nightMode == android.content.res.Configuration.UI_MODE_NIGHT_YES;

            int vw = cover.getWidth();
            int vh = cover.getHeight();
            if (vw <= 0 || vh <= 0) { vw = 512; vh = 512; }
            int cap = 1024;
            int maxSide = Math.max(vw, vh);
            if (maxSide > cap) {
                float sc = cap / (float) maxSide;
                vw = Math.max(1, Math.round(vw * sc));
                vh = Math.max(1, Math.round(vh * sc));
            }
            String key = vw + "x" + vh + (isDark ? "d" : "l");
            android.graphics.Bitmap cached = sCoverBmp;
            if (cached != null && key.equals(sCoverBmpKey) && !cached.isRecycled()) return cached;

            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(
                vw, vh, android.graphics.Bitmap.Config.ARGB_8888);
            bitmap.setDensity(cover.getResources().getDisplayMetrics().densityDpi);
            android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
            android.graphics.Paint paint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
            // 1) 底：矩形 #ebebeb @ 0.15
            paint.setShader(null);
            paint.setColor(0xFFEBEBEB);
            paint.setAlpha(Math.round(0.15f * 255));
            canvas.drawRect(0, 0, vw, vh, paint);
            // 2) 白色弥散：浅色=渐变(#14f7f7f7→#0cf7f7f7)@0.95；深色=纯白@0.35
            if (!isDark) {
                android.graphics.LinearGradient lg = new android.graphics.LinearGradient(
                    15.3f / 54f * vw, 3.6f / 54f * vh,
                    36.9f / 54f * vw, vh,
                    0x14F7F7F7, 0x0CF7F7F7, android.graphics.Shader.TileMode.CLAMP);
                paint.setShader(lg);
                paint.setAlpha(Math.round(0.95f * 255));
            } else {
                paint.setShader(null);
                paint.setColor(0xFFFFFFFF);
                paint.setAlpha(Math.round(0.35f * 255));
            }
            canvas.drawRect(0, 0, vw, vh, paint);
            // 3) 音符：按用户要求删除，不画

            sCoverBmp = bitmap;
            sCoverBmpKey = key;
            if (logCount < 200) { logCount++; log("cover default material built " + key); }
            return bitmap;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 这个 drawable 是不是我们自己铺的封面位图（用于防止自我触发导致每帧重建） */
    private static boolean isOurCover(android.graphics.drawable.Drawable d) {
        try {
            if (!(d instanceof android.graphics.drawable.BitmapDrawable)) return false;
            android.graphics.Bitmap b = ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
            return b != null && b == sCoverBmp;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 我们自己的封面 drawable（同步替换用，避免出现"封面空白"的帧） */
    private static android.graphics.drawable.Drawable ourCoverDrawable(android.widget.ImageView iv) {
        android.graphics.Bitmap b = coverDefaultMaterial(iv);
        if (b == null) return null;
        try {
            return new android.graphics.drawable.BitmapDrawable(iv.getResources(), b);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 把默认封面的渐变材质铺上去：直接 setBackground；若被原生后写覆盖，再在下一帧铺一次 */
    private static void coverMaterialRunnable(final android.widget.ImageView iv) {
        applyCoverMaterial(iv);
        try {
            // 已经铺好我们的封面：不再每帧 post 复核（否则动画期间每帧重建/重设，卡顿）
            if (isOurCover(iv.getDrawable())) return;
            // 原生布局/动画帧在同一次 pass 里会重设前景与背景；下一帧复核一次，只有"空白封面"才补材质。
            iv.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        android.graphics.drawable.Drawable cur = iv.getDrawable();
                        if (cur == null || cur instanceof android.graphics.drawable.LayerDrawable
                                || isBlankWhite(cur) || isMostlyWhite(cur)) {
                            applyCoverMaterial(iv);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** 正在由我们替换封面的线程/深度标记，避免 setImageDrawable hook 递归 */
    private static final ThreadLocal<Integer> COVER_SET_DEPTH = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return 0;
        }
    };

    /** 清掉封面上的白色图层（前景/白色 drawable），铺一级同款默认封面材质 */
        private static void applyCoverMaterial(final android.widget.ImageView iv) {
            if (COVER_SET_DEPTH.get() > 0) return;
            COVER_SET_DEPTH.set(COVER_SET_DEPTH.get() + 1);
            try {
                if (isOurCover(iv.getDrawable())) {   // 已经是我们的封面：只清掉多余 background，不重设（防每帧 churn）
                    if (iv.getBackground() != null) iv.setBackground(null);
                    return;
                }
                // 真实专辑封面（有歌）不能被占位材质覆盖：一级页是专辑封面，二级页也必须还是它
                android.graphics.drawable.Drawable cur = iv.getDrawable();
                if (cur != null && !(cur instanceof android.graphics.drawable.LayerDrawable)
                        && !isBlankWhite(cur) && !isMostlyWhite(cur)) {
                    if (iv.getForeground() != null) iv.setForeground(null);
                    if (iv.getBackground() != null) iv.setBackground(null);
                    return;
                }
                if (iv.getForeground() != null) iv.setForeground(null);
                // 设置默认封面的材质：一级小卡片封面的材质（转为位图后的圆角矩形+音符），
                // 而不是渐变平涂，让占位块读起来是"模糊方块"而不是白板。
                android.graphics.Bitmap bitmap = coverDefaultMaterial(iv);
                if (bitmap != null) {
                    iv.setImageBitmap(bitmap);
                    iv.setBackground(null); // 清除background，避免与drawable重叠导致显示异常
                }
            } catch (Throwable ignored) {
            } finally {
                COVER_SET_DEPTH.set(COVER_SET_DEPTH.get() - 1);
            }
        }

    private static boolean isCoverView(android.widget.ImageView iv) {
        try {
            int id = iv.getId();
            if (id > 0) {
                String nm = iv.getResources().getResourceEntryName(id);
                if ("iv_song_cover".equals(nm) || "album_blur_fg".equals(nm)) return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object tag = iv.getTag();
            if (tag != null && "remote_client_album_view".equals(tag.toString())) return true;
        } catch (Throwable ignored) {
        }
        try {
            String nm = iv.getClass().getName();
            if (nm.contains("AlbumImageViewPanel")) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void tintText(View v, int color) {
        if (v == null) return;
        if (v instanceof android.widget.TextView) {
            ((android.widget.TextView) v).setTextColor(color);
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) tintText(g.getChildAt(i), color);
        }
    }

    private static boolean isHideName(String nm) {
        if (nm == null) return false;
        return nm.equals("list_layout") || nm.equals("tv_lrc")
                || nm.equals("lrc_content_layout") || nm.equals("lrc_click_layout")
                || nm.equals("iv_list_current")
                || nm.equals("iv_list_up") || nm.equals("iv_list_down")
                || nm.equals("iv_list_favorite") || nm.equals("iv_list_local");
    }

    private static boolean isTopBtnName(String nm) {
        if (nm == null) return false;
        return nm.equals("iv_output") || nm.equals("iv_loop_mode") || nm.equals("iv_setting")
                || nm.equals("iv_output_bg") || nm.equals("vb_output_bg");
    }

    private static void hideById(View root, String name) {
        try {
            int id = root.getResources().getIdentifier(name, "id", PKG);
            if (id > 0) {
                View v = root.findViewById(id);
                if (v != null) v.setVisibility(View.GONE);
            }
        } catch (Throwable ignored) {
        }
    }

    private static View findView(View root, String name) {
        try {
            int id = root.getResources().getIdentifier(name, "id", PKG);
            return id > 0 ? root.findViewById(id) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 近白背景（占位白底）判定：缩到一个点看均值 */
    private static boolean isMostlyWhite(android.graphics.drawable.Drawable d) {
        try {
            if (isOurCover(d)) return false;
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(4, 4,
                    android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas cv = new android.graphics.Canvas(b);
            d.setBounds(0, 0, 4, 4);
            d.draw(cv);
            int sum = 0, n = 0;
            for (int y = 0; y < 4; y++) {
                for (int x = 0; x < 4; x++) {
                    int c = b.getPixel(x, y);
                    int a = (c >>> 24) & 0xFF;
                    int lum = (((c >> 16) & 0xFF) + ((c >> 8) & 0xFF) + (c & 0xFF)) / 3;
                    if (a > 200) { sum += lum; n++; }
                }
            }
            b.recycle();
            return n > 8 && sum / n > 225;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 封面日志用的视图标识（调试"封面出现两次"时用）。 */
    private static String vid(View v) {
        String s = v.getClass().getSimpleName();
        try {
            s += "/" + v.getResources().getResourceEntryName(v.getId());
        } catch (Throwable t) {
            s += "/" + v.getId();
        }
        return s + "@" + Integer.toHexString(System.identityHashCode(v));
    }

    private static boolean isBlankWhiteBmp(android.graphics.Bitmap b) {
        if (b == null || b.getWidth() < 8 || b.getHeight() < 8) return false;
        return isBlankWhite(new android.graphics.drawable.BitmapDrawable(b));
    }

    private static boolean isBlankWhite(android.graphics.drawable.Drawable d) {
        try {
            if (isOurCover(d)) return false;
            if (!(d instanceof android.graphics.drawable.BitmapDrawable)) return false;
            android.graphics.Bitmap b = ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
            if (b == null || b.getWidth() < 8 || b.getHeight() < 8) return false;
            int w = b.getWidth(), h = b.getHeight();
            int[][] pts = {{w / 10, h / 10}, {w * 9 / 10, h / 10},
                    {w / 10, h * 9 / 10}, {w * 9 / 10, h * 9 / 10},
                    {w / 2, h / 12}, {w / 2, h * 11 / 12}, {w / 12, h / 2}, {w * 11 / 12, h / 2}};
            for (int[] pt : pts) {
                int c = b.getPixel(pt[0], pt[1]);
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, bl = c & 0xFF;
                if (r < 235 || g < 235 || bl < 235) return false;
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void log(String s) {
        try {
            File t = new File(LOG);
            if (t.exists() && t.length() > 65536) return;
            FileOutputStream fo = new FileOutputStream(t, true);
            try {
                fo.write((s + "\n").getBytes("UTF-8"));
            } finally {
                fo.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
