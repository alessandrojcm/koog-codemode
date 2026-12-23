// The native library (the repository's rust/, built with cargo) and its generated UniFFI Kotlin bindings, as one JVM
// module whose JAR carries the library for the platform it was built on, and for the platforms in -PnativeLibraries.
//
// The bindings come from UniFFI's experimental JNI backend (see rust/Cargo.toml for why not JNA). They would load the
// library with `System.loadLibrary`, which needs it on `java.library.path`; generateBindings patches that call into
// `NativeLibrary.load()`, which loads the copy in this JAR.
//
// Generated code is not ours to lint: this module has no detekt and keeps compiler warnings as warnings.
plugins {
    kotlin("jvm")
    // Published as koog-codemode-ffi, which the library's POM depends on.
    `maven-publish`
}

group = "dev.alessandrojcm"

kotlin {
    jvmToolchain(27)
}

dependencies {
    // The generated async code runs on coroutines.
    implementation(libs.kotlinx.coroutines.core)
}

// The crate sits outside this Gradle build, at the root of the repository, for other languages to share.
val crateDir: Directory = layout.projectDirectory.dir("../../rust")
val cargoTargetDir: Provider<Directory> = layout.buildDirectory.dir("cargo")
val nativeLibraryDir: Provider<Directory> = cargoTargetDir.map { it.dir("release") }
val libraryFile: Provider<RegularFile> = nativeLibraryDir.map { it.file(System.mapLibraryName("koog_codemode")) }
val isWindows: Boolean = System.getProperty("os.name").lowercase().startsWith("windows")
val bindgenFile: Provider<RegularFile> =
    nativeLibraryDir.map { it.file(if (isWindows) "uniffi-bindgen.exe" else "uniffi-bindgen") }

/** `<os>-<arch>` of the machine building, which cargo builds for. Keep in step with `NativeLibrary.platform()`. */
val platform: String =
    run {
        val osName = System.getProperty("os.name").lowercase()
        val os =
            when {
                osName.startsWith("mac") -> "macos"
                osName.startsWith("linux") -> "linux"
                osName.startsWith("windows") -> "windows"
                else -> error("Unsupported OS: $osName")
            }
        val arch =
            when (val name = System.getProperty("os.arch")) {
                "aarch64", "arm64" -> "aarch64"
                "amd64", "x86_64" -> "x86_64"
                else -> error("Unsupported architecture: $name")
            }
        "$os-$arch"
    }

// One build for the library and the bindings generator: building them apart with different features would rebuild
// the library over itself.
val cargoBuild =
    tasks.register<Exec>("cargoBuild") {
        description = "Builds the native library and uniffi-bindgen with cargo"
        workingDir = crateDir.asFile
        commandLine(
            "cargo",
            "build",
            "--release",
            "--locked",
            "--features",
            "cli",
            "--target-dir",
            cargoTargetDir.get().asFile.absolutePath,
        )
        inputs.files(
            crateDir.file("Cargo.toml"),
            crateDir.file("Cargo.lock"),
            crateDir.file("build.rs"),
            crateDir.file("rust-toolchain.toml"),
        )
        inputs.dir(crateDir.dir("src"))
        outputs.files(libraryFile, bindgenFile)
    }

// The crate's own tests, polling runs by hand: rust/src/delivery_order_tests.rs (in which order tool results reach a
// program) and rust/src/durable_tests.rs (snapshots, resuming from them, stalled replays). They run twice, the second
// time in psychoscript's round-trip test mode, which restores runs into a fresh VM as a resume would. Same cargo, profile and features as cargoBuild, so they reuse its build.
fun registerCargoTest(
    name: String,
    roundTrip: Boolean,
): TaskProvider<Exec> =
    tasks.register<Exec>(name) {
        description =
            if (roundTrip) {
                "Runs the native library's tests in psychoscript's round-trip mode"
            } else {
                "Runs the native library's tests"
            }
        workingDir = crateDir.asFile
        // `--bins` too, though uniffi-bindgen has no tests: with the binary's test target among the units, cargo compiles
        // the dependencies as cargoBuild did and reuses them. With `--lib` alone the test binary is their only user, so
        // under the release profile's LTO cargo compiles them all again, as bitcode only.
        commandLine(
            "cargo",
            "test",
            "--lib",
            "--bins",
            "--quiet",
            "--release",
            "--locked",
            "--features",
            "cli",
            "--target-dir",
            cargoTargetDir.get().asFile.absolutePath,
        )
        // Set either way, so a value in the caller's environment can't change which mode a task tests.
        environment("PSYCHOSCRIPT_ROUNDTRIP", if (roundTrip) "1" else "0")
        inputs.files(
            crateDir.file("Cargo.toml"),
            crateDir.file("Cargo.lock"),
            crateDir.file("build.rs"),
            crateDir.file("rust-toolchain.toml"),
        )
        inputs.dir(crateDir.dir("src"))
        // A record that the tests passed, so an unchanged crate isn't tested again.
        val passed = layout.buildDirectory.file("cargo-test/$name")
        outputs.file(passed)
        doLast { passed.get().asFile.writeText("passed\n") }
        mustRunAfter(cargoBuild)
    }

val cargoTest = registerCargoTest("cargoTest", roundTrip = false)
val cargoTestRoundTrip = registerCargoTest("cargoTestRoundTrip", roundTrip = true)

tasks.named("check") {
    dependsOn(cargoTest, cargoTestRoundTrip)
}

val generateBindings =
    tasks.register<Exec>("generateBindings") {
        description = "Generates the Kotlin bindings of the native library"
        val outDir =
            layout.buildDirectory
                .dir("generated/uniffi/kotlin")
                .get()
                .asFile
        // The JNI backend reads the crate's sources (`src:`), finding them and uniffi.toml through cargo metadata.
        workingDir = crateDir.asFile
        commandLine(bindgenFile.get().asFile.absolutePath, "bindings", "src:koog-codemode", outDir.absolutePath)
        // The generator only adds files: clear out any for declarations that no longer exist.
        doFirst { outDir.deleteRecursively() }
        doLast {
            val scaffolding = outDir.resolve("uniffi/Uniffi.kt")
            val loadLibrary = "System.loadLibrary(\"koog_codemode\")"
            val text = scaffolding.readText()
            check(loadLibrary in text) {
                "$scaffolding no longer calls $loadLibrary; update the patch that makes it load the bundled library"
            }
            scaffolding.writeText(text.replace(loadLibrary, "dev.alessandrojcm.codemode.ffi.NativeLibrary.load()"))
        }
        dependsOn(cargoBuild)
        inputs.files(bindgenFile, crateDir.file("Cargo.toml"), crateDir.file("uniffi.toml"))
        inputs.dir(crateDir.dir("src"))
        outputs.dir(outDir)
    }

/**
 * Libraries built on other platforms, for a JAR that runs on all of them: a directory, relative to this Gradle
 * build's root (the repository's kotlin/), that holds a `<platform>/` directory with the library for each, as this task
 * lays them out. A release (.github/workflows/publish.yml) builds them on their own runners.
 */
val otherNativeLibraries: String? = providers.gradleProperty("nativeLibraries").orNull

// Where NativeLibrary looks for the library: dev/alessandrojcm/codemode/ffi/<platform>/ in the JAR.
val bundleNativeLibrary =
    tasks.register<Sync>("bundleNativeLibrary") {
        description = "Puts the native library among this module's resources"
        from(libraryFile) { into("dev/alessandrojcm/codemode/ffi/$platform") }
        if (otherNativeLibraries != null) {
            from(isolated.rootProject.projectDirectory.dir(otherNativeLibraries)) {
                into("dev/alessandrojcm/codemode/ffi")
            }
        }
        // A library for this platform among the others would replace the one just built.
        duplicatesStrategy = DuplicatesStrategy.FAIL
        into(layout.buildDirectory.dir("generated/native-resources"))
        dependsOn(cargoBuild)
    }

sourceSets.main {
    kotlin.srcDir(generateBindings)
    resources.srcDir(bundleNativeLibrary)
}

publishing.publications.named<MavenPublication>("maven") {
    artifactId = "koog-codemode-ffi"
}

// The sources JAR takes every source directory, resources included: leave the libraries to the JAR.
tasks.named<Jar>("sourcesJar") {
    exclude("**/*.so", "**/*.dylib", "**/*.dll")
}
