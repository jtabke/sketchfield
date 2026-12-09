import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.sketchfield.probe"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "org.sketchfield.probe"
        testInstrumentationRunner = "org.sketchfield.probe.test.InputIntegrityCheck"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.0.1-lab"
    }
    if (providers.gradleProperty("booxLab").orNull == "true") {
        buildTypes.create("boox") {
            initWith(buildTypes.getByName("debug"))
            applicationIdSuffix = ".booxlab"
            versionNameSuffix = "-boox"
            matchingFallbacks += "debug"
            ndk.abiFilters += "arm64-v8a"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin.compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    if (providers.gradleProperty("booxLab").orNull == "true") {
        // Only the SDK reader, display bridge and their runtime support. No native brush
        // replay, network/storage stack, hidden-API shim or binaries from another app.
        listOf("pen:1.5.9", "base:1.8.10", "baselite:1.1.2", "device:1.3.7",
            "penbrush:1.1.2", "geometry:1.1.8").forEach {
            add("booxImplementation", "com.onyx.android.sdk:onyxsdk-$it") { isTransitive = false }
        }
        add("booxImplementation", "org.greenrobot:eventbus:3.0.0")
        add("booxImplementation", "io.reactivex.rxjava2:rxjava:2.2.0") // also required by RxAndroid 2.1.0
        add("booxImplementation", "io.reactivex.rxjava2:rxandroid:2.1.0")
        add("booxImplementation", "com.alibaba.fastjson2:fastjson2:2.0.48.android8")
    }
}
