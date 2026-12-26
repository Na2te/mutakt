plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin.sourceSets.test { kotlin.srcDir(rootProject.file("shared/src/test/kotlin")) }

dependencies {
    // POM에 들어가는 의존성은 사용자 테스트 JVM의 클래스패스에도 덧붙음(MutateTask). 컴파일러 플러그인을 넣으면
    // 사용자 테스트의 ServiceLoader가 그 등록 파일(META-INF/services)까지 찾음.
    implementation(project(":runtime"))
    implementation("net.java.dev.jna:jna-platform:5.17.0")
    // Launcher는 사용자 프로젝트의 JUnit 버전을 써야 테스트 엔진과 맞음. 그래서 POM에 넣지 않고,
    // Gradle 플러그인이 사용자 테스트의 Launcher나 엔진과 같은 버전으로 붙여 줌. JUnit 5(Platform 1.x)와 6 양쪽에서 돎.
    // 러너는 Java 11용이라, Gradle이 Java 17용인 JUnit 6을 붙이지 않음. 그래서 JUnit 5로 컴파일하고 시험함.
    compileOnly(platform(libs.junit5.bom))
    compileOnly(libs.junit.launcher)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit.jupiter)
    // RunningTestsTest가 TestIdentifier를 직접 만듦.
    testImplementation(libs.junit.launcher)
    // 테스트 JVM을 따로 띄워 JUnit 4 `Parameterized`의 실패 식별자를 시험할 때만 씀(FailureIdentityTest).
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
    // 병렬 DataProvider의 실패 식별자도 따로 띄운 테스트 JVM에서만 시험함(FailureIdentityTest).
    testImplementation("org.testng:testng:7.10.2")
    testRuntimeOnly("org.junit.support:testng-engine:1.0.6")
}

val testGradleHome = gradle.gradleHomeDir
tasks.test {
    // Run the CLI against this distribution offline, without downloading another Gradle in the test.
    testGradleHome?.let { systemProperty("mutakt.testGradleHome", it.absolutePath) }
    // JUnit 4·TestNG 테스트는 따로 띄운 테스트 JVM에서만 돎.
    useJUnitPlatform { excludeEngines("junit-vintage", "testng") }
    systemProperty("junit.jupiter.execution.timeout.default", "10m")
}
