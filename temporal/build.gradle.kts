import dev.detekt.gradle.Detekt
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

// The Temporal supervisor adapter (ADR 0002): runs each supervised agent session as a Temporal workflow with one
// heartbeating activity, so any worker node can take a session over when the node running it dies. Other builds use it
// as `dev.alessandrojcm:koog-codemode-temporal` (the project's name; see settings.gradle.kts).
plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("dev.detekt")
    id("org.jetbrains.dokka")
    `java-library`
    `maven-publish`
}

group = "dev.alessandrojcm"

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

dependencies {
    // The Supervisor interface this module implements, and the durable exceptions it treats as non-retryable.
    api(project(":"))
    api(libs.temporal.sdk)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    // SupervisorContract, the Supervisor contract as tests.
    testImplementation(testFixtures(project(":")))
    // The in-process Java test server: no Docker and no network at test time.
    testImplementation(libs.temporal.testing)
    testRuntimeOnly(libs.logback.classic)
}

tasks.test {
    useJUnitPlatform()
    // The library's native code loads through JNI, a restricted method the JDK warns about unless allowed; Temporal's
    // protobuf uses sun.misc.Unsafe, which the JDK also warns about.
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
