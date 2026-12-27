import dev.detekt.gradle.Detekt
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import javax.inject.Inject

// An example of extending the library with your own storage: a JournalStore and a SnapshotStore on Redis, through
// Lettuce. Other builds can use it as `dev.alessandrojcm:journal-redis` (the project's name). The `demo` source set
// is a runnable agent that crashes mid-program and recovers with its journal and snapshots in Redis; it is not part
// of the artifact.
plugins {
    kotlin("jvm")
    // For the demo's tool arguments.
    kotlin("plugin.serialization")
    id("dev.detekt")
    `java-library`
}

group = "dev.alessandrojcm"
version = "0.1.0"

kotlin {
    jvmToolchain(27)
    explicitApi()

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    returnValueCheckerMode = ReturnValueCheckerMode.Full

    compilerOptions {
        allWarningsAsErrors = true
        extraWarnings = true
        progressiveMode = true
    }
}

val demo: SourceSet =
    sourceSets.create("demo") {
        compileClasspath += sourceSets.main.get().output
        runtimeClasspath += sourceSets.main.get().output
    }

dependencies {
    // The store interfaces it implements, and the Redis client its constructors take.
    api(project(":"))
    api(libs.lettuce.core)

    "demoImplementation"(project(":"))
    "demoImplementation"(libs.lettuce.core)
    // Koog's mock LLM, so the demo runs with no API key, and Persistence, which checkpoints the agent graph.
    "demoImplementation"(libs.koog.agents.test)
    "demoImplementation"(testFixtures(project(":")))
    "demoImplementation"(libs.koog.agents.features.snapshot)
    "demoRuntimeOnly"(libs.logback.classic)

    testImplementation(demo.output)
    testImplementation(testFixtures(project(":")))
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.koog.agents.test)
    testImplementation(libs.koog.agents.features.snapshot)
    // A real Redis in Docker, one container per test class, and Toxiproxy in front of it to lose replies.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.toxiproxy)
    testRuntimeOnly(libs.logback.classic)
}

// Code mode loads its native library through JNI, a restricted method the JDK warns about unless allowed.
val codeModeJvmArgs: List<String> = listOf("--enable-native-access=ALL-UNNAMED")

// Testcontainers finds Docker through DOCKER_HOST, its own properties file or the default socket, but not through the
// Docker CLI's current context, which is how Colima, OrbStack and Rancher Desktop are usually selected. When
// DOCKER_HOST is unset, the tests use the current context's endpoint. Inside those VMs the daemon's socket, which
// Testcontainers mounts into its reaper container, is /var/run/docker.sock. With no Docker CLI this is empty, and the
// tests skip; `providers.exec` would fail the build instead, when the configuration cache is stored.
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

val dockerHost: Provider<String> =
    providers.environmentVariable("DOCKER_HOST").orElse(providers.of(DockerContextHost::class) {})

tasks.test {
    useJUnitPlatform()
    jvmArgs(codeModeJvmArgs)
    val inherited = providers.environmentVariable("DOCKER_HOST").isPresent
    val socketOverridden = providers.environmentVariable("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE").isPresent
    val host = dockerHost.orNull?.takeIf { it.isNotEmpty() }
    // Environment variables are not task inputs: without this, results from a run with no Docker, all skipped, would
    // count as up to date in a run that has Docker.
    inputs.property("dockerHost", host.orEmpty())
    if (!inherited && host != null) {
        environment("DOCKER_HOST", host)
        if (host.startsWith("unix://") && !socketOverridden) {
            environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/var/run/docker.sock")
        }
    }
}

// Runs the demo against the Redis at REDIS_URL (default redis://localhost:6379), for example the one in
// docker-compose.yml: `mise run redis:demo`.
tasks.register<JavaExec>("demo") {
    description = "Runs an agent that crashes mid-program and recovers, with its journal and snapshots in Redis"
    group = ApplicationPlugin.APPLICATION_GROUP
    classpath = demo.runtimeClasspath
    mainClass = "dev.alessandrojcm.codemode.redis.demo.MainKt"
    jvmArgs(codeModeJvmArgs)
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
    dependsOn("detektMain", "detektTest", "detektDemo")
}
