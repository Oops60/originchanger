plugins {
    // AGP 9.x 自带 Kotlin 支持（built-in Kotlin），不要再应用 org.jetbrains.kotlin.android
    id("com.android.application") version "9.4.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}
