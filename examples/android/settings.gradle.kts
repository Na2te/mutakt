pluginManagement {
    repositories {
        providers.gradleProperty("mutaktRepository").orNull?.let { maven(it) }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("com.android.library") version providers.gradleProperty("agpVersion").getOrElse("9.4.1")
        id("io.github.na2te.mutakt") version providers.gradleProperty("mutaktVersion").getOrElse("0.2.0")
    }
}
dependencyResolutionManagement {
    repositories {
        providers.gradleProperty("mutaktRepository").orNull?.let { maven(it) }
        google()
        mavenCentral()
    }
}
rootProject.name = "mutakt-android-example"
