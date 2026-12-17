import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

// A tear host serving the JournalStore model test (JournalStoreTest): `tear test --host` starts the script
// `installDist` writes, with the store to test as its argument.
plugins {
    alias(libs.plugins.kotlin.jvm)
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
    implementation("dev.alessandrojcm:koog-codemode:0.1.0")
    implementation("dev.alessandrojcm:koog-codemode-jdbc:0.1.0")
    implementation("dev.tear:tear-host:0.1.0")
    implementation(libs.kotlinx.coroutines.core)

    // The JDBC store's database: an embedded PostgreSQL, as the JDBC adapter's own tests use, so no Docker.
    implementation(libs.hikaricp)
    implementation(libs.embedded.postgres)
    implementation(enforcedPlatform(libs.embedded.postgres.binaries.bom))
    runtimeOnly(libs.embedded.postgres.binaries.darwin.arm64v8)
    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.logback.classic)
}

application {
    applicationName = "journal-host"
    mainClass = "dev.alessandrojcm.codemode.tear.journal.MainKt"
    // The library loads its native code at first use; the stores never reach it, but the JDK warns about JNI otherwise.
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}
