plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}

/** 빌드 디렉터리 안의 Maven 저장소. Gradle 플러그인 테스트가 여기서 mutakt 산출물을 받아 씀. */
val localRepo = layout.buildDirectory.dir("repo")

// 사용자 빌드가 의존성으로 받아 가는 세 모듈. Gradle 플러그인은 java-gradle-plugin이 따로 publish함.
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
