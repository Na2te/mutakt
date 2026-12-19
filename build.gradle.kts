import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.gradle.external.javadoc.StandardJavadocDocletOptions
import org.gradle.plugins.signing.SigningExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}

val releaseVersion = providers.gradleProperty("releaseVersion")
val unsignedRelease = providers.gradleProperty("unsignedRelease").map(String::toBoolean).orElse(false)
if (releaseVersion.isPresent) {
    require(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9][A-Za-z0-9.-]*)?").matches(releaseVersion.get()) &&
        !releaseVersion.get().endsWith("-SNAPSHOT")) { "releaseVersion must be a release version, such as 0.2.0; received '${releaseVersion.get()}'" }
    allprojects { version = releaseVersion.get() }
}

// mutakt는 사용자의 Gradle·컴파일러·테스트 JVM에서 돎. Gradle과 Kotlin 컴파일러는 Java 17 이상에서 돌아서 Kotlin 모듈의
// 결과물을 17용으로 냄. 러너만 사용자의 테스트 JVM에서 돌아서, 테스트를 Java 11에서 돌리는 모듈도 쓸 수 있게 11용으로 냄.
// 사용자 앱에 들어가는 런타임은 Java 모듈이라 여기서 빠지고, 더 낮은 Java용으로 따로 냄(runtime/build.gradle.kts).
// 빌드하는 JDK는 17 이상이면 무엇이든 됨. `-Xjdk-release`·`release`는 대상 Java에 없는 JDK API를 쓰면 컴파일 오류를 냄.
subprojects {
    plugins.withId("java") {
        extensions.configure<JavaPluginExtension> { withJavadocJar() }
        tasks.named<Jar>("javadocJar") {
            from(rootProject.files("README.md", "README.ko.md", "ANDROID.md", "RELEASING.md", "RELEASE_NOTES.md", "LICENSE"))
            // 배포하는 docs·examples·keys 파일은 release-files.txt에 적힌 것뿐. 로컬에 놓인 임의의 파일은 들어가지 않음.
            val releaseFiles = rootProject.file("release-files.txt").readLines().map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("#") }
            for (relative in releaseFiles) {
                val source = rootProject.file(relative)
                require(source.isFile) { "Missing release file: $relative" }
                from(source) { into(relative.substringBeforeLast('/')) }
            }
        }
        tasks.withType<Javadoc>().configureEach { (options as StandardJavadocDocletOptions).encoding = "UTF-8" }
    }
    plugins.withId("maven-publish") {
        val publishing = extensions.getByType<PublishingExtension>()
        publishing.repositories.maven(rootProject.layout.buildDirectory.dir("release-repository")) { name = "release" }
        publishing.publications.withType<MavenPublication>().configureEach {
            pom {
                name.set("mutakt ${project.name}")
                description.set("Mutation testing for Kotlin with an opt-in compiler plugin and isolated test runs")
                url.set("https://github.com/Na2te/mutakt")
                licenses { license { name.set("Apache License, Version 2.0"); url.set("https://www.apache.org/licenses/LICENSE-2.0.txt") } }
                developers { developer { id.set("Na2te"); name.set("Na2te"); url.set("https://github.com/Na2te") } }
                scm {
                    connection.set("scm:git:https://github.com/Na2te/mutakt.git")
                    developerConnection.set("scm:git:ssh://git@github.com/Na2te/mutakt.git")
                    url.set("https://github.com/Na2te/mutakt")
                    tag.set(releaseVersion.map { "v$it" }.orElse("HEAD"))
                }
            }
        }
        if (releaseVersion.isPresent) {
            apply(plugin = "signing")
            extensions.configure<SigningExtension> {
                isRequired = !unsignedRelease.get()
                val key = providers.environmentVariable("SIGNING_KEY")
                if (key.isPresent) useInMemoryPgpKeys(key.get(), providers.environmentVariable("SIGNING_PASSWORD").orElse("").get())
                sign(publishing.publications)
            }
        }
    }
    val javaTarget = if (path == ":runner") 11 else 17
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            if (project.path in setOf(":gradle-plugin", ":runner")) {
                sourceSets.getByName("main").kotlin.srcDir(rootProject.file("shared/src/main/kotlin"))
                sourceSets.getByName("test").kotlin.srcDir(rootProject.file("shared/src/lockTest/kotlin"))
                sourceSets.getByName("test").kotlin.srcDir(rootProject.file("shared/src/jvmTest/kotlin"))
            }
            compilerOptions {
                jvmTarget.set(JvmTarget.fromTarget("$javaTarget"))
                freeCompilerArgs.add("-Xjdk-release=$javaTarget")
            }
        }
        tasks.withType<JavaCompile>().configureEach { options.release.set(javaTarget) }
    }
}

tasks.register<Zip>("releaseBundle") {
    group = "publishing"
    description = "Builds a signed Maven Central bundle; unsignedRelease is for local verification only"
    dependsOn(subprojects.map { "${it.path}:publishAllPublicationsToReleaseRepository" })
    archiveFileName.set(releaseVersion.map { "mutakt-$it-central.zip" })
    destinationDirectory.set(layout.buildDirectory.dir("release"))
    from(layout.buildDirectory.dir("release-repository")) { include("**/${releaseVersion.orNull}/*") }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    doFirst { check(releaseVersion.isPresent) { "Supply -PreleaseVersion=VERSION (and signing credentials)" } }
}

/** 빌드 디렉터리 안의 Maven 저장소. Gradle 플러그인 테스트가 여기서 mutakt 산출물을 받아 씀. */
val localRepo = layout.buildDirectory.dir("repo")

// 사용자가 의존성으로 받아 가는 모듈. Gradle 플러그인은 java-gradle-plugin이 publication을 만들어서
// gradle-plugin/build.gradle.kts에서 따로 설정함. 여기에 넣으면 같은 jar의 publication이 하나 더 생김.
val compiler25Artifact = "mutakt-compiler-plugin-kotlin-${libs.versions.kotlin25.get()}"
extra["compiler25Artifact"] = compiler25Artifact
listOf(":runtime", ":compiler-plugin", ":compiler-plugin-25", ":runner").forEach { path ->
    project(path) {
        apply(plugin = "maven-publish")
        // 런타임만 Kotlin 플러그인이 없는 Java 모듈임. Kotlin 모듈을 java 플러그인 기준으로 설정하면 Kotlin 플러그인이
        // 적용되는 도중이라 소스 jar가 두 번 붙음.
        plugins.withId(if (path == ":runtime") "java-library" else "org.jetbrains.kotlin.jvm") {
            extensions.configure<JavaPluginExtension> { withSourcesJar() }
            extensions.configure<PublishingExtension> {
                publications.create<MavenPublication>("maven") {
                    // 모듈 이름만으로는 다른 라이브러리와 겹치기 쉬워 접두어를 붙임.
                    artifactId = if (path == ":compiler-plugin-25") compiler25Artifact else "mutakt-${project.name}"
                    from(components["java"])
                }
                repositories.maven(localRepo) { name = "local" }
            }
        }
    }
}
