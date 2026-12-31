pluginManagement {
    repositories {
        // Optional only for maintainers testing a local release candidate.
        providers.gradleProperty("mutaktRepository").orNull?.let { maven(it) }
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        kotlin("jvm") version providers.gradleProperty("kotlinVersion").getOrElse("2.4.21")
        id("io.github.na2te.mutakt") version providers.gradleProperty("mutaktVersion").get()
    }
}
dependencyResolutionManagement {
    repositories {
        providers.gradleProperty("mutaktRepository").orNull?.let { maven(it) }
        mavenCentral()
    }
}
rootProject.name = "mutakt-example"
