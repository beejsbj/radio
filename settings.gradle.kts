pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") {
            content {
                includeGroup("com.github.MuntashirAkon")
                includeGroup("com.github.MuntashirAkon.spake2-java")
            }
        }
    }
}

rootProject.name = "AndroidRemoteControlMcp"
include(":app")
include(":radio:adb")
include(":privacy")
include(":privacy-benchmark")
include(":compose-test-app")
include(":e2e-tests")
include(":radio:contract")
include(":radio:contract-fakes")
include(":radio:fake-text-engine")
include(":radio:fake-live-engine")
include(":radio:termux")
include(":radio:speech")
include(":radio:voice")
