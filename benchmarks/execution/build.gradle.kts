plugins {
    kotlin("jvm")
    id("io.github.na2te.mutakt")
}

kotlin { jvmToolchain(17) }
dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform { excludeTags("excluded") }
    systemProperty("bench.rows", providers.gradleProperty("benchRows").get())
    systemProperty("bench.labelLength", providers.gradleProperty("benchLabelLength").get())
    systemProperty("bench.witness", providers.gradleProperty("benchWitness").get())
}
mutakt {
    testExecution.set(providers.gradleProperty("benchMode"))
}

tasks.named("mutate") {
    val timing = layout.buildDirectory.file("benchmark-timing.txt")
    var start = 0L
    doFirst { start = System.currentTimeMillis() }
    doLast { timing.get().asFile.writeText("$start\n${System.currentTimeMillis()}\n") }
}
