# ============================================================
#  OriginChanger ProGuard / R8 规则
# ============================================================

# ---- Xposed 模块入口：LSPosed 通过 META-INF/xposed/java_init.list 里的
#      全限定名反射加载，绝不能重命名或裁剪 ----
-keep class com.android.originchanger.BatteryHollowModule { *; }
-keep class com.android.originchanger.BootReceiver { *; }
-keep class com.android.originchanger.RepairActivity { *; }
-keep class com.android.originchanger.SettingsActivity { *; }

# ---- libxposed 框架 API：运行时由 LSPosed 提供，编译期 compileOnly ----
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**

# ---- 模块内部类全部保留方法签名（大量反射调用 vivo 插件类）----
-keepclassmembers class com.android.originchanger.** {
    *;
}

# ---- 🔴 hook 实现类必须整体保留 ----
#  这些类的 install() 里只有反射（Class.forName / xposed.hook），
#  R8 看不到副作用，会把整个类连同字符串常量一起裁掉
#  → APK 里没有 notifySystemFilletChanged / QS_MERGE_EXPAND 等字符串
#  → hook 静默不生效（2026-12-15 踩过：CcMediaFilletSource 被裁）
-keep class com.android.originchanger.PluginLoaderProbe { *; }
-keep class com.android.originchanger.CcMediaCardClip { *; }
-keep class com.android.originchanger.CcMediaCardClip$* { *; }
-keep class com.android.originchanger.CcMediaG2Radius { *; }
-keep class com.android.originchanger.CcMediaG2Radius$* { *; }
-keep class com.android.originchanger.CcMediaTintProbe { *; }
-keep class com.android.originchanger.CcMediaTintProbe$* { *; }
-keep class com.android.originchanger.CcMediaClipRedraw { *; }
-keep class com.android.originchanger.CcMediaClipRedraw$* { *; }
-keep class com.android.originchanger.CcMediaFilletValue { *; }
-keep class com.android.originchanger.CcMediaFilletValue$* { *; }
-keep class com.android.originchanger.CcSecondPageRadius { *; }
-keep class com.android.originchanger.CcSecondPageRadius$* { *; }
-keep class com.android.originchanger.CcLiquidSpringStrengthen { *; }
-keep class com.android.originchanger.CcLiquidSpringStrengthen$* { *; }
-keep class com.android.originchanger.CcSpringbackStrengthen { *; }
-keep class com.android.originchanger.CcSpringbackStrengthen$* { *; }
-keep class com.android.originchanger.CcConnectProbe { *; }
-keep class com.android.originchanger.CcConnectProbe$* { *; }
-keep class com.android.originchanger.CcConnectRadius { *; }
-keep class com.android.originchanger.CcConnectRadius$* { *; }
-keep class com.android.originchanger.CcMediaCoverHide { *; }
-keep class com.android.originchanger.CcMediaCoverHide$* { *; }
-keep class com.android.originchanger.CcMediaFilletSource { *; }
-keep class com.android.originchanger.CcMediaFilletSource$* { *; }
-keep class com.android.originchanger.CcMediaOutlineHook { *; }
-keep class com.android.originchanger.CcMediaOutlineHook$* { *; }
-keep class com.android.originchanger.CcDrawOriginProbe { *; }
-keep class com.android.originchanger.CcDrawOriginProbe$* { *; }
-keep class com.android.originchanger.CcBigCardCorner { *; }
-keep class com.android.originchanger.CcBigCardCorner$* { *; }
-keep class com.android.originchanger.Safety { *; }

# ---- Compose ----
-keep class androidx.compose.** { *; }
-dontwarn androidx.compose.**

# ---- Glasmio：内部有 JNI / 资源反射，整体保守保留 ----
-keep class io.github.neoruaa.glasmio.** { *; }
-keep class io.github.nevodev.sfcompose.** { *; }
-dontwarn io.github.neoruaa.glasmio.**
-dontwarn io.github.nevodev.sfcompose.**

# ---- Kotlin ----
-keep class kotlin.** { *; }
-dontwarn kotlin.**

# ---- 常见告警豁免 ----
-dontwarn org.jetbrains.annotations.**
-dontwarn sun.misc.**
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes InnerClasses
-keepattributes EnclosingMethod
