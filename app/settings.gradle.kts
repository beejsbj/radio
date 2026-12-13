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
rootProject.name = "cockpit-radio"
include(":app")
// The call engine: pure Kotlin, no Android (spec: Call engine; seam 1 of Testing Decisions).
include(":call")
// soniqo/speech-android's SDK, copied (speech/UPSTREAM.md).
include(":speech")
