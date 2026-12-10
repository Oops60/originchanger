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
