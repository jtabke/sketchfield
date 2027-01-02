import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    kotlin("android")
}

val booxApp = providers.gradleProperty("booxApp").orNull == "true"
val appVersionName = providers.gradleProperty("sketchfieldVersionName").orNull ?: "2.0.0-alpha.1"
val appVersionCode = providers.gradleProperty("sketchfieldVersionCode").orNull?.toIntOrNull() ?: 9
val releaseKeystorePath = System.getenv("SKETCHFIELD_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val releaseKeystorePassword = System.getenv("SKETCHFIELD_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val releaseKeyAlias = System.getenv("SKETCHFIELD_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val releaseKeyPassword = System.getenv("SKETCHFIELD_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val hasReleaseSigning = releaseKeystorePath != null && releaseKeystorePassword != null &&
    releaseKeyAlias != null && releaseKeyPassword != null

android {
    namespace = "org.sketchfield.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "org.sketchfield.prototype.editor"
        minSdk = 29
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        create("booxFast") {
            initWith(getByName("release"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            matchingFallbacks += listOf("release", "debug")
        }
    }

    sourceSets["main"].java.srcDirs(
        "src/main/kotlin",
        rootProject.file("platform/android/src/main/kotlin"),
    )
    if (booxApp) {
        sourceSets["debug"].java.srcDirs(
            "src/boox/kotlin",
            rootProject.file("platform/boox/src/main/kotlin"),
        )
        sourceSets["booxFast"].java.srcDirs(
            "src/boox/kotlin",
            rootProject.file("platform/boox/src/main/kotlin"),
        )
    } else {
        sourceSets["debug"].java.srcDir("src/generic/kotlin")
        sourceSets["booxFast"].java.srcDir("src/generic/kotlin")
    }
    sourceSets["release"].java.srcDir("src/generic/kotlin")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            pickFirsts += "**/libc++_shared.so"
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

// Never accidentally assemble a generic release APK when -PbooxApp=true is requested.
if (booxApp) androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) { it.enable = false }
if (!booxApp) androidComponents.beforeVariants(androidComponents.selector().withBuildType("booxFast")) { it.enable = false }

kotlin.compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }

dependencies {
    implementation(project(":core"))
    if (booxApp) {
        val booxConfigs = listOf("debugImplementation", "booxFastImplementation")
        val onyx = listOf("pen:1.5.9", "device:1.3.7", "base:1.8.10", "baselite:1.1.2", "penbrush:1.1.2", "pennative:1.0.5", "geometry:1.1.8")
        booxConfigs.forEach { cfg ->
            onyx.forEach {
                cfg("com.onyx.android.sdk:onyxsdk-$it") { isTransitive = false }
            }
            cfg("org.lsposed.hiddenapibypass:hiddenapibypass:6.1") { isTransitive = false }
            cfg("org.greenrobot:eventbus:3.0.0")
            cfg("io.reactivex.rxjava2:rxjava:2.2.0")
            cfg("io.reactivex.rxjava2:rxandroid:2.1.0")
            cfg("com.alibaba.fastjson2:fastjson2:2.0.48.android8")
        }
    }
}
