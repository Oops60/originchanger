package com.android.originchanger;

import android.app.Dialog;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 音量键弹出的音量条（按音量键时右侧那个胶囊，SystemUIPlugin 的 VivoVolumeDialogImpl$BriefDialog）。
 *
 * 目标外观（对照 iOS 参考图，1440×3168）：
 *   参考胶囊：宽 173 px、高 546 px、顶边 y=838（水平位置不动，仍在屏幕右侧）
 *   原生胶囊：宽 160 px（40dp）、高 592 px（148dp）、顶边 y=740
 *
 * 反编译实证（VivoVolumeDialogImpl.java）：
 *   · BriefDialog 构造器把 vivo_volume_row_width_new / vivo_volume_row_height_new 读成
 *     实例字段 mWidthFrom / mHeightFrom；之后 slider.resize(mWidthFrom, mHeightFrom) 是
 *     胶囊尺寸的唯一来源（resize 里面直接改 LayoutParams）。
 *   · 胶囊在 vivo_volume_seekbar_frame（高 704，padding 上下各 56）里 layout_gravity="center"，
 *     所以高度从 592 缩到 546 时，胶囊顶边会在槽内下移 (592-546)/2 = 23 px。
 *   · 窗口 y = BaseDialog.getWindowYForPortrait() → VivoVolumeDialogImpl.mBriefDialogTopset
 *     （vivo_volume_offset_top_new = 125dp = 500 px）。实测窗口顶 500 → 胶囊顶 740，
 *     内部偏移 = 240 px（= 88 对话框上边距 + 60 标题上边距 + 64 标题行 + (-28) 框上边距 + 56 框上内边距）。
 *
 * 做法：
 *   1) 钩 BriefDialog 构造器（proceed 之后），反射改 mWidthFrom / mHeightFrom。
 *   2) 同一个对象上按 R.id 把按 vivo_volume_row_width_new 量出来的静音圆按钮/容器同步到 173。
 *   3) 钩 BaseDialog.getWindowYForPortrait()：只对 BriefDialog 实例 +75 px（窗口 500 → 575），
 *      最终胶囊顶 = 575 + 263 = 838，底 = 1384（参考图 838~1383）。
 *
 * ExpandableDialog 也是 BaseDialog 子类，用 instanceof BriefDialog 排除，不影响展开面板。
 * 全部 try/catch + chain.proceed()，非破坏。
 */
final class VolumeBriefStyle {

    private static final String TAG = "VolumeHud";

    private static final String CLS_IMPL = "com.vivo.systemuiplugin.systemui.volume.VivoVolumeDialogImpl";
    private static final String CLS_BASE = CLS_IMPL + "$BaseDialog";
    private static final String CLS_BRIEF = CLS_IMPL + "$BriefDialog";
    private static final String CLS_R_ID = "com.vivo.systemuiplugin.R$id";

    /** 胶囊宽（原 160） */
    private static final int ROW_W = 173;
    /** 胶囊高（原 592） */
    private static final int ROW_H = 546;
    /** 窗口下移量（原 attr.y=500 → 575） */
    private static final int TOP_DELTA = 75;

    private VolumeBriefStyle() {
    }

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            final Class<?> brief = Class.forName(CLS_BRIEF, false, pluginCl);
            final Class<?> base = Class.forName(CLS_BASE, false, pluginCl);

            // R$id 字段（插件 R 类，纯 int）
            Class<?> rId = null;
            try {
                rId = Class.forName(CLS_R_ID, false, pluginCl);
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "VolumeBriefStyle: R$id not found: " + t);
            }
            final int idRingerFrame = rId == null ? 0 : intField(rId, "ringer_icon_frame");
            final int idRingBg = rId == null ? 0 : intField(rId, "bottom_ring_icon_bg");
            final int idRingContainer = rId == null ? 0 : intField(rId, "ringer_icon_container");
            final int idVolumeDialog = rId == null ? 0 : intField(rId, "volume_dialog");

            final Field fW = brief.getDeclaredField("mWidthFrom");
            final Field fH = brief.getDeclaredField("mHeightFrom");
            fW.setAccessible(true);
            fH.setAccessible(true);

            // 1) + 2) BriefDialog 构造完成后改尺寸
            int ctors = 0;
            for (final Constructor<?> ctor : brief.getDeclaredConstructors()) {
                try {
                    xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                if (self instanceof Dialog) {
                                    tuneBrief((Dialog) self, fW, fH,
                                            idRingerFrame, idRingBg, idRingContainer, idVolumeDialog,
                                            sink);
                                }
                            } catch (Throwable t) {
                                sink.log(Log.WARN, TAG, "VolumeBriefStyle tune failed: " + t);
                            }
                            return r;
                        }
                    });
                    ctors++;
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "VolumeBriefStyle ctor hook skip: " + t);
                }
            }

            // 3) 窗口 y 偏移：只对 BriefDialog 生效
            final Method gy = base.getDeclaredMethod("getWindowYForPortrait");
            xposed.hook(gy).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object v = chain.proceed();
                    try {
                        if (v instanceof Integer && brief.isInstance(chain.getThisObject())) {
                            return Integer.valueOf(((Integer) v).intValue() + TOP_DELTA);
                        }
                    } catch (Throwable ignored) {
                    }
                    return v;
                }
            });

            mark("installed");
            sink.log(Log.INFO, TAG, "VolumeBriefStyle installed: w=" + ROW_W + " h=" + ROW_H
                    + " dy=" + TOP_DELTA + " ctors=" + ctors);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "VolumeBriefStyle install skip: " + t);
        }
    }

    /** BriefDialog 构造完成：改字段 + 同步静音圆按钮尺寸 */
    private static void tuneBrief(Dialog d, Field fW, Field fH,
                                  int idRingerFrame, int idRingBg, int idRingContainer,
                                  int idVolumeDialog, CcBigCardCorner.LogSink sink) {
        try {
            fW.setInt(d, ROW_W);
            fH.setInt(d, ROW_H);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "VolumeBriefStyle setFields failed: " + t);
        }
        try {
            View ringFrame = idRingerFrame == 0 ? null : d.findViewById(idRingerFrame);
            if (ringFrame != null) {
                ringFrame.setMinimumWidth(ROW_W);
                ringFrame.setMinimumHeight(ROW_W);
            }
            resizeSquare(idRingBg == 0 ? null : d.findViewById(idRingBg), ROW_W);
            resizeSquare(idRingContainer == 0 ? null : d.findViewById(idRingContainer), ROW_W);
            View vd = idVolumeDialog == 0 ? null : d.findViewById(idVolumeDialog);
            if (vd != null) vd.setMinimumWidth(ROW_W);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "VolumeBriefStyle views failed: " + t);
        }
        mark("tuned");
    }

    private static void resizeSquare(View v, int size) {
        if (v == null) return;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp == null) return;
        lp.width = size;
        lp.height = size;
        v.setLayoutParams(lp);
    }

    private static int intField(Class<?> cls, String name) {
        try {
            Field f = cls.getField(name);
            return f.getInt(null);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "volhud." + suffix + ".mark");
            if (!f.exists()) {
                java.io.FileWriter w = new java.io.FileWriter(f);
                w.write("w=" + ROW_W + " h=" + ROW_H + " dy=" + TOP_DELTA);
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
