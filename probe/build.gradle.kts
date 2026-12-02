import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application") version "8.7.2"
    id("org.jetbrains.kotlin.android") version "2.1.10"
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
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin.compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }

dependencies {
    testImplementation("junit:junit:4.13.2")
}
