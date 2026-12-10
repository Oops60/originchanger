package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewParent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 隐藏**状态栏**的实时网速，控制中心（QS）那份必须保留。
 *
 * 为什么不能"见到 VivoNetworkSpeedView 就藏"（2026-11-04 教训）：
 *   IconManager 是抽象基类，状态栏用 DarkIconManager、控制中心用 TintedIconManager，
 *   **两处都会 inflate 出各自的 VivoNetworkSpeedView 并调用 setIconManagerID**。
 *   上一版把所有命中实例都藏了，结果状态栏干净了，但控制中心也一起没了。
 *
 * 判别依据（两级）：
 *   1) view.mIconManagerID（setIconManagerID 的实现就是 iput-object）。smali 取证到的取值：
 *        控制中心（合并版）  MERGE_VIVO_QS_STATUS_CONTAINER_LEFT/RIGHT/RIGHT_EXTRA
 *        控制中心（分离版）  Independent_Vivo_Split_Qs_Status_Container_*（splitQsStatusBar 包）
 *      两者都含 "QS"/"Qs"；状态栏的分类名不含 QS。
 *   2) 父链兜底：向上找容器类名，先撞 PhoneStatusBarView -> 状态栏；先撞 QS 容器 -> 控制中心。
 *   判不出来时按状态栏处理（优先保证状态栏不显示网速）。
 *
 * 命中判定不再依赖 setIconManagerID 的调用时序：直接在 View.measure（final）里用
 *   self.getClass() == SPEED_CLS 做引用比较（比字符串比较快得多），
 *   避免"先 measure 后 setId"时漏判。
 *
 * 隐藏手法：不 GONE、不 removeView（vivo 容器会按原布局留占位），而是保持 VISIBLE、
 *   在 measure 跑完后把 measured 尺寸改写成 0x0。
 *   注意不能钩 View.onMeasure —— VivoNetworkSpeedView 继承 FrameLayout 且重写了 onMeasure，
 *   钩基类 onMeasure 不会触发（实机验证过：网速反而完整显示）。
 */
final class SpeedHider {

    private static final String TAG = "BH-Speed";
    private static final String CLS_SPEED =
            "com.vivo.systemui.statusbar.network.VivoNetworkSpeedView";

    private static final int UNDECIDED = 0;
    private static final int HIDE = 1;      // 状态栏那份 -> 归零
    private static final int EXEMPT = 2;    // 控制中心那份 -> 原样放行

    /** 弱引用键：视图被回收即自动失效，不会泄漏 */
    private static final WeakHashMap<View, Integer> SPEED_VIEWS = new WeakHashMap<>();

    /** setMeasuredDimension 是 protected，跨包需反射；只解析一次，避免 measure 热路径反复查找 */
    private static final Method SET_MEASURED = findSetMeasured();
    /** mIconManagerID 字段（setIconManagerID 写入的就是它） */
    private static Field F_ID = null;
    /** 目标类，measure 热路径用引用比较命中 */
    private static Class<?> SPEED_CLS = null;

    /** 取证日志限流，避免 measure 热路径刷爆 logcat */
    private static final AtomicInteger DBG = new AtomicInteger(0);

    private static Method findSetMeasured() {
        try {
            Method m = View.class.getDeclaredMethod("setMeasuredDimension", int.class, int.class);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Field findField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 直接写 logcat（module.log 走框架通道，logcat 里看不到），仅用于取证 */
    private static void dbg(String msg) {
        if (DBG.getAndIncrement() < 6) Log.i("BHSpeed", msg);
    }

    private SpeedHider() {}

    static void install(XposedModule module, ClassLoader cl, final SignalStyler.LogSink sink) {
        try {
            Class<?> speedCls = Class.forName(CLS_SPEED, false, cl);
            SPEED_CLS = speedCls;
            F_ID = findField(speedCls, "mIconManagerID");
            dbg("install: cls=" + speedCls.getName()
                    + " mIconManagerID=" + (F_ID != null)
                    + " setMeasured=" + (SET_MEASURED != null));

            // 1) 记录候选实例（状态栏 + 控制中心都会命中）
            Method mSetId = speedCls.getDeclaredMethod("setIconManagerID", String.class);
            module.hook(mSetId).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    if (self instanceof View) {
                        synchronized (SPEED_VIEWS) {
                            if (!SPEED_VIEWS.containsKey(self)) {
                                SPEED_VIEWS.put((View) self, UNDECIDED);
                            }
                        }
                    }
                    return chain.proceed();
                }
            });

            // 2) measure 后在需要隐藏的实例上把尺寸改写成 0x0
            Method mMeasure = View.class.getDeclaredMethod("measure", int.class, int.class);
            module.hook(mMeasure).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    if (!(self instanceof View)) return chain.proceed();
                    View v = (View) self;
                    // 类引用比较命中目标类（热路径只多一次引用比较，几乎零成本）
                    boolean target = v.getClass() == SPEED_CLS;
                    Integer st = null;
                    synchronized (SPEED_VIEWS) {
                        st = SPEED_VIEWS.get(v);
                    }
                    if (!target && st == null) return chain.proceed();
                    if (st == null) st = UNDECIDED;
                    if (st == UNDECIDED) {
                        int decided = decide(v) ? HIDE : EXEMPT;
                        synchronized (SPEED_VIEWS) {
                            SPEED_VIEWS.put(v, decided);
                        }
                        st = decided;
                        dbg((decided == HIDE ? "HIDE" : "EXEMPT")
                                + " id=" + idOf(v) + " parents=" + parents(v));
                    }
                    chain.proceed();
                    if (st == HIDE) {
                        try {
                            if (SET_MEASURED != null) SET_MEASURED.invoke(self, 0, 0);
                        } catch (Throwable ignored) {
                        }
                    }
                    return null;
                }
            });

            sink.log(Log.INFO, TAG,
                    "hooked VivoNetworkSpeedView.setIconManagerID + View.measure (status-bar only)");
        } catch (Throwable t) {
            Log.e("BHSpeed", "install FAILED: " + t, t);
            sink.log(Log.WARN, TAG, "speed hider skip: " + t);
        }
    }

    /** true = 状态栏那份（要隐藏）；false = 控制中心那份（放行） */
    private static boolean decide(View v) {
        String id = idOf(v);
        if (id != null) {
            String low = id.toLowerCase(java.util.Locale.ROOT);
            if (low.contains("qs")) return false;     // MERGE_VIVO_QS_... / Split_Qs_...
        }
        // 父链兜底：先撞到状态栏根视图 -> 状态栏；先撞到 QS 容器 -> 控制中心
        ViewParent p = v.getParent();
        int depth = 0;
        while (p != null && depth++ < 40) {
            if (p instanceof View) {
                String low = p.getClass().getName().toLowerCase(java.util.Locale.ROOT);
                if (low.contains("phonestatusbarview")) return true;
                if (low.contains(".qs.") || low.contains("qsstatuscontainer")
                        || low.contains("shadeheader") || low.contains("quickstatusbarheader")
                        || low.contains("vivoqs") || low.contains("splitqs")) {
                    return false;
                }
            }
            p = p.getParent();
        }
        return true;   // 判不出来时按状态栏处理：优先保证状态栏不显示网速
    }

    private static String idOf(Object v) {
        try {
            if (F_ID != null) {
                Object o = F_ID.get(v);
                if (o instanceof String) return (String) o;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 取证用：打印父链前几层类名 */
    private static String parents(View v) {
        StringBuilder sb = new StringBuilder();
        ViewParent p = v.getParent();
        int n = 0;
        while (p != null && n++ < 7) {
            if (p instanceof View) {
                sb.append(((View) p).getClass().getSimpleName()).append('<');
            }
            p = p.getParent();
        }
        return sb.toString();
    }
}
