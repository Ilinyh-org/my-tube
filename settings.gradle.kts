rootProject.name = "my-tube"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

include(":core")
include(":crypto")
include(":db")
include(":composeApp")
include(":providers")
