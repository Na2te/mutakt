import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    `java-gradle-plugin`
    `maven-publish`
    alias(libs.plugins.kotlin.jvm)
}

// kotlin-stdlib은 컴파일에만 씀. 플러그인은 사용자의 Gradle에 든 표준 라이브러리로 돎. 배포 의존성에 넣으면
// 사용자의 build-logic(kotlin-dsl)에서 표준 라이브러리가 더 새 버전으로 올라감. 그러면 Gradle에 든 Kotlin이 읽지 못해
// 컴파일이 멈춤.
extra["kotlin.stdlib.default.dependency"] = "false"

dependencies {
    compileOnly(kotlin("stdlib"))
    // Kotlin Gradle 플러그인은 API에만 의존함. 루트에 serialization만 둔 빌드 등에서는 mutakt에 API만 보임.
    // 그때 본체(kotlin-gradle-plugin) 클래스를 쓰면 변이 빌드가 NoClassDefFoundError로 멈춤.
    // API도 배포 의존성에 넣지 않음. 넣으면 그 BOM이 사용자의 Kotlin 플러그인 버전을 말없이 올림.
    compileOnly(libs.kotlin.gradle.plugin.api)
    compileOnly("org.jetbrains.kotlin:kotlin-build-tools-api:${libs.versions.kotlin.get()}")

    testImplementation(libs.kotlin.gradle.plugin.api)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

// build-logic(kotlin-dsl)은 Gradle에 든 Kotlin으로 이 플러그인을 읽어 컴파일함. 지원하는 가장 낮은 Gradle 8.3의
// Kotlin 1.9도 읽도록 Kotlin 2.4.21이 받는 가장 낮은 2.0으로 냄. 지원 중단 경고가 나옴. Gradle 8.3의 표준 라이브러리도
// 1.9라 2.0에 새로 생긴 API는 쓰지 않음. GradleCompatibilityTest가 Gradle 8.3에서 확인함.
tasks.compileKotlin {
    compilerOptions {
        languageVersion.set(KotlinVersion.KOTLIN_2_0)
        apiVersion.set(KotlinVersion.KOTLIN_2_0)
    }
}

gradlePlugin {
    plugins.create("mutakt") {
        id = "io.github.na2te.mutakt"
        implementationClass = "dev.mutakt.gradle.MutaktGradlePlugin"
        displayName = "mutakt"
        description = "Mutation testing for Kotlin"
    }
}

java { withSourcesJar() }

// java-gradle-plugin은 maven-publish가 있어야 플러그인 jar와 marker의 publication을 만듦. 없으면 publish는 성공해도
// 플러그인이 빠짐. marker는 Gradle이 `id(...) version ...`으로 적은 플러그인을 찾을 때 받는 POM임. jar의 좌표가 들어 있음.
publishing {
    // java-gradle-plugin이 이 이름의 publication에 jar를 넣음. 다른 세 모듈처럼 접두어를 붙임.
    publications.create<MavenPublication>("pluginMaven") { artifactId = "mutakt-gradle-plugin" }
    repositories.maven(rootProject.layout.buildDirectory.dir("repo")) { name = "local" }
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

// The marker remains common. The project's compiler determines which compiler artifact it needs.
val compiler25Artifact = rootProject.extra["compiler25Artifact"] as String
tasks.processResources {
    val coordinates = mapOf(
        "group" to project.group.toString(),
        "version" to project.version.toString(),
        "kotlin" to libs.versions.kotlin.get(),
        "kotlin25" to libs.versions.kotlin25.get(),
        "compiler25" to compiler25Artifact,
    )
    inputs.properties(coordinates)
    filesMatching("mutakt.properties") { expand(coordinates) }
}

tasks.test {
    useJUnitPlatform {
        if (providers.gradleProperty("androidTests").orNull != "true") excludeTags("android")
    }
    providers.gradleProperty("mutaktCiTestShard").orNull?.let { shard ->
        val parts = requireNotNull(Regex("""([1-9]\d*)/([1-9]\d*)""").matchEntire(shard)) {
            "Expected mutaktCiTestShard as index/count, got $shard"
        }
        val index = parts.groupValues[1].toInt()
        val count = parts.groupValues[2].toInt()
        require(index <= count) { "Test shard $index exceeds the shard count $count" }
        inputs.property("mutaktCiTestShard", shard)
        // Keep every outer class and its nested classes together, including newly added test classes.
        exclude { candidate ->
            val outer = candidate.relativePath.pathString.substringBefore('$').removeSuffix(".class")
            !candidate.isDirectory && Math.floorMod(outer.hashCode(), count) + 1 != index
        }
        testLogging.events("passed", "skipped", "failed")
    }
    val androidExample = rootProject.layout.projectDirectory.dir("examples/android")
    inputs.files(fileTree(androidExample) { exclude("build/**", ".gradle/**", ".kotlin/**", "local.properties") })
    systemProperty("mutakt.androidExample", androidExample.asFile.path)
    // 멈춘 테스트가 CI 작업 제한까지 가지 않게 함. TestKit 호출은 interrupt에 반응한다는 보장이 없어 별도 스레드에서 잼.
    systemProperty("junit.jupiter.execution.timeout.default", "30m")
    systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
    // 테스트의 샘플 프로젝트가 빌드 안 저장소에서 mutakt 산출물을 받으므로 먼저 publish함.
    // 저장소 경로만 넘기면 Gradle이 산출물 변경을 몰라, 러너만 고쳤을 때 이 테스트를 건너뜀. jar를 입력으로 둠.
    listOf(":runtime", ":compiler-plugin", ":compiler-plugin-25", ":runner").forEach {
        dependsOn("$it:publishAllPublicationsToLocalRepository")
        inputs.files(project(it).tasks.named("jar")).withNormalizer(ClasspathNormalizer::class.java)
    }
    // PublishedPluginTest는 이 플러그인도 그 저장소에서 ID와 버전으로 받음.
    dependsOn("publishAllPublicationsToLocalRepository")
    systemProperty("mutakt.repo", rootProject.layout.buildDirectory.dir("repo").get().asFile.path)
    // 툴체인 호환 테스트에 쓸 JDK 17·11. 이 PC에 없는 JDK는 넘기지 않고, 그 JDK의 테스트는 건너뜀.
    val testJdks = listOf(17, 11).associateWith { version ->
        javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(version)) }
    }
    val availableJdkArgs = providers.provider {
        testJdks.mapNotNull { (version, jdk) ->
            runCatching { "-Dmutakt.jdk$version=${jdk.get().metadata.installationPath.asFile.path}" }.getOrNull()
        }
    }
    jvmArgumentProviders.add(CommandLineArgumentProvider { availableJdkArgs.get() })
    // GradleCompatibilityTest의 build-logic이 받는 mutakt. 배포한 플러그인을 받을 때와 같은 클래스와 런타임 의존성임.
    val plugin = sourceSets.main.get().runtimeClasspath
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dmutakt.plugin=${plugin.asPath}") })
}
