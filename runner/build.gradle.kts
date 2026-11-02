plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(project(":runtime"))
    implementation(project(":compiler-plugin"))
    // Launcher는 사용자 프로젝트의 JUnit 버전을 써야 테스트 엔진과 맞음. 그래서 POM에 넣지 않고,
    // Gradle 플러그인이 사용자 테스트의 Launcher나 엔진과 같은 버전으로 붙여 줌. JUnit 5(Platform 1.x)와 6 양쪽에서 돎.
    compileOnly(platform(libs.junit.bom))
    compileOnly(libs.junit.launcher)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
}
