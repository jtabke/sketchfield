import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    kotlin("android")
}

// The existing SDK opt-in also gates its allowlisted repository in settings.gradle.kts.
val booxSdk = providers.gradleProperty("booxEditorLab").orNull == "true"
val fastInk = providers.gradleProperty("booxFastInk").orNull == "true"
val touchHelper = providers.gradleProperty("booxTouchHelper").orNull == "true"
val retainedInk = providers.gradleProperty("booxRetainedInk").orNull == "true"
val inkTimings = providers.gradleProperty("booxInkTimings").orNull == "true"
require(!fastInk || booxSdk) { "BOOX fast ink requires -PbooxEditorLab=true" }
require(!touchHelper || fastInk) { "BOOX TouchHelper requires -PbooxFastInk=true" }
require(!retainedInk || fastInk) { "Retained pixels require -PbooxFastInk=true" }
require(!inkTimings || fastInk) { "Ink timings require -PbooxFastInk=true" }
val booxEditorLab = booxSdk && !fastInk
val sketchbookCheck = providers.gradleProperty("sketchbookCheck").orNull == "true"

android {
    namespace = "org.sketchfield.prototype.editor"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "org.sketchfield.prototype.editor"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.0.1-prototype"
        val check = when {
            fastInk -> "FastInkCheck"
            sketchbookCheck -> "SketchbookCheck"
            else -> "RedrawCheck"
        }
        testInstrumentationRunner = "org.sketchfield.prototype.editor.$check"
    }
    if (booxEditorLab) {
        buildTypes.create("booxEditor") {
            initWith(buildTypes.getByName("debug"))
            applicationIdSuffix = ".booxlab"
            versionNameSuffix = "-boox-editor-lab"
            matchingFallbacks += "debug"
            ndk.abiFilters += "arm64-v8a"
        }
        testBuildType = "booxEditor"
        defaultConfig.testInstrumentationRunner = "org.sketchfield.prototype.editor.BooxEditorCheck"
    }
    sourceSets["main"].java.srcDirs("checkpoint/shared", "backup/shared")
    sourceSets["debug"].java.srcDir(if (fastInk) "src/fastInk/java" else "src/noFastInk/java")
    sourceSets["release"].java.srcDir("src/noFastInk/java")
    if (booxEditorLab) sourceSets["booxEditor"].java.srcDir("src/noFastInk/java")
    if (fastInk) {
        buildFeatures.buildConfig = true
        defaultConfig.buildConfigField("boolean", "BOOX_TOUCH_HELPER", touchHelper.toString())
        defaultConfig.buildConfigField("boolean", "BOOX_RETAINED_INK", retainedInk.toString())
        defaultConfig.buildConfigField("boolean", "BOOX_INK_TIMINGS", inkTimings.toString())
        sourceSets["debug"].java.srcDir(if (touchHelper) "src/touchHelper/java" else "src/noTouchHelper/java")
        if (!touchHelper) {
            // The host-local display commands are Java only. Neither native library from the pen
            // AAR participates; retain AndroidX graphics-core for the separate Android fallback.
            packaging.jniLibs.excludes += setOf("**/libonyx_pen_touch_reader.so", "**/libc++_shared.so")
        }
        sourceSets["debug"].manifest.srcFile("src/fastInk/AndroidManifest.xml")
        sourceSets["androidTestDebug"].java.srcDir("src/androidTestFastInk/java")
    }
    sourceSets["androidTest"].java.srcDir(rootProject.file("tests/fixtures/kotlin"))
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
// Never silently package a noFastInk release when the vendor APK was requested.
if (fastInk) androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) { it.enable = false }

kotlin.compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }

dependencies {
    implementation(project(":core"))
    implementation("androidx.graphics:graphics-core:1.0.4")
    if (booxSdk) {
        // Exact evaluation inputs from lab B (a4ad4fa); no transitives from a BOOX AAR.
        val config = if (fastInk) "debugImplementation" else "booxEditorImplementation"
        val direct = listOf("pen:1.5.9", "device:1.3.7")
        val raw = listOf("base:1.8.10", "baselite:1.1.2", "penbrush:1.1.2", "geometry:1.1.8")
        val needsRaw = !fastInk || touchHelper
        (if (needsRaw) direct + raw else direct).forEach {
            add(config, "com.onyx.android.sdk:onyxsdk-$it") { isTransitive = false }
        }
        if (fastInk) {
            // 6.2 requires compileSdk 37; 6.1 provides the same exemption API on this toolchain.
            add(config, "org.lsposed.hiddenapibypass:hiddenapibypass:6.1") { isTransitive = false }
        }
        if (needsRaw) {
            add(config, "org.greenrobot:eventbus:3.0.0")
            add(config, "io.reactivex.rxjava2:rxjava:2.2.0")
            add(config, "io.reactivex.rxjava2:rxandroid:2.1.0")
            add(config, "com.alibaba.fastjson2:fastjson2:2.0.48.android8")
        }
        if (booxEditorLab) {
            add("testBooxEditorImplementation", "junit:junit:4.13.2")
        }
    }
}
