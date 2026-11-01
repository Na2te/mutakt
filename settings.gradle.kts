rootProject.name = "mutakt"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

include(":runtime")
include(":compiler-plugin")
include(":runner")
include(":gradle-plugin")
