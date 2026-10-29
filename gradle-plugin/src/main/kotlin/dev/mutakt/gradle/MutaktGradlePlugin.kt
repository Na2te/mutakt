package dev.mutakt.gradle

import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import java.util.Properties

private val VERSION = Properties().run {
    MutaktGradlePlugin::class.java.getResourceAsStream("/mutakt.properties")!!.use(::load)
    getProperty("version")
}

/** Mutants are compiled in only when the build runs with `-Pmutakt=true`; normal builds stay untouched. */
private val Project.mutantsEnabled: Boolean
    get() = providers.gradleProperty("mutakt").orNull == "true"

internal fun Project.catalogDir() = layout.buildDirectory.dir("mutakt/catalog")

internal fun Project.catalogFile() = catalogDir().map { it.file("mutants.tsv") }

class MutaktGradlePlugin : KotlinCompilerPluginSupportPlugin {
    override fun apply(target: Project) {
        target.plugins.withId("org.jetbrains.kotlin.jvm") {
            if (target.mutantsEnabled) {
                target.dependencies.add("implementation", "dev.mutakt:mutakt-runtime:$VERSION")
            }
        }
    }

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean =
        kotlinCompilation.name == "main" && kotlinCompilation.target.project.mutantsEnabled

    override fun getCompilerPluginId() = "dev.mutakt"

    override fun getPluginArtifact() = SubpluginArtifact("dev.mutakt", "mutakt-compiler-plugin", VERSION)

    override fun applyToCompilation(kotlinCompilation: KotlinCompilation<*>): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        // Declared as an output so a build-cache hit restores the catalog along with the classes.
        // A directory, not the file: Kotlin compile tasks recreate every output as a directory.
        kotlinCompilation.compileTaskProvider.configure { it.outputs.dir(project.catalogDir()) }
        return project.catalogFile().map {
            listOf(SubpluginOption("enabled", "true"), SubpluginOption("catalog", it.asFile.path))
        }
    }
}
