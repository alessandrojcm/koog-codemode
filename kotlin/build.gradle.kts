import dev.detekt.gradle.Detekt
import org.jetbrains.dokka.gradle.DokkaExtension
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

// The library: code mode for Koog agents. Other builds use it as `dev.alessandrojcm:koog-codemode`, for example
// through `includeBuild` of this directory.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.detekt)
    alias(libs.plugins.dokka)
    `java-library`
    // JournalStoreContract, SnapshotStoreContract and SupervisorContract: the interfaces' contracts as tests, for
    // implementations in other builds to run.
    `java-test-fixtures`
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
    // Code mode's API is made of Koog types: tools, nodes and tool selection.
    api(libs.koog.agents.core)
    api(libs.kotlinx.coroutines.core)
    // DurableCodeMode checks that Koog's Persistence is installed next to it, and DurableStorage holds its checkpoints.
    api(libs.koog.agents.features.snapshot)
    // The FFI types stay off consumers' compile classpath.
    implementation(project(":ffi"))

    // The library's KDoc and its adapters' in one site. Dokka publishes only the modules listed here, so the library
    // lists itself.
    dokka(project(":"))
    dokka(project(":koog-codemode-jdbc"))
    dokka(project(":koog-codemode-opentelemetry"))
    dokka(project(":koog-codemode-temporal"))

    testFixturesApi(kotlin("test-junit5"))
    testFixturesApi(libs.kotlinx.coroutines.test)
    // mockLLMProgram extends Koog's mock executor.
    testFixturesApi(libs.koog.agents.test)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.koog.agents.test)
    testImplementation(libs.koog.agents.features.event.handler)
    testImplementation(libs.koog.agents.features.opentelemetry)
    testImplementation(libs.koog.agents.features.snapshot)
}

tasks.test {
    useJUnitPlatform()
    // The native library loads through JNI, a restricted method the JDK warns about unless allowed.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// Every project's failing tests print their full assertion message and stack trace, so a CI log says what failed:
// Gradle's short format names only the first frame in the test class, which for a coroutine test is its runTest line.
allprojects {
    tasks.withType<Test>().configureEach {
        testLogging {
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            events("failed")
        }
    }
}

// Publishing to GitHub Packages, which a merge to main does (.github/workflows/publish.yml): every project that applies
// `maven-publish`, which are the library, its adapters and the native library (ffi), as an artifact named after the
// project, with its sources. The version comes from gradle.properties. Credentials come from the Gradle properties
// GitHubPackagesUsername and GitHubPackagesPassword, which CI sets from its token.
allprojects {
    pluginManager.withPlugin("maven-publish") {
        pluginManager.withPlugin("java") {
            extensions.configure<JavaPluginExtension> { withSourcesJar() }
            extensions.configure<PublishingExtension> {
                publications.register<MavenPublication>("maven") { from(components["java"]) }
                repositories.maven {
                    name = "GitHubPackages"
                    url = uri("https://maven.pkg.github.com/alessandrojcm/koog-codemode")
                    credentials(PasswordCredentials::class)
                }
            }
        }
    }
}

// The KDoc site (`mise run docs`, in kotlin/build/dokka/html): the library and each adapter that applies Dokka. Each module's
// page and package descriptions come from its Module.md; declarations link to their source on GitHub and to the KDoc of
// Koog and kotlinx.
allprojects {
    pluginManager.withPlugin("org.jetbrains.dokka") {
        extensions.configure<DokkaExtension> {
            dokkaSourceSets.configureEach {
                includes.from(project.layout.projectDirectory.file("Module.md"))
                sourceLink {
                    localDirectory = rootProject.layout.projectDirectory
                    remoteUrl("https://github.com/alessandrojcm/koog-codemode/blob/main/kotlin")
                    remoteLineSuffix = "#L"
                }
                externalDocumentationLinks.register("koog") {
                    url("https://api.koog.ai/")
                }
                externalDocumentationLinks.register("kotlinx.coroutines") {
                    url("https://kotlinlang.org/api/kotlinx.coroutines/")
                }
                externalDocumentationLinks.register("kotlinx.serialization") {
                    url("https://kotlinlang.org/api/kotlinx.serialization/")
                }
            }
        }
    }
}

dokka {
    // The test fixtures are API too: mockLLMProgram and the contract suites other builds' tests extend. Dokka leaves
    // out every source set but main unless told otherwise.
    dokkaSourceSets.named("testFixtures") {
        suppress = false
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
    dependsOn("detektMain", "detektTest", "detektTestFixtures")
}
