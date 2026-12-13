plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Where the debug build finds the cockpit plugin. Tailnet only; see docs/contract/v0.md.
val backendUrl = (findProperty("cockpit.backendUrl") as String?) ?: "http://<bjslab tailnet address>:8643/cockpit/v0"

android {
    namespace = "dev.burooj.cockpitradio"
    // Compose 1.13 needs 37.1 or later (AGP's minor-API-level syntax).
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "dev.burooj.cockpitradio"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "BACKEND_URL", "\"$backendUrl\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The contract fixtures (contract/fixtures/v0: written by the plugin tests, or captured live) are the app's test data.
    sourceSets {
        named("test") {
            resources.directories += "../../contract/fixtures"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = false
        // The conversation screen's Compose test runs under Robolectric, which needs the resources.
        unitTests.isIncludeAndroidResources = true
    }
}

// The test JVM shares bjslab's 2 GiB job slot with Gradle's own. 512 MiB is enough for the
// Robolectric Compose test (the job peaked at 1.6 GB of the slot on 2026-12-13).
tasks.withType<Test>().configureEach {
    maxHeapSize = "512m"
}

dependencies {
    implementation(project(":call"))
    implementation(project(":speech"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.androidx.work.runtime)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.work.testing)
    // Real SQLite on the JVM for the conversation store's tests (the app itself uses Android's).
    testImplementation(libs.sqlite.jdbc)
}
