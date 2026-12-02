import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin.compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
kotlin.sourceSets.test {
    kotlin.srcDir(rootProject.file("tests/fixtures/kotlin"))
    // Host-only recovery experiment on the real document. Not a storage API in the core or either APK.
    kotlin.srcDir(rootProject.file("prototypes/editor/checkpoint"))
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
