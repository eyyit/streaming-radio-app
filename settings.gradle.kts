pluginManagement {
    // Approved build-tool versions shared by the root and application module.
    val androidPluginVersion = "8.13.2"
    val kotlinPluginVersion = "2.2.21"

    plugins {
        id("com.android.application") version androidPluginVersion
        id("org.jetbrains.kotlin.android") version kotlinPluginVersion
    }

    // Lookup order is intentional: Google, Maven Central, then the plugin portal.
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // Every module uses this repository policy; module-local repositories fail.
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "StreamingRadio"
include(":app")
