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
    // Test the editor's real checkpoint/session on the host. Neither ships in the core jar.
    kotlin.srcDir(rootProject.file("prototypes/editor/checkpoint"))
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
