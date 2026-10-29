plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":runtime"))
    implementation(project(":compiler-plugin"))
    implementation(platform(libs.junit.bom))
    implementation(libs.junit.launcher)

    testImplementation(libs.junit.jupiter)
}

tasks.test {
    useJUnitPlatform()
}
