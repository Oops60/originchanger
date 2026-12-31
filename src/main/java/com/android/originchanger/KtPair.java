package com.android.originchanger;

/**
 * 构造 kotlin.Pair 的安全工具。
 *
 * ⚠ 不能在模块代码里写 `new kotlin.Pair<>(...)`：模块的类加载器与 SystemUI 插件
 * （SystemUIPlugin.apk 自带一份 kotlin-stdlib）解析出来的 kotlin.Pair 可能不是同一个类，
 * libxposed 校验「钩子返回值类型必须等于被钩方法返回类型」时会抛
 * ClassCastException: Return value's type from hook callback does not match the hooked method，
 * 直接把 SystemUI 打死 → LSPosed 进入安全模式。
 *
 * 所以一律用「钩子方法的返回类型」或「原返回值自身的类」反射构造。
 */
final class KtPair {
    private KtPair() {}

    static Object of(Class<?> retType, Object original, float a, float b) {
        Class<?> cls = (original != null) ? original.getClass() : retType;
        if (cls == null) return original;
        try {
            java.lang.reflect.Constructor<?> c = cls.getDeclaredConstructor(Object.class, Object.class);
            c.setAccessible(true);
            Object o = c.newInstance(Float.valueOf(a), Float.valueOf(b));
            if (retType != null && !retType.isInstance(o)) return original;
            return o;
        } catch (Throwable t) {
            return original;
        }
    }
}
