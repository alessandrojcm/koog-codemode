import dev.detekt.gradle.Detekt
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

// The JDBC adapter: a JournalStore and a SnapshotStore on PostgreSQL, for durable program runs shared by several
// nodes. Other builds use it as `dev.alessandrojcm:koog-codemode-jdbc` (the project's name; see settings.gradle.kts).
plugins {
    kotlin("jvm")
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
    // The store interfaces it implements. Plain JDBC needs no driver at compile time: users bring the PostgreSQL
    // driver and a DataSource.
    api(project(":"))

    testImplementation(testFixtures(project(":")))
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.hikaricp)
    // A real PostgreSQL, run from binaries in a JAR: no Docker, no network at test time. zonky ships the amd64
    // binaries of macOS, Linux and Windows by default; Apple silicon needs its own.
    testImplementation(libs.embedded.postgres)
    testImplementation(enforcedPlatform(libs.embedded.postgres.binaries.bom))
    testRuntimeOnly(libs.embedded.postgres.binaries.darwin.arm64v8)
    testRuntimeOnly(libs.postgresql)
    testRuntimeOnly(libs.logback.classic)
}

tasks.test {
    useJUnitPlatform()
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
