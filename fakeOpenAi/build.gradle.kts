import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinJvm)
    application
}

// A stand-in for OpenAI (docs/chatgpt-symptom.md). The same server runs inside the unit tests, inside the emulator
// tests (so only Java that Android has, no com.sun.net.httpserver) and as a program for checks by hand. Never in the app.
application {
    mainClass = "app.leafdam.fake.MainKt"
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}

dependencies {
    api(libs.kotlinx.serialization.json)
}
