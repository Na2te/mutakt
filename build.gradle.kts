plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}

/** Repository inside the build that end-to-end tests resolve mutakt artifacts from. */
val localRepo = layout.buildDirectory.dir("repo")

listOf(":runtime", ":compiler-plugin", ":runner").forEach { path ->
    project(path) {
        apply(plugin = "maven-publish")
        plugins.withId("org.jetbrains.kotlin.jvm") {
            extensions.configure<JavaPluginExtension> { withSourcesJar() }
            extensions.configure<PublishingExtension> {
                publications.create<MavenPublication>("maven") {
                    artifactId = "mutakt-${project.name}"
                    from(components["java"])
                }
                repositories.maven(localRepo) { name = "local" }
            }
        }
    }
}
