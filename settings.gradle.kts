pluginManagement {
    repositories {
        google { content { includeGroupByRegex("com\\.android.*"); includeGroupByRegex("androidx.*"); includeGroupByRegex("com\\.google\\.testing.*") } }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Never contact BOOX or configure an OEM variant for a normal control build.
        if (providers.gradleProperty("booxLab").orNull == "true" ||
            providers.gradleProperty("booxEditorLab").orNull == "true" ||
            providers.gradleProperty("booxApp").orNull == "true") {
            exclusiveContent {
                forRepository {
                    maven { name = "OnyxSDK"; url = uri("https://repo.boox.com/repository/maven-public/") }
                }
                filter { includeGroup("com.onyx.android.sdk") }
            }
        }
        google { content { includeGroupByRegex("com\\.android.*"); includeGroupByRegex("androidx.*"); includeGroupByRegex("com\\.google\\.testing.*") } }
        mavenCentral()
    }
}
rootProject.name = "sketchfield-lab"
include(":probe", ":core", ":prototypes:editor", ":app")
