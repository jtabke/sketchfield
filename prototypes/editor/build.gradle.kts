import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    kotlin("android")
}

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
        testInstrumentationRunner = "org.sketchfield.prototype.editor.RedrawCheck"
    }
    sourceSets["main"].java.srcDirs("checkpoint/shared", "backup/shared")
    sourceSets["androidTest"].java.srcDir(rootProject.file("tests/fixtures/kotlin"))
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin.compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }

dependencies {
    implementation(project(":core"))
}
