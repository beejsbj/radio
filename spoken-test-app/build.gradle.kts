// Standalone debug-only test apps for tools/spoken-tests.py.
// Never linked into Radio (:app). Installed at the start of a test run and removed at the end.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.burooj.radiospokentest"
    compileSdk = 37

    defaultConfig {
        minSdk = 31
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    flavorDimensions += "variant"
    productFlavors {
        create("alpha") {
            dimension = "variant"
            applicationId = "dev.burooj.radiospokentest.alpha"
        }
        create("beta") {
            dimension = "variant"
            applicationId = "dev.burooj.radiospokentest.beta"
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
