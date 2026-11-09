import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}

// mutakt는 사용자의 Gradle·컴파일러·앱·테스트 JVM에서 돎. Java 17 이상이면 어디서든 돌도록 결과물을 17용으로 냄.
// 빌드하는 JDK는 17 이상이면 무엇이든 됨. `-Xjdk-release`·`release`는 17에 없는 JDK API를 쓰면 컴파일 오류를 냄.
subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_17)
                freeCompilerArgs.add("-Xjdk-release=17")
            }
        }
        tasks.withType<JavaCompile>().configureEach { options.release.set(17) }
    }
}

/** 빌드 디렉터리 안의 Maven 저장소. Gradle 플러그인 테스트가 여기서 mutakt 산출물을 받아 씀. */
val localRepo = layout.buildDirectory.dir("repo")

// 사용자 빌드가 의존성으로 받아 가는 세 모듈. Gradle 플러그인은 java-gradle-plugin이 publication을 만들어서
// gradle-plugin/build.gradle.kts에서 따로 설정함. 여기에 넣으면 같은 jar의 publication이 하나 더 생김.
listOf(":runtime", ":compiler-plugin", ":runner").forEach { path ->
    project(path) {
        apply(plugin = "maven-publish")
        plugins.withId("org.jetbrains.kotlin.jvm") {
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
