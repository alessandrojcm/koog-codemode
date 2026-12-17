// The native library (rust/, built with cargo) and its generated UniFFI Kotlin bindings, as one JVM module whose JAR
// carries the library for the platform it was built on.
//
// The bindings come from UniFFI's experimental JNI backend (see rust/Cargo.toml for why not JNA). They would load the
// library with `System.loadLibrary`, which needs it on `java.library.path`; generateBindings patches that call into
// `NativeLibrary.load()`, which loads the copy in this JAR.
//
// Generated code is not ours to lint: this module has no detekt and keeps compiler warnings as warnings.
plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(27)
}

dependencies {
    // The generated async code runs on coroutines.
    implementation(libs.kotlinx.coroutines.core)
}

val crateDir: Directory = layout.projectDirectory.dir("rust")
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

// Where NativeLibrary looks for the library: dev/alessandrojcm/codemode/ffi/<platform>/ in the JAR.
val bundleNativeLibrary =
    tasks.register<Sync>("bundleNativeLibrary") {
        description = "Puts the native library among this module's resources"
        from(libraryFile) { into("dev/alessandrojcm/codemode/ffi/$platform") }
        into(layout.buildDirectory.dir("generated/native-resources"))
        dependsOn(cargoBuild)
    }

sourceSets.main {
    kotlin.srcDir(generateBindings)
    resources.srcDir(bundleNativeLibrary)
}
