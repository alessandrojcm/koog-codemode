import dev.detekt.gradle.Detekt
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

// An example: Koog's Banking notebook, ported to code mode. A routing graph classifies the request and sends it to a
// transfers subgraph or a transaction-analysis subgraph; both do their tool-heavy work as one `run_code` program. The
// transfers subgraph is durable: DurableCodeMode journals each program run, and the send-money tool dedupes on its call
// key so a transfer never runs twice across a crash.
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
    implementation(project(":examples:support"))
    // The OpenAI client (OpenCode Go speaks Chat Completions) and the event handler feature.
    implementation(libs.koog.agents)
    // Persistence, which checkpoints the agent graph so a supervised attempt resumes where the last one died.
    implementation(libs.koog.agents.features.snapshot)
    runtimeOnly(libs.logback.classic)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    // The mock LLM, and the event handler that observes tool calls.
    testImplementation(libs.koog.agents.test)
    // mockLLMProgram, to mock a code-mode call.
    testImplementation(testFixtures(project(":")))
    testImplementation(libs.koog.agents.features.event.handler)
}

// Code mode loads its native library through JNI, a restricted method the JDK warns about unless allowed.
val codeModeJvmArgs: List<String> = listOf("--enable-native-access=ALL-UNNAMED")

application {
    mainClass = "dev.alessandrojcm.banking.MainKt"
}

tasks.named<JavaExec>("run") {
    jvmArgs(codeModeJvmArgs)
}

tasks.test {
    useJUnitPlatform()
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
    dependsOn("detektMain", "detektTest")
}
