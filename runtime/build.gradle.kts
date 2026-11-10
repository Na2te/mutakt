plugins {
    `java-library`
}

// 런타임은 `-Pmutakt=true`일 때 사용자 모듈에 들어감. 사용자 모듈이 대상으로 하는 Java가 이 결과물의 대상보다 낮으면
// Gradle이 받지 않아서, Kotlin이 대상으로 삼을 수 있는 가장 낮은 Java인 8용으로 냄. `release`는 8에 없는 JDK API를
// 쓰면 컴파일 오류를 냄.
tasks.compileJava {
    options.release.set(8)
    // 최근 JDK는 8이 곧 없어질 값이라고 경고함. 없어지면 컴파일 오류로 드러나므로 경고는 끔.
    options.compilerArgs.add("-Xlint:-options")
}

// JDK 17은 소스를 OS 문자셋으로 읽음. 한국어 Windows(MS949)에서는 한글 주석마다 unmappable character 오류를 찍고
// javadoc은 실패해서 UTF-8로 정해 둠.
tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }
tasks.withType<Javadoc>().configureEach { options.encoding = "UTF-8" }

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
}
