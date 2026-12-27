import dev.detekt.gradle.Detekt
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

// The OpenTelemetry adapter: puts each durable program run's report on the run_code span of Koog's OpenTelemetry
// feature. Other builds use it as `dev.alessandrojcm:koog-codemode-opentelemetry` (the project's name; see
// settings.gradle.kts).
plugins {
    kotlin("jvm")
    // The test tool's arguments are @Serializable.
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
    // The durable program run reports it listens to.
    api(project(":"))
    // ProgramRunSpanAdapter is one of Koog's span adapters.
    api(libs.koog.agents.features.opentelemetry)

    testImplementation(testFixtures(project(":")))
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.koog.agents.test)
}

tasks.test {
    useJUnitPlatform()
    // The native library loads through JNI, a restricted method the JDK warns about unless allowed.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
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
