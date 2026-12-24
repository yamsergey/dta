plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// What every surface says about a network entry, a JSON value, a rule — decided once, outside any UI toolkit
// and Android-safe (feature 081): the sidecar runs this code in the debug app, the plugin, the CLI and the
// daemon run the same code. Bytecode stays at JVM 11; no java.time, javax.xml, java.net.http or java.nio.file
// (AndroidSafetyTest scans the compiled classes). Android platform + kotlinx-serialization only.
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
    }
}

dependencies {
    api(project(":dta-protocol"))
    api(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}

// The moved tests read the canned answers dta-present's tests share (one copy, not two).
sourceSets.test { resources.srcDir(rootProject.file("dta-present/src/test/resources")) }
