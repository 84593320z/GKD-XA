pluginManagement {
    repositories {
        mavenCentral()
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven("https://jitpack.io") {
            content {
                includeGroup("com.github.getActivity")
                includeGroup("com.github.DylanCaiCoding")
            }
        }
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "gkd-x"
include(
    ":gkd-aidl",
    ":gkd-app",
    ":gkd-db",
    ":gkd-hidden-api",
    ":gkd-priv-ui",
    ":gkd-selector",
)

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven("https://jitpack.io") {
            content {
                includeGroup("com.github.getActivity")
                includeGroup("com.github.DylanCaiCoding")
            }
        }
    }
}
