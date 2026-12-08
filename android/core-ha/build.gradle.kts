// Home Assistant WebSocket + REST client (T6). Pure Kotlin/JVM (OkHttp + coroutines),
// so it can be tested with MockWebServer without Android.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget = JvmTarget.JVM_17 }
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.mockwebserver)
}

// Live tests against the dev Home Assistant (T2) are kept out of `test`/`build`.
// Run: ./gradlew :core-ha:integrationTest   (needs HA_URL and ../ha-dev/.token; skipped otherwise)
tasks.test {
    filter { excludeTestsMatching("*IntegrationTest") }
}

val haTokenFile = rootProject.layout.projectDirectory.file("../ha-dev/.token").asFile.absolutePath
val integrationTest by tasks.registering(Test::class) {
    description = "Runs tests against the live dev Home Assistant."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching("*IntegrationTest") }
    environment("HA_TOKEN_FILE", haTokenFile)
    outputs.upToDateWhen { false }
}
