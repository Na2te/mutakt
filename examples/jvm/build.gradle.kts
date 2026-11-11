plugins {
    kotlin("jvm")
    id("io.github.na2te.mutakt")
}
kotlin { jvmToolchain(17) }
dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test { useJUnitPlatform() }
