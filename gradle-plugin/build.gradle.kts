plugins {
    `java-gradle-plugin`
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    compileOnly(libs.kotlin.gradle.plugin.api)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

gradlePlugin {
    plugins.create("mutakt") {
        id = "dev.mutakt"
        implementationClass = "dev.mutakt.gradle.MutaktGradlePlugin"
    }
}

// TestKit loads the plugin under test in its own class loader; the Kotlin plugin has to
// live there too, or the sample's Kotlin plugin and ours see different API classes.
val testKotlinPlugin = configurations.create("testKotlinPlugin")
dependencies { testKotlinPlugin(libs.kotlin.gradle.plugin) }
tasks.pluginUnderTestMetadata { pluginClasspath.from(testKotlinPlugin) }

tasks.processResources {
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("mutakt.properties") { expand("version" to version) }
}

tasks.test {
    useJUnitPlatform()
    listOf(":runtime", ":compiler-plugin", ":runner").forEach { dependsOn("$it:publishAllPublicationsToLocalRepository") }
    systemProperty("mutakt.repo", rootProject.layout.buildDirectory.dir("repo").get().asFile.path)
}
