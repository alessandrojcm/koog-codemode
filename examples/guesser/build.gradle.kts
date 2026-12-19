import dev.detekt.gradle.Detekt
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

// An example: a port of Koog's Guesser notebook. The agent either asks its yes/no questions itself, one per LLM round
// trip as the notebook does, or, in code mode (the default), writes the whole binary search as one program.
plugins {
    kotlin("jvm")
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
    runtimeOnly(libs.logback.classic)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.koog.agents.test)
    // mockLLMProgram, to mock a code-mode call.
    testImplementation(testFixtures(project(":")))
}

// Code mode loads its native library through JNI, a restricted method the JDK warns about unless allowed.
val codeModeJvmArgs: List<String> = listOf("--enable-native-access=ALL-UNNAMED")

application {
    mainClass = "dev.alessandrojcm.guesser.MainKt"
}

tasks.named<JavaExec>("run") {
    jvmArgs(codeModeJvmArgs)
}

tasks.register<JavaExec>("compare") {
    description = "Guesses a scripted number with and without code mode against OpenCode Go and compares the runs"
    group = ApplicationPlugin.APPLICATION_GROUP
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "dev.alessandrojcm.guesser.compare.CompareKt"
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
