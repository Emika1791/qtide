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
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.okhttp)
    // Ed25519 verification for BitChord addon auth (pure-Java RFC 8032, minSdk 26 safe).
    implementation(libs.bouncycastle)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}

tasks.withType<Test>().configureEach {
    // Forward `-Dqtide.live=1` from the Gradle CLI to the test JVM for opt-in live tests.
    System.getProperty("qtide.live")?.let { systemProperty("qtide.live", it) }
}
