buildscript {
    val kotlinVersion = providers.gradleProperty("kotlinVersion").getOrElse("2.4.21")
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion") }
}
plugins {
    id("com.android.library")
    id("io.github.na2te.mutakt")
}
android {
    namespace = "example.mutakt"
    compileSdk = 36
    defaultConfig { minSdk = 23 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
}
dependencies { testImplementation("junit:junit:4.13.2") }
