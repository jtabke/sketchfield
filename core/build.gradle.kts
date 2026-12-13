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
    kotlin.srcDir(rootProject.file("prototypes/editor/backup"))
}
// Exercise the raw editor's callback-to-samples path without loading Android or the vendor SDK.
tasks.compileTestKotlin {
    source(rootProject.file("prototypes/editor/src/booxEditor/java/org/sketchfield/prototype/editor/RawContact.kt"))
    source(rootProject.file("prototypes/editor/src/touchHelper/java/org/sketchfield/prototype/editor/RawStrokeCollector.kt"))
}
sourceSets.test { resources.srcDir(rootProject.file("prototypes/editor/backup/fixtures")) }

dependencies {
    testImplementation("junit:junit:4.13.2")
}
