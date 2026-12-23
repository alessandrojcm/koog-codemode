import dev.detekt.gradle.Detekt
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

// An example: a code-mode agent made durable end to end, with Koog's Persistence, DurableCodeMode on the JDBC journal
// and snapshot stores, and the Temporal supervisor. Its test fails a session over from one worker node to another.
plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("dev.detekt")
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
    implementation(project(":koog-codemode-temporal"))
    // Persistence, which checkpoints the agent graph so that a new attempt resumes it.
    implementation(libs.koog.agents.features.snapshot)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    // The mock LLM, and the event handler that counts its calls.
    testImplementation(libs.koog.agents.test)
    // mockLLMProgram, to mock a code-mode call.
    testImplementation(testFixtures(project(":")))
    testImplementation(libs.koog.agents.features.event.handler)
    // Temporal's in-process test server, and an embedded PostgreSQL: no Docker and no network at test time. zonky
    // ships the amd64 binaries of macOS, Linux and Windows by default; Apple silicon needs its own.
    testImplementation(libs.temporal.testing)
    testImplementation(libs.hikaricp)
    testImplementation(libs.embedded.postgres)
    testImplementation(enforcedPlatform(libs.embedded.postgres.binaries.bom))
    testRuntimeOnly(libs.embedded.postgres.binaries.darwin.arm64v8)
    testRuntimeOnly(libs.postgresql)
    testRuntimeOnly(libs.logback.classic)
}

tasks.test {
    useJUnitPlatform()
    // Code mode loads its native library through JNI, a restricted method the JDK warns about unless allowed;
    // Temporal's protobuf uses sun.misc.Unsafe, which the JDK also warns about.
    jvmArgs("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow")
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
