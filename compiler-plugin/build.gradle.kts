plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    sourceSets.main { kotlin.srcDir("src/kotlin24/kotlin") }
    sourceSets.test { kotlin.srcDir(rootProject.file("shared/src/test/kotlin")) }
    compilerOptions {
        optIn.add("org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
    }
}

dependencies {
    compileOnly(libs.kotlin.compiler)

    testImplementation(libs.kotlin.compiler)
    testImplementation(project(":runtime"))
    // Java 타입 사용 어노테이션을 소스 컴파일러가 실행 중에도 읽을 수 있어야 함.
    testImplementation("org.jspecify:jspecify:1.0.0")
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
    // K2 verifies the 400-operator control recursively in this JVM. Give ordinary and
    // instrumented compilations the same stack even when the host default is smaller.
    jvmArgs("-Xss8m")
}

tasks.register<JavaExec>("benchmarkInstrumentation") {
    group = "verification"
    description = "Benchmarks Kotlin comparisons in fresh JVMs against plain code and the previous mutation runtime"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath.filter { it.exists() }
    mainClass.set("dev.mutakt.compiler.InstrumentationBenchmark")
    workingDir(rootProject.projectDir)
}
