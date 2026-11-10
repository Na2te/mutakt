import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}

// mutakt는 사용자의 Gradle·컴파일러·테스트 JVM에서 돎. Gradle과 Kotlin 컴파일러는 Java 17 이상에서 돌아서 Kotlin 모듈의
// 결과물을 17용으로 냄. 러너만 사용자의 테스트 JVM에서 돌아서, 테스트를 Java 11에서 돌리는 모듈도 쓸 수 있게 11용으로 냄.
// 사용자 앱에 들어가는 런타임은 Java 모듈이라 여기서 빠지고, 더 낮은 Java용으로 따로 냄(runtime/build.gradle.kts).
// 빌드하는 JDK는 17 이상이면 무엇이든 됨. `-Xjdk-release`·`release`는 대상 Java에 없는 JDK API를 쓰면 컴파일 오류를 냄.
subprojects {
    val javaTarget = if (path == ":runner") 11 else 17
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            compilerOptions {
                jvmTarget.set(JvmTarget.fromTarget("$javaTarget"))
                freeCompilerArgs.add("-Xjdk-release=$javaTarget")
            }
        }
        tasks.withType<JavaCompile>().configureEach { options.release.set(javaTarget) }
    }
}

/** 빌드 디렉터리 안의 Maven 저장소. Gradle 플러그인 테스트가 여기서 mutakt 산출물을 받아 씀. */
val localRepo = layout.buildDirectory.dir("repo")

// 사용자 빌드가 의존성으로 받아 가는 세 모듈. Gradle 플러그인은 java-gradle-plugin이 publication을 만들어서
// gradle-plugin/build.gradle.kts에서 따로 설정함. 여기에 넣으면 같은 jar의 publication이 하나 더 생김.
listOf(":runtime", ":compiler-plugin", ":runner").forEach { path ->
    project(path) {
        apply(plugin = "maven-publish")
        // 런타임만 Kotlin 플러그인이 없는 Java 모듈임. Kotlin 모듈을 java 플러그인 기준으로 설정하면 Kotlin 플러그인이
        // 적용되는 도중이라 소스 jar가 두 번 붙음.
        plugins.withId(if (path == ":runtime") "java-library" else "org.jetbrains.kotlin.jvm") {
            extensions.configure<JavaPluginExtension> { withSourcesJar() }
            extensions.configure<PublishingExtension> {
                publications.create<MavenPublication>("maven") {
                    // 모듈 이름만으로는 다른 라이브러리와 겹치기 쉬워 접두어를 붙임.
                    artifactId = "mutakt-${project.name}"
                    from(components["java"])
                }
                repositories.maven(localRepo) { name = "local" }
            }
        }
    }
}
