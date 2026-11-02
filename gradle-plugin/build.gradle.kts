plugins {
    `java-gradle-plugin`
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    compileOnly(libs.kotlin.gradle.plugin.api)
    // 증분 컴파일 끄기(AbstractKotlinCompile.incremental)가 공개 API에 없어 본체에 의존함. Kotlin 버전을 하나로
    // 고정하고 있어(checkKotlinVersion) 호환 범위는 늘지 않음.
    compileOnly(libs.kotlin.gradle.plugin)

    testImplementation(libs.kotlin.gradle.plugin.api)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

gradlePlugin {
    plugins.create("mutakt") {
        id = "io.github.na2te.mutakt"
        implementationClass = "dev.mutakt.gradle.MutaktGradlePlugin"
    }
}

// TestKit은 테스트 대상 플러그인을 따로 클래스로더에 올림. Kotlin Gradle 플러그인도 같은 클래스로더에 넣어야
// 샘플 프로젝트의 Kotlin 플러그인과 이 플러그인이 같은 API 클래스를 봄. 아니면 클래스가 서로 달라 적용이 실패함.
val testKotlinPlugin = configurations.create("testKotlinPlugin")
dependencies {
    testKotlinPlugin(libs.kotlin.gradle.plugin)
    // 샘플이 mutakt와 함께 적용하는 Kotlin 컴파일러 플러그인도 같은 이유로 넣음.
    testKotlinPlugin(libs.kotlin.serialization.gradle.plugin)
    testKotlinPlugin(libs.kotlin.power.assert.gradle.plugin)
}
tasks.pluginUnderTestMetadata { pluginClasspath.from(testKotlinPlugin) }

// 플러그인이 런타임·러너·컴파일러 플러그인의 좌표와, 컴파일러 플러그인을 만든 Kotlin 버전을 알 수 있게 넣음.
tasks.processResources {
    val coordinates = mapOf(
        "group" to project.group.toString(),
        "version" to project.version.toString(),
        "kotlin" to libs.versions.kotlin.get(),
    )
    inputs.properties(coordinates)
    filesMatching("mutakt.properties") { expand(coordinates) }
}

// 툴체인 호환 테스트에 쓸 JDK 17. 이 PC에 없으면 넘기지 않고, 그 테스트는 건너뜀.
val jdk17 = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) }

tasks.test {
    useJUnitPlatform()
    // 테스트의 샘플 프로젝트가 빌드 안 저장소에서 mutakt 산출물을 받으므로 먼저 publish함.
    // 저장소 경로만 넘기면 Gradle이 산출물 변경을 몰라, 러너만 고쳤을 때 이 테스트를 건너뜀. jar를 입력으로 둠.
    listOf(":runtime", ":compiler-plugin", ":runner").forEach {
        dependsOn("$it:publishAllPublicationsToLocalRepository")
        inputs.files(project(it).tasks.named("jar")).withNormalizer(ClasspathNormalizer::class.java)
    }
    systemProperty("mutakt.repo", rootProject.layout.buildDirectory.dir("repo").get().asFile.path)
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            runCatching { listOf("-Dmutakt.jdk17=${jdk17.get().metadata.installationPath.asFile.path}") }.getOrDefault(emptyList())
        },
    )
}
