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
include(":compiler-plugin-25")
include(":runner")
include(":gradle-plugin")
