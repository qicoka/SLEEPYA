rootProject.name = "XMSLEEP"

pluginManagement {
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
    repositories {
        mavenCentral()
        google()
        maven { url = uri("https://jitpack.io") } // 添加 JitPack 仓库
    }
}

// MVP 版本 - 只包含 Android 应用
include(":app")
