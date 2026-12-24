plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
    }
}

dependencies {
    api(project(":dta-protocol"))
    // 077 FR-019: the one-line summary of an event is the one every surface says (T017).
    implementation(project(":dta-present"))
    implementation(project(":dta-present-core"))
    // The injection report says what DTA added to the app (feature 010 US6).
    implementation(project(":dta-inject"))
    // The host store of feature 011 (research R2).
    // The DTA home and its scratch folder (D-179): everything DTA writes for a moment lives under the home.
    implementation(project(":dta-client"))
    implementation(libs.sqlite.jdbc)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.protobuf.java)
    implementation(libs.protobuf.java.util)
    implementation(libs.opentelemetry.proto)
    implementation(libs.wire.schema)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// 077: the recorded layout captures live in dta-protocol's test resources; the overview tests read the same files.
sourceSets.test { resources.srcDir(rootProject.file("dta-protocol/src/test/resources")) }

tasks.test {
    // D-179: a test that resolves the default DTA home never reaches the developer's real one.
    systemProperty("dta.home", layout.buildDirectory.dir("test-dta-home").get().asFile.path)
    useJUnitPlatform()
    // Feature 069: the scale benchmark (DTA_BENCH) needs room for today's in-memory copy.
    maxHeapSize = System.getenv("DTA_TEST_HEAP") ?: "1g"
    testLogging { if (System.getenv("DTA_BENCH") != null) showStandardStreams = true }
    // Feature 076: `-Pstore=session|disk` picks the medium ArchiveScaleBench runs on.
    (findProperty("store") as? String)?.let { systemProperty("dta.bench.store", it) }
}

// 077 T007: the agent server's tests (dta-mcp) drive the dispatcher through the daemon's FakeOperations and FakeSidekick.
val testClassesJar = tasks.register<Jar>("testClassesJar") {
    archiveClassifier.set("test-classes")
    from(sourceSets.test.get().output)
}
configurations.create("testClasses") {
    isCanBeConsumed = true
    isCanBeResolved = false
    outgoing.artifact(testClassesJar)
}
