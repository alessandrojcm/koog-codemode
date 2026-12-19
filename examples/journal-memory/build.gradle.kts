import dev.detekt.gradle.Detekt
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

// An example: durable code mode in one process, on the in-memory journal and snapshot stores and LocalSupervisor. An
// agent run that crashes mid-program is retried and resumes the program instead of charging anyone twice. It also runs
// with plain tool calling, where the LLM calls the charge tool itself and the retry starts over, and `compare` runs the
// same crash in both modes against OpenCode Go.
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
    // The OpenAI client for live runs, and the event handler that prints the LLM calls.
    implementation(libs.koog.agents)
    // Persistence, which checkpoints the agent graph so that the next attempt resumes it.
    implementation(libs.koog.agents.features.snapshot)
    // The mock LLM the example runs with by default, so that it needs no network, and code mode's mock programs.
    implementation(libs.koog.agents.test)
    implementation(testFixtures(project(":")))
    runtimeOnly(libs.logback.classic)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

// Code mode loads its native library through JNI, a restricted method the JDK warns about unless allowed.
val codeModeJvmArgs: List<String> = listOf("--enable-native-access=ALL-UNNAMED")

application {
    mainClass = "dev.alessandrojcm.journal.memory.MainKt"
}

tasks.named<JavaExec>("run") {
    jvmArgs(codeModeJvmArgs)
}

tasks.register<JavaExec>("compare") {
    description =
        "Bills five invoices through a crash with and without code mode against OpenCode Go and compares the runs"
    group = ApplicationPlugin.APPLICATION_GROUP
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "dev.alessandrojcm.journal.memory.compare.CompareKt"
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
