plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(project(":runtime"))
    // Launcher는 사용자 프로젝트의 JUnit 버전을 써야 테스트 엔진과 맞음. 그래서 POM에 넣지 않고,
    // Gradle 플러그인이 사용자 테스트의 Launcher나 엔진과 같은 버전으로 붙여 줌. JUnit 5(Platform 1.x)와 6 양쪽에서 돎.
    // 러너는 Java 11용이라, Gradle이 Java 17용인 JUnit 6을 붙이지 않음. 그래서 JUnit 5로 컴파일하고 시험함.
    compileOnly(platform(libs.junit5.bom))
    compileOnly(libs.junit.launcher)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
}
