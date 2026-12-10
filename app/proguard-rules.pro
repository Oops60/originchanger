# ============================================================
#  OriginChanger ProGuard / R8 规则
#
#  体积优化要点：
#    · 只 -keep 真正需要"名字不变"的入口类
#    · 不要整包 -keep Compose / Glasmio / Kotlin —— 那会让 R8 的代码缩减失效
#    · 模块本体反射调用 vivo 插件类，靠 -keepclassmembers 保住签名即可
# ============================================================

# ---- Xposed 入口：LSPosed 按 META-INF/xposed/java_init.list 里的
#      全限定名反射加载，类名和方法名都不能变 ----
-keep class com.android.originchanger.BatteryHollowModule { *; }
-keep class com.android.originchanger.BootReceiver { *; }
-keep class com.android.originchanger.RepairActivity { *; }
-keep class com.android.originchanger.SettingsActivity { *; }

# ---- libxposed 框架 API：运行时由 LSPosed 提供（compileOnly），
#      模块实现其接口，方法名必须保持 ----
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**

# ---- 模块本体：大量反射调用 vivo 插件类，保签名不保名字 ----
#      （R8 仍可裁剪未使用的类、内联、去重）
-keepclassmembers class com.android.originchanger.** {
    *;
}

# ---- Compose：只保运行时反射入口，其余交给 R8 裁剪 ----
-keep class androidx.compose.runtime.internal.ComposableLambdaImpl { *; }
-keepclassmembers class * {
    @androidx.compose.runtime.Composable <methods>;
}
-dontwarn androidx.compose.**

# ---- Glasmio：有 JNI（libglasmio_liquid_menu_sdf.so）和 SF Symbols 资源查表，
#      只保住 JNI 入口与枚举名，不做整包保留 ----
-keepclasseswithmembernames class * {
    native <methods>;
}
-keepclassmembers enum io.github.neoruaa.glasmio.** {
    <fields>;
    values();
    valueOf(java.lang.String);
}
-keepclassmembers class io.github.neoruaa.glasmio.icons.SfSymbol {
    <fields>;
    values();
    valueOf(java.lang.String);
}
-dontwarn io.github.neoruaa.glasmio.**
-dontwarn io.github.nevodev.sfcompose.**

# ---- Kotlin：只保元数据与反射可见性 ----
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes InnerClasses
-keepattributes EnclosingMethod
-keepattributes RuntimeVisibleAnnotations
-keepattributes RuntimeVisibleParameterAnnotations
-dontwarn kotlin.**
-dontwarn kotlinx.**

# ---- 常见告警豁免 ----
-dontwarn org.jetbrains.annotations.**
-dontwarn sun.misc.**
-dontwarn org.intellij.lang.annotations.**
-dontwarn org.jetbrains.annotations.**
