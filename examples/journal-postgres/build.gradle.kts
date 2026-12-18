import dev.detekt.gradle.Detekt
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import javax.inject.Inject

// An example: durable code mode across two processes on PostgreSQL. Node A starts a session and dies mid-program;
// node B, started afterwards, recovers it from the shared journal, snapshot and agent checkpoints.
plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("dev.detekt")
    application
}

kotlin {
    jvmToolchain(27)

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    returnValueCheckerMode = ReturnValueCheckerMode.Full

    compilerOptions {
        allWarningsAsErrors = true
        extraWarnings = true
        progressiveMode = true
    }
}

dependencies {
    implementation(project(":"))
    implementation(project(":koog-codemode-jdbc"))
    // The event handler that counts LLM calls.
    implementation(libs.koog.agents)
    // Persistence, and Koog's PostgreSQL checkpoint store for it (on Exposed).
    implementation(libs.koog.agents.features.snapshot)
    implementation(libs.koog.agents.features.sql)
    // The mock LLM each node runs with, so that the example needs no network.
    implementation(libs.koog.agents.test)
    implementation(testFixtures(project(":")))
    implementation(libs.hikaricp)
    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.logback.classic)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    // PostgreSQL in Docker, as the example runs it; the test skips without Docker.
    testImplementation(libs.testcontainers.postgresql)
}

// Code mode loads its native library through JNI, a restricted method the JDK warns about unless allowed.
val codeModeJvmArgs: List<String> = listOf("--enable-native-access=ALL-UNNAMED")

application {
    mainClass = "dev.alessandrojcm.journal.postgres.MainKt"
}

tasks.named<JavaExec>("run") {
    jvmArgs(codeModeJvmArgs)
    // Node A exits with a non-zero code on purpose, as a node dying would; the node prints what happened.
    isIgnoreExitValue = true
}

/**
 * The endpoint of the current Docker context, or none. Testcontainers looks for Docker in `DOCKER_HOST` and at the
 * default socket, not in Docker contexts, so with Colima, OrbStack or Rancher Desktop it finds nothing unless told.
 * Without a docker CLI this is empty, and the test skips.
 */
abstract class DockerContextHost : ValueSource<String, ValueSourceParameters.None> {
    @get:Inject
    abstract val exec: ExecOperations

    override fun obtain(): String? {
        val out = ByteArrayOutputStream()
        val result =
            runCatching {
                exec.exec {
                    commandLine("docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}")
                    standardOutput = out
                    errorOutput = OutputStream.nullOutputStream()
                    isIgnoreExitValue = true
                }
            }
        return out.toString().trim().takeIf { result.getOrNull()?.exitValue == 0 && it.isNotEmpty() }
    }
}

tasks.test {
    useJUnitPlatform()
    jvmArgs(codeModeJvmArgs)
    // Whether Docker is there is no input Gradle sees, so a result, skipped or not, says nothing about the next run.
    outputs.upToDateWhen { false }
    outputs.cacheIf("the test depends on Docker") { false }
    // One container: no Ryuk reaper (the test stops its container), and no start-up checks that run containers.
    environment("TESTCONTAINERS_RYUK_DISABLED", "true")
    environment("TESTCONTAINERS_CHECKS_DISABLE", "true")
    // Local values: the configuration cache can't keep references to the build script.
    val dockerHost = providers.environmentVariable("DOCKER_HOST")
    val dockerContextHost = providers.of(DockerContextHost::class) {}
    doFirst {
        val test = this as Test
        if (!dockerHost.isPresent) dockerContextHost.orNull?.let { test.environment("DOCKER_HOST", it) }
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    basePath = rootProject.layout.projectDirectory
    // Not in parallel: with type resolution, detekt analyses every file in one Kotlin Analysis API session, which
    // crashes at random when files are analysed at once (detekt/detekt#9121, KT-88461).
    parallel = false
}

tasks.withType<Detekt>().configureEach {
    reports {
        checkstyle.required = false
        html.required = false
        markdown.required = false
        sarif.required = true
    }
}

// `check` runs the type-resolving detekt tasks; the plain `detekt` task lacks type info and would duplicate them.
tasks.named("check") {
    setDependsOn(dependsOn.filterNot { it is TaskProvider<*> && it.name == "detekt" })
    dependsOn("detektMain", "detektTest")
}
