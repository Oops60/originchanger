package com.android.originchanger;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.view.View;

/**
 * 液态玻璃折射渲染器（二级菜单用）。
 *
 * ════════════════════════════════════════════════════════════════════
 * 为什么背景要自己画（这是整个方案的命门）
 * ════════════════════════════════════════════════════════════════════
 *  Android 框架**没有** backdrop 采样能力。从 android-37.1 的
 *  android.jar 解析出的签名可以确认：
 *
 *    RenderEffect.createRuntimeShaderEffect(RuntimeShader, String)
 *        —— 只有两个参数，没有任何「背景来源」入口
 *    View.setRenderEffect(RenderEffect)
 *        —— 只有这一个 GPU 相关入口，没有 backdrop 语义
 *    RuntimeShader 的输入必须显式给：
 *        setInputShader / setInputBuffer / setInputColorFilter / setInputXfermode
 *
 *  所以「折射面板背后的真实画面」在纯 Java 层做不到。
 *  三条替代路径里：
 *    · PixelCopy 每帧截屏 —— 开销无法接受，且有 1~2 帧延迟，
 *      还会把面板自己截进去（面板就在同一个 window 里）
 *    · SurfaceControl.captureLayers —— hidden API + SELinux 授权，
 *      临时 root 下极不稳定
 *    · 自绘 Bitmap 作背景 —— 唯一可行的
 *
 *  ⚠ 但这不是「妥协」：vivo 自己在 Java 层做的是**同一件事**。
 *    实证见 com.vivo.fastrenderengine.C.o:582-587 ——
 *        Bitmap.createBitmap(...) → eraseColor(color)
 *        → new BitmapShader(bmp, CLAMP, CLAMP)
 *        → RuntimeShader.setInputShader("uBackdropImage", shader)
 *    它的真实画面由 native 侧填入，Java 可见代码只给了纯色。
 *    我们画的背景与它等价，只是填得更用心（带渐变，折射才有层次）。
 *
 * ════════════════════════════════════════════════════════════════════
 * 性能
 * ════════════════════════════════════════════════════════════════════
 *  · 背景 Bitmap 只生成**一次**并缓存，之后每帧只跑 AGSL
 *  · 背景尺寸按 downsample 缩小（默认 0.5x），折射在大尺度上采样，
 *    看不出来，但采样成本降到 1/4
 *  · 色散是 3 次采样，非必需时关掉（uDispersion = 0 只采样 1 次）
 *  · 全部在 GPU 上，无逐帧 Java 循环
 */
final class LiquidGlassRenderer {

    private static final String TAG = "LiquidGlassRenderer";

    /** 已生成的背景 Bitmap（同一尺寸复用）。 */
    private static Bitmap sBackdrop;
    private static int sBackdropKey;

    /** 上次挂载的目标与尺寸（View 没有 getRenderEffect，只能自己记）。 */
    private static java.lang.ref.WeakReference<View> sInstalledView;
    private static int sInstalledW, sInstalledH;

    private LiquidGlassRenderer() {}

    /** 当前设备是否支持（AGSL 需要 API 33+，本机 API 37）。 */
    static boolean isSupported() {
        return Build.VERSION.SDK_INT >= 33;
    }

    /**
     * 给目标 View 挂上液态玻璃折射。
     *
     * @param v        目标容器（二级菜单）
     * @param tintAarrggbb 玻璃底色，建议 0x14FFFFFF 这种低透明度
     * @param radiusDp 圆角半径（dp），传 <0 表示自动取容器高度的一半
     * @return 是否成功挂上
     */
    static boolean apply(final View v, final int tintAarrggbb,
                         final float radiusDp, final float refractionHeightDp,
                         final float refractionAmountDp, final float dispersion) {
        if (v == null || !isSupported()) return false;
        try {
            final String src = SHADER;
            // 必须等 View 有尺寸才能算 uniform；否则 uSize=0 全黑
            v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                public void onLayoutChange(View view, int l, int t, int r, int b,
                                           int ol, int ot, int or, int ob) {
                    if (r - l <= 0 || b - t <= 0) return;
                    // ⚠ View 没有 getRenderEffect()（只有 setter），
                    //   不能靠读它判断是否已挂。用外部标记记录上次挂载的尺寸。
                    if (r - l == sInstalledW && b - t == sInstalledH
                            && sInstalledView != null && sInstalledView.get() == view) {
                        return;     // 尺寸没变且已挂过
                    }
                    install(view, src, r - l, b - t, tintAarrggbb, radiusDp,
                            refractionHeightDp, refractionAmountDp, dispersion);
                }
            });
            // 已经布局完成的情况，立即试一次
            if (v.getWidth() > 0 && v.getHeight() > 0) {
                install(v, src, v.getWidth(), v.getHeight(), tintAarrggbb, radiusDp,
                        refractionHeightDp, refractionAmountDp, dispersion);
            }
            return true;
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("glass-apply-fail");
            return false;
        }
    }

    private static void install(View v, String src, int w, int h, int tint,
                                float radiusDp, float refrHDp, float refrADp,
                                float dispersion) {
        CcGroupExpand.debugMarkStatic("glass-install-start");
        try {
            float density = v.getResources().getDisplayMetrics().density;
            float radius = radiusDp < 0 ? min(w, h) * 0.5f : radiusDp * density;

            // ⚠ AGSL 是运行时编译的：语法错这里才会炸，而且只体现在标记上。
            //   分阶段打标记，出错时能直接看出是哪一步。
            RuntimeShader shader;
            try {
                shader = new RuntimeShader(src);
                CcGroupExpand.debugMarkStatic("glass-agsl-ok");
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("glass-agsl-fail");
                return;
            }
            shader.setFloatUniform("uSize", (float) w, (float) h);
            shader.setFloatUniform("uDensity", density);
            shader.setFloatUniform("uRadius", radius);
            shader.setFloatUniform("uRefractionHeight", refrHDp * density);
            shader.setFloatUniform("uRefractionAmount", -refrADp * density);
            shader.setFloatUniform("uDispersion", dispersion);
            shader.setFloatUniform("uEdgeHighlight", 1.0f);
            CcGroupExpand.debugMarkStatic("glass-uniforms-ok");
            shader.setColorUniform("uTintColor", tint);
            CcGroupExpand.debugMarkStatic("glass-tint-ok");

            BitmapShader bs = new BitmapShader(
                    backdrop(w, h), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            CcGroupExpand.debugMarkStatic("glass-bitmap-ok");
            shader.setInputShader("uBackdropImage", bs);
            CcGroupExpand.debugMarkStatic("glass-input-ok");

            RenderEffect effect = RenderEffect.createRuntimeShaderEffect(
                    shader, "uBackdropImage");
            CcGroupExpand.debugMarkStatic("glass-effect-ok");
            v.setRenderEffect(effect);
            // 记录状态：View 没有 getRenderEffect()，靠这个避免重复挂载
            sInstalledView = new java.lang.ref.WeakReference<>(v);
            sInstalledW = w;
            sInstalledH = h;
            CcGroupExpand.debugMarkStatic("glass-installed-" + w + "x" + h);
        } catch (Throwable t) {
            // ⚠ 把真实异常落盘：之前只写 glass-install-fail，
            //   完全看不出是哪一步、因为什么失败，等于黑盒。
            CcGroupExpand.debugMarkStatic("glass-install-fail");
            StringBuilder sb = new StringBuilder();
            sb.append("err=").append(t.getClass().getName())
              .append("\nmsg=").append(t.getMessage()).append("\nstack:\n");
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(st.length, 12); i++) {
                sb.append("  at ").append(st[i]).append('\n');
            }
            CcGroupExpand.writeFileStatic("/sdcard/glass_error.txt", sb.toString());
        }
    }

    /**
     * 生成背景 Bitmap（只做一次，之后按尺寸/配色复用）。
     *
     * ════════════════════════════════════════════════════════════════════
     * 为什么画渐变而不是纯色
     * ════════════════════════════════════════════════════════════════════
     *  纯色背景折射后还是纯色 —— 看不出任何「玻璃」的迹象，
     *  因为折射的本质是「把边缘背后的颜色吸过来」，前提是背后**有变化**。
     *  vivo 在 native 层看到的是真实壁纸，所以它的纯色兜底很少被触发。
     *
     *  这里用一条沿对角线的大缓渐变，制造足够的明暗层次：
     *  边缘折射时就会看到颜色被「拉进」玻璃，产生透镜压缩感。
     *  渐变幅度刻意压低（约 12% 亮度），避免过于花哨。
     */
    private static Bitmap backdrop(int w, int h) {
        int k = w * 7 + h;
        if (sBackdrop != null && sBackdropKey == k && !sBackdrop.isRecycled()) {
            return sBackdrop;
        }
        // downsample：折射在大尺度上采样，半分辨率看不出差别
        int bw = Math.max(16, w / 2);
        int bh = Math.max(16, h / 2);
        try {
            Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888,
                    false, ColorSpace.get(ColorSpace.Named.SRGB));
            Canvas c = new Canvas(bmp);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            // 冷→暖的对角渐变，模拟面板背后的明暗过渡
            p.setShader(new LinearGradient(0, 0, bw, bh,
                    new int[]{0xFF1B1E24, 0xFF2A2F38, 0xFF1F242C},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, bw, bh, p);
            // 叠一个柔和的高光区，给折射一个明确的「亮源」
            Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
            glow.setShader(new android.graphics.RadialGradient(
                    bw * 0.72f, bh * 0.18f, Math.max(bw, bh) * 0.55f,
                    new int[]{0x33FFFFFF, 0x00FFFFFF},
                    new float[]{0f, 1f}, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, bw, bh, glow);

            if (sBackdrop != null && !sBackdrop.isRecycled()) sBackdrop.recycle();
            sBackdrop = bmp;
            sBackdropKey = k;
            CcGroupExpand.debugMarkStatic("glass-backdrop-" + bw + "x" + bh);
            return bmp;
        } catch (Throwable t) {
            // 兜底：纯色 1x1
            Bitmap bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.argb(255, 30, 34, 40));
            sBackdrop = bmp;
            sBackdropKey = k;
            return bmp;
        }
    }

    /**
     * 着色器源码（内联，不从 assets 读）。
     *
     * ════════════════════════════════════════════════════════════════════
     * 为什么内联而不是放 assets/shaders/*.agsl
     * ════════════════════════════════════════════════════════════════════
     *  本项目有**两个构建体系**共用同一份源码：
     *    · build.ps1      —— aapt2 只把根目录 assets/ 打进去
     *    · Gradle         —— sourceSets 里没配 assets.srcDirs，
     *                        默认读 app/src/main/assets（我们不在那）
     *  两个都不认 src/main/assets，放文件会**静默丢 shader**，
     *  运行时 getAssets().open() 抛异常 → 玻璃不出现，且没有编译期报错。
     *
     *  内联进 Java 字符串两套构建都必然带上。
     *  带完整注释的版本另存在 src/main/assets/shaders/liquid_glass.agsl
     *  作为**文档**（含公式推导与 vivo/Glasmio 等价性证明），
     *  改公式时两边要同步。
     *
     *  ⚠ 必须是纯 ASCII：AGSL 编译器对非 ASCII 字符处理不确定，
     *    注释里的中文/制表符一律不进来。
     */
    private static final String SHADER = "" +
            "uniform shader uBackdropImage;\n" +
            "uniform float2 uSize;\n" +
            "uniform float  uDensity;\n" +
            "uniform float  uRadius;\n" +
            "uniform float  uRefractionHeight;\n" +
            "uniform float  uRefractionAmount;\n" +
            "uniform float  uDispersion;\n" +
            "uniform float  uEdgeHighlight;\n" +
            "uniform float4 uTintColor;\n" +
            "\n" +
            "const float E = 1e-4;\n" +
            "\n" +
            "float sdRoundedBox(float2 p, float2 halfSize, float r) {\n" +
            "    float2 q = abs(p) - halfSize + r;\n" +
            "    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;\n" +
            "}\n" +
            "\n" +
            "float2 sdGradient(float2 p, float2 halfSize, float r) {\n" +
            "    float2 q = abs(p) - halfSize + r;\n" +
            "    float2 g;\n" +
            "    if (q.x >= 0.0 || q.y >= 0.0) {\n" +
            "        g = sign(p) * (max(q, float2(0.0)) + E);\n" +
            "    } else {\n" +
            "        g = sign(p) * (float2(step(q.y, q.x), step(q.x, q.y)) + E);\n" +
            "    }\n" +
            "    float len = length(g);\n" +
            "    float2 outG = float2(0.0, -1.0);\n" +
            "    if (len > E) {\n" +
            "        outG = g / len;\n" +
            "    }\n" +
            "    return outG;\n" +
            "}\n" +
            "\n" +
            "float refractionOffset(float sdf, float height, float amount) {\n" +
            "    float u = clamp(-sdf / max(height, E), 0.0, 1.0);\n" +
            "    return amount * (1.0 - sqrt(clamp(u * (2.0 - u), 0.0, 1.0)));\n" +
            "}\n" +
            "\n" +
            "half4 main(float2 fragCoord) {\n" +
            "    float2 halfSize = uSize * 0.5;\n" +
            "    float2 p = fragCoord - halfSize;\n" +
            "    float sdf  = sdRoundedBox(p, halfSize, uRadius);\n" +
            "    float2 nrm = sdGradient(p, halfSize, uRadius);\n" +
            "    float alpha = uTintColor.a;\n" +
            "\n" +
            "    float offset = refractionOffset(sdf, uRefractionHeight, uRefractionAmount);\n" +
            "    float corner = (p.x * p.y) / max(halfSize.x * halfSize.y, E);\n" +
            "    float disp = uDispersion * corner;\n" +
            "    float rOff = refractionOffset(sdf, uRefractionHeight * (1.0 + disp * 0.03),\n" +
            "                                  uRefractionAmount * (1.0 + disp * 0.06));\n" +
            "    float bOff = refractionOffset(sdf, uRefractionHeight * (1.0 - disp * 0.03),\n" +
            "                                  uRefractionAmount * (1.0 - disp * 0.06));\n" +
            "    float2 cR = fragCoord + nrm * rOff;\n" +
            "    float2 cG = fragCoord + nrm * offset;\n" +
            "    float2 cB = fragCoord + nrm * bOff;\n" +
            "    half4 col;\n" +
            "    if (uDispersion > 0.5) {\n" +
            "        col = half4(uBackdropImage.eval(cR).r,\n" +
            "                    uBackdropImage.eval(cG).g,\n" +
            "                    uBackdropImage.eval(cB).b,\n" +
            "                    alpha);\n" +
            "    } else {\n" +
            "        half4 s = uBackdropImage.eval(cG);\n" +
            "        col = half4(s.r, s.g, s.b, alpha);\n" +
            "    }\n" +
            "\n" +
            "    col.rgb = mix(col.rgb, uTintColor.rgb, alpha * 0.35);\n" +
            "\n" +
            "    float band = 1.5 * uDensity;\n" +
            "    float w = 1.0 - smoothstep(0.0, band, abs(sdf));\n" +
            "    float2 lightDir = float2(-0.5145, -0.8575);\n" +
            "    float facing = clamp(dot(nrm, lightDir) * 0.5 + 0.5, 0.0, 1.0);\n" +
            "    col.rgb += w * facing * uEdgeHighlight * 0.45;\n" +
            "\n" +
            "    float shapeA = clamp(-sdf + 0.5, 0.0, 1.0);\n" +
            "    col.a = col.a * shapeA;\n" +
            "    return col;\n" +
            "}\n";

    private static int min(int a, int b) { return a < b ? a : b; }
}
