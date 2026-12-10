package com.android.originchanger;

/**
 * 模块配置。
 * 与「有5G无箭头」模块的 Config 保持一致。
 */
public final class Config {

    private Config() {}

    /** 是否保留 5G 文字标识（true = 显示 5G/4G 等文字） */
    public static final boolean KEEP_5G = true;

    /** 是否使用系统原生箭头（false = 用自定义绘制的箭头/圆点） */
    public static final boolean NATIVE_ARROWS = false;
}
