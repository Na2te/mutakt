plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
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
}

tasks.register<JavaExec>("benchmarkInstrumentation") {
    group = "verification"
    description = "Benchmarks Kotlin comparisons in fresh JVMs against plain code and the previous mutation runtime"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath.filter { it.exists() }
    mainClass.set("dev.mutakt.compiler.InstrumentationBenchmark")
    workingDir(rootProject.projectDir)
}
