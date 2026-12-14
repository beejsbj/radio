// Build logic shared by the app's build scripts and by :speech's unit tests (T-284). Pure Kotlin, no
// Gradle API, so `speech/build.gradle.kts` also compiles this folder into its test source set and
// `:speech:testDebugUnitTest` (which CI runs) tests it. buildSrc's own tests are not run by a normal build.
plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
}
