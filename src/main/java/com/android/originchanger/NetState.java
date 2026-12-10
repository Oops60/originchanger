package com.android.originchanger;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 状态栏「蜂窝类型占位」的状态源。
 *
 * iOS 规则（用户需求）：
 *   · 没有在用 Wi-Fi 时，Wi-Fi 图标的位置由 5G / 4G / 5GA 标识占位
 *   · 连上 Wi-Fi 后，这个标识隐藏（位置让回给 Wi-Fi 图标）
 *
 * 两个输入：
 *   1) Wi-Fi 是否在用 —— ConnectivityManager 里是否存在已连上的 Wi-Fi 网络
 *   2) 流量卡的网络制式 —— 读 vivo 自己的结果：
 *      MobileIconBinder 每次更新都会执行
 *          networkTypeView.setImageResource(state.dataTypeId)
 *          networkTypeView.setVisibility(state.dataTypeViewVisibility)
 *      这里的 networkTypeView 就是状态栏里的 @id/mobile_type（5G/4G/5GA 图标）。
 *      我们挂 setImageResource，按 view id 认出它，把资源 id 换算成文字。
 *      制式为空（Wi-Fi 在用 / 没有数据连接）时 vivo 会把它设为 GONE，这也是
 *      「该不该显示」的第二重真值。
 *
 * 为什么要自己算文字：vivo 的 mobile_type 在**条形左边**，而 iOS 的 5G 在条形右边
 * （Wi-Fi 图标该在的位置）。所以 vivo 那张图必须收起来，由我们按 iOS 位置重画，
 * 但"显示什么、显不显示"仍然以 vivo 的真值为准。
 */
final class NetState {

    private static final String TAG = "BatteryHollow";

    interface Listener {
        void onNetStateChanged();
    }

    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    /** mobile_type ImageView -> 最近一次设置的类型图资源 id
     *  ⚠ 弱键：状态栏视图树重建频繁，强键会把旧树钉在堆上（2026-11-04 内存审计） */
    private static final Map<View, Integer> TYPE_ICONS = new java.util.WeakHashMap<>();
    /** 资源 id -> 文字（"5G"/"4G"/"5GA"…），解析失败缓存空串 */
    private static final Map<Integer, String> RES_TEXT = new HashMap<>();
    /** 资源 id -> 是否就是 mobile_type（id 解析失败时按名字兜底，结果缓存） */
    private static final Map<Integer, Boolean> ID_CACHE = new HashMap<>();

    /** 是否正在使用 Wi-Fi */
    private static volatile boolean wifiOn = false;
    /** vivo 从没给过类型图时的兜底（直接问 TelephonyManager） */
    private static volatile String fallbackText;
    private static long fallbackAt;
    /** 异步兜底至少成功回传一次 UI（哪怕结果仍是 null，也要给一次重画机会） */
    private static volatile boolean fallbackNotified;
    /** 同步快查：getDataNetworkType（2s 缓存，不经过 isDataEnabled 门槛） */
    private static volatile String quickText;
    private static volatile long quickAt;

    private static volatile boolean started;
    private static volatile Context appCtx;
    private static int idMobileType;

    /**
     * 回调统一回主线程。
     *
     * ConnectivityManager.NetworkCallback 的回调跑在 **binder 线程**，而监听者
     * 要改 View（setImageDrawable / setLayoutParams）。以前直接在回调线程里刷，
     * 等于跨线程操作视图 —— 轻则图标错乱，重则 SystemUI 抛
     * CalledFromWrongThreadException 进崩溃循环。这里统一 post 到主线程，
     * 并且 16ms 内合并多次通知，避免抖动时反复重排。
     */
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable NOTIFY = new Runnable() {
        @Override
        public void run() {
            dispatch();
        }
    };

    /** 制式兜底要问 TelephonyManager（binder），绝不放在 UI 线程上做 */
    private static final ExecutorService NET = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BatteryHollow-net");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean FALLBACK_BUSY = new AtomicBoolean();

    /** 默认数据卡 subId 的短缓存（binder 调用，2 秒内复用） */
    private static volatile int dataSubCached = -2;
    private static volatile long dataSubAt;

    private NetState() {}

    /* ---------------- 对外 ---------------- */

    /**
     * 当前应该显示的类型文字；null = 不显示（Wi-Fi 在用 / 无数据）。
     *
     * ⚠ 2026-11-04 真机 dump 取证（sui_dump_off.txt:4752/6302）：关掉 Wi-Fi 后
     * vivo 只把 ModernStatusBarWifiView 设成 INVISIBLE，**布局宽度仍是 71px**。
     * 这个槽位就是我们的 5G 该待的地方；label==null 时它会变成一条纯空白，
     * 用户看到的就是「信号和 WiFi 之间的大空隙」。所以只要不是 Wi-Fi 在用，
     * 这里就必须给出字样：真值链全断也要兜底，不能返回 null。
     * 安全性：只有存在可见的信号 ImageView 时调用方才会用到 label（即有 SIM
     * 有蜂窝信号），不存在「没插卡却凭空冒出 5G」的情况。
     */
    static String label() {
        if (wifiOn) return null;

        String t = activeTypeText();
        if (t == null) t = fallbackLabel();
        if (t == null) t = quickType();
        // 最后兜底：宁可短暂显示 5G，也不留那条 71px 空洞（用户明确要 5G 出现）。
        // 真值链恢复后下一轮刷新会自动改成真实制式（4G/LTE…）。
        if (t == null) t = "5G";
        return t;
    }

    /** 排查用：一条日志看清 5G 链路到底断在哪 */
    static String diagnose() {
        int n;
        synchronized (TYPE_ICONS) { n = TYPE_ICONS.size(); }
        return "wifiOn=" + wifiOn + " typeIcons=" + n
                + " fallback=" + fallbackText + " quick=" + quickText
                + " dataSub=" + dataSubCached;
    }

    static boolean wifiOn() {
        return wifiOn;
    }

    static void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) LISTENERS.add(l);
    }

    static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    static void ensureStarted(Context ctx) {
        if (started) return;
        synchronized (NetState.class) {
            if (started) return;
            started = true;
            Context app = ctx.getApplicationContext();
            appCtx = app;
            idMobileType = resolveId(app, "mobile_type");
            watchWifi(app);
        }
    }

    /**
     * vivo 设置 mobile_type 图标时被调用（来自 ImageView.setImageResource 的 hook）。
     * 这里只记录 + 把 vivo 那张图「隐形」，不改变它的 visibility，
     * 因为 visibility 正是 vivo 表达的「此刻该不该显示类型」。
     */
    static void onTypeIcon(ImageView iv, int resId) {
        if (iv == null) return;
        synchronized (TYPE_ICONS) {
            TYPE_ICONS.put(iv, resId);
        }
        // 只收得起「能识别成 5G/4G/5GA…」的那张。
        // 识别不了就保持原样，宁可位置不对也不要整块消失。
        if (textOf(iv.getResources(), resId) != null) {
            hideOwnLabel(iv);
        }
        notifyChanged();
    }

    /* ---------------- 内部 ---------------- */

    /** 把 vivo 自带的类型图标隐形：alpha=0 + 宽高=0（保留 visibility 供判断） */
    private static void hideOwnLabel(ImageView iv) {
        try {
            if (iv.getAlpha() != 0f) iv.setAlpha(0f);

            ViewGroup.LayoutParams lp = iv.getLayoutParams();
            if (lp != null && (lp.width != 0 || lp.height != 0)) {
                lp.width = 0;
                lp.height = 0;
                iv.setLayoutParams(lp);
            }
            // AOSP 布局里它外面还有一层 mobile_type_container（带 margin），一起收掉
            View parent = (View) iv.getParent();
            if (parent != null && parent.getId() == idTypeContainer(iv.getContext())) {
                ViewGroup.LayoutParams plp = parent.getLayoutParams();
                if (plp != null && (plp.width != 0 || plp.height != 0)) {
                    plp.width = 0;
                    plp.height = 0;
                    parent.setLayoutParams(plp);
                }
                parent.setAlpha(0f);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 遍历已记录的 mobile_type，优先取流量卡（subId == 默认数据卡）那个 */
    private static String activeTypeText() {
        List<View> stale = null;
        String found = null;
        Integer dataSub = dataSubId();
        synchronized (TYPE_ICONS) {
            for (Map.Entry<View, Integer> e : TYPE_ICONS.entrySet()) {
                View v = e.getKey();
                if (!v.isAttachedToWindow()) {
                    if (stale == null) stale = new ArrayList<>();
                    stale.add(v);
                    continue;
                }
                if (v.getVisibility() != View.VISIBLE) continue;
                String t = textOf(v.getResources(), e.getValue());
                if (t == null) continue;
                if (dataSub != null && dataSub == subIdOf(v)) return t;   // 流量卡，直接用
                found = t;
            }
            if (stale != null) {
                for (View v : stale) TYPE_ICONS.remove(v);
            }
        }
        return found;
    }

    /** 默认数据卡的 subId；取不到返回 null。2 秒缓存，避免每次刷新都走 binder */
    private static Integer dataSubId() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - dataSubAt > 2000L) {
            dataSubAt = now;
            try {
                int sub = SubscriptionManager.getDefaultDataSubscriptionId();
                dataSubCached = (sub == SubscriptionManager.INVALID_SUBSCRIPTION_ID) ? -1 : sub;
            } catch (Throwable t) {
                dataSubCached = -1;
            }
        }
        return dataSubCached >= 0 ? dataSubCached : null;
    }

    /** 该 view 所属 ModernStatusBarMobileView 的 subId（vivo 里是 public 字段） */
    private static int subIdOf(View v) {
        View mobile = findAncestor(v, "ModernStatusBarMobileView", 6);
        if (mobile == null) return -1;
        try {
            java.lang.reflect.Field f = mobile.getClass().getField("subId");
            Object o = f.get(mobile);
            return (o instanceof Integer) ? (Integer) o : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static View findAncestor(View v, String name, int maxDepth) {
        View cur = v;
        for (int i = 0; i < maxDepth && cur != null; i++) {
            if (cur.getClass().getName().contains(name)) return cur;
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return null;
    }

    /** 资源 id -> 文字，按名字判断（vivo_ic_5g_a_mobiledata / vivo_ic_4g_plus_mobiledata …） */
    private static String textOf(android.content.res.Resources res, int resId) {
        if (resId == 0) return null;
        synchronized (RES_TEXT) {
            if (RES_TEXT.containsKey(resId)) {
                String v = RES_TEXT.get(resId);
                return (v == null || v.isEmpty()) ? null : v;
            }
            String text = parseName(nameOf(res, resId));
            RES_TEXT.put(resId, text == null ? "" : text);
            return text;
        }
    }

    private static String nameOf(android.content.res.Resources res, int resId) {
        try {
            return res.getResourceEntryName(resId);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 资源名 -> 显示文字。注意 5g_a 必须先于 5g 判断 */
    static String parseName(String name) {
        if (name == null) return null;
        String n = name.toLowerCase();
        if (n.contains("5g_a") || n.contains("5ga")) return "5GA";
        if (n.contains("5g_plus") || n.contains("5gplus")) return "5G+";
        if (n.contains("5g_e")) return "5GE";
        if (n.contains("5g")) return "5G";
        if (n.contains("4g_plus") || n.contains("4gplus")) return "4G+";
        if (n.contains("4g")) return "4G";
        if (n.contains("3g")) return "3G";
        if (n.contains("2g")) return "2G";
        if (n.contains("lte")) return "LTE";
        return null;
    }

    /**
     * 兜底：vivo 那条链路一次都没触发时（换了版本/类名），直接问流量卡。
     * 只有 5G/4G/3G/2G，没有 5GA（5GA 需要 TelephonyDisplayInfo，公开 API 拿不到）。
     */
    private static String fallbackLabel() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - fallbackAt >= 3000L && FALLBACK_BUSY.compareAndSet(false, true)) {
            fallbackAt = now;
            final Context ctx = appCtx;
            if (ctx == null) {
                FALLBACK_BUSY.set(false);
            } else {
                NET.execute(() -> {
                    try {
                        refreshFallback(ctx);
                    } catch (Throwable t) {
                        Log.w(TAG, "fallback network type failed: " + t);
                    } finally {
                        FALLBACK_BUSY.set(false);
                    }
                });
            }
        }
        // 先返回上一次结果，异步刷新完再通知重画 —— UI 线程永不阻塞在电话服务上
        return fallbackText;
    }

    private static void refreshFallback(Context ctx) {
        String t = null;
        int sub = SubscriptionManager.INVALID_SUBSCRIPTION_ID;
        try {
            sub = SubscriptionManager.getDefaultDataSubscriptionId();
        } catch (Throwable ignored) {
        }
        TelephonyManager tm = (TelephonyManager)
                ctx.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm != null) {
            TelephonyManager data = (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID)
                    ? tm.createForSubscriptionId(sub) : tm;
            // 不再套 isDataEnabled()：它对 SystemUI 常因权限/ROM 差异返回 false，
            // 把整个兜底掐死。getDataNetworkType() 在无数据时本就返回 UNKNOWN，
            // mapNetworkType 会给出 null，语义已经足够。
            t = mapNetworkType(data.getDataNetworkType());
        }
        String old = fallbackText;
        fallbackText = t;
        boolean changed = (old == null) ? (t != null) : !old.equals(t);
        // 以前只在「值变化」时通知：t 一直为 null 就永远不通知，UI 再也不会重画，
        // 5G 链路就此永久沉默（关 Wi-Fi 后 5G 不出现的直接原因之一）。
        if (changed || !fallbackNotified) {
            fallbackNotified = true;
            notifyChanged();
        }
    }

    /**
     * 同步快查制式。与 fallbackLabel 的区别：
     *   · 不套 isDataEnabled() 门槛（部分 ROM 上它对 SystemUI 返回 false，
     *     于是整个兜底被掐死）；getDataNetworkType() 在无数据时自己会返回 UNKNOWN。
     *   · 只在主线程上做一次轻量 binder，2 秒内复用，不会每 400ms 重申都打一次。
     */
    private static String quickType() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - quickAt < 2000L && quickText != null) return quickText;
        quickAt = now;
        try {
            Context ctx = appCtx;
            TelephonyManager tm = ctx == null ? null : (TelephonyManager)
                    ctx.getSystemService(Context.TELEPHONY_SERVICE);
            quickText = tm == null ? null : mapNetworkType(tm.getDataNetworkType());
        } catch (Throwable t) {
            quickText = null;
        }
        return quickText;
    }

    private static String mapNetworkType(int type) {
        switch (type) {
            case TelephonyManager.NETWORK_TYPE_NR:
                return "5G";
            case TelephonyManager.NETWORK_TYPE_LTE:
                return "4G";
            case TelephonyManager.NETWORK_TYPE_HSPAP:
            case TelephonyManager.NETWORK_TYPE_HSPA:
            case TelephonyManager.NETWORK_TYPE_HSDPA:
            case TelephonyManager.NETWORK_TYPE_HSUPA:
            case TelephonyManager.NETWORK_TYPE_UMTS:
            case TelephonyManager.NETWORK_TYPE_EVDO_A:
            case TelephonyManager.NETWORK_TYPE_EVDO_B:
                return "3G";
            case TelephonyManager.NETWORK_TYPE_EDGE:
            case TelephonyManager.NETWORK_TYPE_GPRS:
            case TelephonyManager.NETWORK_TYPE_GSM:
            case TelephonyManager.NETWORK_TYPE_CDMA:
                return "2G";
            default:
                return null;
        }
    }

    /* ---------------- Wi-Fi 状态 ---------------- */

    private static void watchWifi(Context ctx) {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;

            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();

            cm.registerNetworkCallback(req, new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    wifiOn = true;
                    notifyChanged();
                }

                @Override
                public void onLost(Network network) {
                    wifiOn = false;
                    notifyChanged();
                }

                @Override
                public void onUnavailable() {
                    wifiOn = false;
                    notifyChanged();
                }
            });
            Log.i(TAG, "wifi callback registered");
        } catch (Throwable t) {
            Log.w(TAG, "watchWifi failed: " + t);
        }
    }

    /* ---------------- 杂项 ---------------- */

    private static volatile int cachedTypeContainer;

    /** mobile_type_container 的 id（缓存，避免每条更新都查一次资源表） */
    private static int idTypeContainer(Context ctx) {
        int id = cachedTypeContainer;
        if (id != 0) return id;
        id = resolveId(ctx, "mobile_type_container");
        cachedTypeContainer = id;
        return id;
    }

    private static int resolveId(Context ctx, String name) {
        try {
            return ctx.getResources().getIdentifier(name, "id", "com.android.systemui");
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void notifyChanged() {
        if (LISTENERS.isEmpty()) return;
        MAIN.removeCallbacks(NOTIFY);
        MAIN.postDelayed(NOTIFY, 16L);
    }

    private static void dispatch() {
        for (Listener l : LISTENERS) {
            try {
                l.onNetStateChanged();
            } catch (Throwable t) {
                Log.w(TAG, "listener failed: " + t);
            }
        }
    }

    static boolean isMobileTypeId(int id) {
        if (id == 0) return false;
        if (idMobileType != 0) return id == idMobileType;

        // 资源 id 没解析出来时按名字兜底（换 ROM / getIdentifier 失败）
        Context ctx = appCtx;
        if (ctx == null) return false;
        synchronized (ID_CACHE) {
            Boolean known = ID_CACHE.get(id);
            if (known == null) {
                String name = null;
                try {
                    name = ctx.getResources().getResourceEntryName(id);
                } catch (Throwable ignored) {
                }
                known = "mobile_type".equals(name);
                ID_CACHE.put(id, known);
                if (known) idMobileType = id;
            }
            return known;
        }
    }
}
