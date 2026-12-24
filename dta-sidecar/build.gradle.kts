import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

// DTA on the phone (feature 081): an on-device UI in its own process (:dta) next to a debug app, a guest like the
// sidekick. Android platform views and DTA's own modules only; no AndroidX, no Material, no third-party library
// (NoThirdPartyDepsTest). Consumed as `debugImplementation`, like the sidekick.
android {
    namespace = "io.yamsergey.dta.sidecar"
    compileSdk = 34

    // Unit tests run on the JVM against Android's stubs: platform calls answer defaults.
    testOptions { unitTests.isReturnDefaultValues = true }

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
    }
}

dependencies {
    implementation(project(":dta-sidekick"))
    implementation(project(":dta-protocol"))
    implementation(project(":dta-present-core"))
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

/** What the sidecar's runtime classpath is made of, as "parent -> child" lines: NoThirdPartyDepsTest reads it. */
abstract class WriteRuntimeGraph : DefaultTask() {
    @get:Input
    abstract val root: Property<ResolvedComponentResult>

    @get:OutputFile
    abstract val out: RegularFileProperty

    @TaskAction
    fun write() {
        fun name(c: ResolvedComponentResult): String {
            val id = c.id
            return if (id is ProjectComponentIdentifier) "project ${id.projectPath}" else c.moduleVersion?.let { "${it.group}:${it.name}" } ?: id.displayName
        }
        val lines = sortedSetOf<String>()
        val seen = HashSet<ResolvedComponentResult>()
        fun walk(c: ResolvedComponentResult) {
            if (!seen.add(c)) return
            c.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { d ->
                lines += "${name(c)} -> ${name(d.selected)}"
                walk(d.selected)
            }
        }
        walk(root.get())
        out.get().asFile.apply { parentFile.mkdirs() }.writeText("root ${name(root.get())}\n" + lines.joinToString("\n") + "\n")
    }
}

val runtimeGraph = tasks.register<WriteRuntimeGraph>("writeRuntimeGraph") {
    root.set(configurations.named("debugRuntimeClasspath").flatMap { c -> c.incoming.resolutionResult.rootComponent })
    out.set(layout.buildDirectory.file("sidecar/runtime-graph.txt"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    dependsOn(runtimeGraph, "processDebugManifest")
    systemProperty("dta.sidecar.manifest", layout.buildDirectory.file("intermediates/merged_manifest/debug/processDebugManifest/AndroidManifest.xml").get().asFile.path)
    systemProperty("dta.sidecar.graph", runtimeGraph.flatMap { it.out }.get().asFile.path)
    systemProperty("dta.sidecar.res", file("src/main/res").path)
    systemProperty("dta.sidecar.classes", layout.buildDirectory.dir("tmp/kotlin-classes/debug").get().asFile.path)
}
