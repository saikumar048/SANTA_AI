pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "santa"
include(
    ":app",
    ":domain",
    ":core:network",
    ":core:data",
    ":core:ui",
    ":feature:assistant",
    ":feature:settings",
    ":feature:permissions",
)
