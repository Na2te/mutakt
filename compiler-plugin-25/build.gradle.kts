import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi

plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Keep a single Gradle plugin on the build classpath. Only this module uses the 2.5 compiler.
val version25 = libs.versions.kotlin25.get()
val common = rootProject.file("compiler-plugin/src")
kotlin {
    @OptIn(ExperimentalBuildToolsApi::class, ExperimentalKotlinGradlePluginApi::class)
    compilerVersion.set(version25)
    coreLibrariesVersion = version25
    sourceSets.main { kotlin.srcDir(common.resolve("main/kotlin")) }
    sourceSets.test { kotlin.srcDirs(common.resolve("test/kotlin"), rootProject.file("shared/src/test/kotlin")) }
    compilerOptions.optIn.add("org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
}
sourceSets.main { resources.srcDir(common.resolve("main/resources")) }
sourceSets.test { java.srcDir(common.resolve("test/java")) }

// KGP injects its own scripting plugin even for plain .kt files. Its registrar must match kotlinc.
configurations.matching { it.name.startsWith("kotlinCompilerPluginClasspath") }.configureEach {
    resolutionStrategy.force("org.jetbrains.kotlin:kotlin-scripting-compiler-embeddable:$version25")
}

dependencies {
    val compiler = "org.jetbrains.kotlin:kotlin-compiler-embeddable:$version25"
    compileOnly(compiler)
    testImplementation(compiler)
    testImplementation(project(":runtime"))
    testImplementation("org.jspecify:jspecify:1.0.0")
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("-Xss8m")
}
