// The call engine (spec: Call engine): pure Kotlin with no Android dependency, so its timeline
// tests (seam 1) run on a plain JVM in seconds.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    testImplementation(libs.junit)
}

// The test JVM shares bjslab's 2 GiB job slot with Gradle's own.
tasks.withType<Test>().configureEach {
    maxHeapSize = "256m"
}
