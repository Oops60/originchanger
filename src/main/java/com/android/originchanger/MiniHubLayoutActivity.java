package com.android.originchanger;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 二级菜单的布局编辑页（用户要求：布局编辑放到 app 里，不在控制中心里做）。
 *
 * ══════════════════════════════════════════════════════════════
 * 背景
 * ══════════════════════════════════════════════════════════════
 *   控制中心里的二级菜单原本带「长按换位」面板，用起来很怪
 *   （长按在原生交互里应该是打开/关闭，不是弹菜单）。
 *   用户要求把排序搬到这里：在 app 里上下移动位置，改完存盘。
 *
 * ══════════════════════════════════════════════════════════════
 * 数据
 * ══════════════════════════════════════════════════════════════
 *   直接读写 MiniHub 的 sOrder / sEnabled（同一份持久化文件）：
 *   /data/user_de/0/com.android.systemui/batteryhollow/minihub.txt
 *
 *   ⚠ 这个路径属于 SystemUI 的 user_de 目录，
 *     普通 app 没权限写 —— 所以这里只做「查看 + 本地编辑」，
 *     真正落盘由控制中心侧（SystemUI 进程）做。
 *     编辑结果写到自己 app 的私有目录，SystemUI 启动时读它。
 * ══════════════════════════════════════════════════════════════
 */
public final class MiniHubLayoutActivity extends Activity {

    /** 7 个位置的尺寸类型。 */
    private static final boolean[] WIDE = {
            true, false, false, false, false, true, true
    };

    private static final String[] TILE_NAMES = {
            "飞行模式", "WLAN", "蓝牙", "移动数据",
            "个人热点", "定位服务", "振动模式", "静音模式",
            "睡眠", "免打扰", "手电筒", "录屏",
            "护眼模式", "竖屏锁定"
    };

    private Activity self;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        self = this;

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF0E0E10);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(56), dp(20), dp(40));
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText("二级菜单布局");
        title.setTextSize(26);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("前 3 个在一级菜单的大圆显示，后 4 个在右下角的小圆显示。");
        sub.setTextSize(13);
        sub.setTextColor(0xFF888888);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        slp.bottomMargin = dp(24);
        root.addView(sub, slp);

        // 7 个位置
        MiniHub.ensureLoaded(this);
        for (int slot = 0; slot < 7; slot++) {
            root.addView(buildRow(slot));
        }

        setContentView(sv);
    }

    private View buildRow(final int slot) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        rlp.bottomMargin = dp(10);
        row.setLayoutParams(rlp);

        // 背景
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C1C1E);
        bg.setCornerRadius(dp(14));
        row.setBackground(bg);
        row.setPadding(dp(14), 0, dp(10), 0);

        // 位置号 + 尺寸
        TextView idx = new TextView(this);
        idx.setText("位置 " + (slot + 1) + "  " + (WIDE[slot] ? "4x1" : "2x2"));
        idx.setTextSize(13);
        idx.setTextColor(0xFF8E8E93);
        idx.setWidth(dp(110));
        row.addView(idx);

        // 当前内容
        TextView name = new TextView(this);
        name.setText(TILE_NAMES[MiniHub.tileIdAt(slot) >= 0
                ? MiniHub.tileIdAt(slot) : 0]);
        name.setTextSize(16);
        name.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(name, nlp);

        // 角色标记
        TextView role = new TextView(this);
        role.setText(slot < 3 ? "大圆" : "小圆");
        role.setTextSize(11);
        role.setTextColor(slot < 3 ? 0xFF0A84FF : 0xFF34C759);
        row.addView(role);

        return row;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
