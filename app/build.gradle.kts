plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.android.originchanger"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.android.originchanger"
        minSdk = 31
        targetSdk = 36
        // 目标设备只有 arm64-v8a；把其它 ABI 排掉，省掉 x86/x86_64 的 native 库
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        // versionCode / versionName 只在 AndroidManifest.xml 里维护（另一个对话在用），
        // 这里不重复声明，避免两边各写一个导致版本号对不上。
    }

    signingConfigs {
        create("powerbtn") {
            storeFile = file("D:/rom/tmp/apkbuild/key.jks")
            storePassword = "android"
            keyAlias = "powerbtn"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("powerbtn")
        }
        debug {
            signingConfig = signingConfigs.getByName("powerbtn")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // 源码共用项目根目录的 src/ 与 res/，不在 app/ 下另存副本。
    // 这样另一个对话（负责 LSP 功能）继续编辑 src/main/java/** 时，
    // Gradle 构建与 build.ps1 构建看到的是同一份源码，不会各改各的。
    sourceSets {
        getByName("main") {
            java.srcDirs("../src/main/java")
            kotlin.srcDirs("../src/main/kotlin")
            res.srcDirs("../res")
            resources.srcDirs("../src/main/resources")
            manifest.srcFile("../AndroidManifest.xml")
        }
    }
}

dependencies {
    // Xposed API：仅编译期可见，运行时由 LSPosed 提供
    compileOnly(files("D:/rom/lspbuild/pkg/libxposed-classes.jar"))

    // Glassmio 0.1.6：iOS 27 Liquid Glass
    val glasmio = "0.1.6"
    implementation("io.github.neoruaa.glasmio:glasmio-core:$glasmio")
    implementation("io.github.neoruaa.glasmio:glasmio-glass:$glasmio")
    implementation("io.github.neoruaa.glasmio:glasmio-ui:$glasmio")
    implementation("io.github.neoruaa.glasmio:glasmio-scaffold:$glasmio")
    implementation("io.github.neoruaa.glasmio:glasmio-preference:$glasmio")
    implementation("io.github.neoruaa.glasmio:glasmio-icons:$glasmio")

    implementation("androidx.activity:activity-compose:1.13.0")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
}
