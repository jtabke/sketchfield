import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    kotlin("android")
}

// The existing SDK opt-in also gates its allowlisted repository in settings.gradle.kts.
val booxSdk = providers.gradleProperty("booxEditorLab").orNull == "true"
val fastInk = providers.gradleProperty("booxFastInk").orNull == "true"
require(!fastInk || booxSdk) { "BOOX fast ink requires -PbooxEditorLab=true" }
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
        sourceSets["debug"].manifest.srcFile("src/fastInk/AndroidManifest.xml")
        sourceSets["debug"].res.srcDir("src/fastInk/res")
        sourceSets["androidTestDebug"].java.srcDir("src/androidTestFastInk/java")
    }
    sourceSets["androidTest"].java.srcDir(rootProject.file("tests/fixtures/kotlin"))
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin.compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }

dependencies {
    implementation(project(":core"))
    implementation("androidx.graphics:graphics-core:1.0.4")
    if (booxSdk) {
        // Exact evaluation inputs from lab B (a4ad4fa); no transitives from a BOOX AAR.
        val config = if (fastInk) "debugImplementation" else "booxEditorImplementation"
        listOf("pen:1.5.9", "base:1.8.10", "baselite:1.1.2", "device:1.3.7",
            "penbrush:1.1.2", "geometry:1.1.8").forEach {
            add(config, "com.onyx.android.sdk:onyxsdk-$it") { isTransitive = false }
        }
        add(config, "org.greenrobot:eventbus:3.0.0")
        add(config, "io.reactivex.rxjava2:rxjava:2.2.0")
        add(config, "io.reactivex.rxjava2:rxandroid:2.1.0")
        add(config, "com.alibaba.fastjson2:fastjson2:2.0.48.android8")
        if (booxEditorLab) add("testBooxEditorImplementation", "junit:junit:4.13.2")
    }
}
