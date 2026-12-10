package com.android.originchanger;

import android.app.Activity;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 手机端「自愈」入口：打开 App 即自动执行，不需要点任何按钮、不需要 USB / 电脑。
 *
 * 注意：模块没被框架注入时 BatteryHollowModule 根本不会运行，所以自愈逻辑放在
 * 这个普通 Activity 里（它是独立 app 进程，只要有 root 就能修框架）。
 * 核心流程见 {@link SelfHeal}；开机 / 覆盖安装 / 定时触发见 {@link BootReceiver}。
 */
public final class RepairActivity extends Activity {

    private TextView statusView;
    private TextView logView;
    private final StringBuilder shown = new StringBuilder();
    private volatile boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("镂空电池 · 自愈");
        title.setTextSize(20f);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setText("自愈已停用");
        statusView.setTextSize(15f);
        statusView.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(statusView);

        TextView hint = new TextView(this);
        hint.setText("v20 起自愈功能整体移除。\n\n"
                + "原因：旧版自愈会 kill -9 zygote64 重建 framework（等于把手机重启一遍），"
                + "并在 2 分钟内起几十个 su 轮询进程，导致内存暴涨、持续发热，"
                + "而布局问题从未真正修好。\n\n"
                + "现在本模块只做状态栏图标样式渲染（电池 / 信号 / WiFi + 内收），"
                + "不再改动框架、不再重启任何进程。");
        hint.setTextSize(12f);
        hint.setPadding(0, 0, 0, pad / 2);
        root.addView(hint);

        Button again = new Button(this);
        again.setText("重新自检 / 原地修复（已停用）");
        again.setAllCaps(false);
        again.setEnabled(false);
        again.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { start(); }
        });
        root.addView(again);

        logView = new TextView(this);
        logView.setTextSize(11f);
        logView.setTextIsSelectable(true);
        logView.setMovementMethod(new ScrollingMovementMethod());
        ScrollView sv = new ScrollView(this);
        sv.addView(logView);
        root.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        // 打开就跑，用户零操作
        // ⚠⚠ 2026-11-13：不再自动执行自愈（打开 App 也不跑）。
        // 只显示上面的停用说明，避免误触发 kill zygote / 高频 su 轮询。
    }

    private void start() {
        if (busy) { line("正在执行，稍等…"); return; }
        busy = true;
        synchronized (shown) { shown.setLength(0); }
        setStatus("运行中：自动检测并修复…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    SelfHeal.run(RepairActivity.this, new SelfHeal.Sink() {
                        @Override public void line(String s) { RepairActivity.this.line(s); }
                    }, false);
                    setStatus("完成 · 看下方结论（报告已存到 Download）");
                } catch (Throwable t) {
                    line("[EXCEPTION] " + t);
                    setStatus("出错 · 看下方日志");
                } finally {
                    busy = false;
                }
            }
        }, "bh-selfheal-ui").start();
    }

    private void line(final String s) {
        final String text;
        // v3 体检会把数万字符的 dump 作为「一行」传进来；UI 只显示开头，
        // 完整内容始终由 SelfHeal 的 Emitter 独立写进报告文件。
        String shownPart = s;
        if (s != null && s.length() > 8000) {
            shownPart = s.substring(0, 8000)
                    + "\n……（本段余下 " + (s.length() - 8000) + " 字符，完整内容见报告文件）\n";
        }
        synchronized (shown) {
            shown.append(shownPart).append('\n');
            if (shown.length() > 20000) shown.delete(0, shown.length() - 20000);
            text = shown.toString();
        }
        runOnUiThread(new Runnable() {
            @Override public void run() { logView.setText(text); }
        });
    }

    private void setStatus(final String s) {
        runOnUiThread(new Runnable() {
            @Override public void run() { statusView.setText(s); }
        });
    }
}
