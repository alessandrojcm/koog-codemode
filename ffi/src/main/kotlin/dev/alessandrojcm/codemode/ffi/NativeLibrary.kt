package dev.alessandrojcm.codemode.ffi

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Loads the native library, which this module's JAR carries for the platform it was built on, and for the others a
 * release bundles (see ffi/build.gradle.kts). The bindings call
 * [load] where UniFFI generates `System.loadLibrary` (the build patches it in), so no `java.library.path` is needed.
 *
 * A library file named by the system property [PATH_PROPERTY] is loaded instead, for a platform the JAR has no build
 * for.
 */
internal object NativeLibrary {
    const val PATH_PROPERTY = "koog.codemode.library"
    private const val NAME = "koog_codemode"

    @JvmStatic
    fun load() {
        loadLibrary()
        registerJvm()
    }

    /**
     * Hands the library this JVM, so that the threads it doesn't own attach to it as daemons, and don't keep the JVM
     * running once `main` returns (see `rust/src/jvm.rs`).
     */
    @JvmStatic
    private external fun registerJvm()

    private fun loadLibrary() {
        val override = System.getProperty(PATH_PROPERTY)
        if (override != null) {
            System.load(Path.of(override).toAbsolutePath().toString())
            return
        }
        val fileName = System.mapLibraryName(NAME)
        val resource = "/dev/alessandrojcm/codemode/ffi/${platform()}/$fileName"
        val library =
            NativeLibrary::class.java.getResourceAsStream(resource)
                ?: throw UnsatisfiedLinkError(
                    "koog-codemode has no native library for ${platform()} (no $resource in its JAR). Build it on " +
                        "this platform, or set -D$PATH_PROPERTY to a $fileName built for it.",
                )
        // The JVM loads only from files, so the library is copied out of the JAR first.
        val directory = Files.createTempDirectory("koog-codemode")
        val file = directory.resolve(fileName)
        library.use { Files.copy(it, file, StandardCopyOption.REPLACE_EXISTING) }
        // Deleted in reverse order: the file, then its directory.
        directory.toFile().deleteOnExit()
        file.toFile().deleteOnExit()
        System.load(file.toString())
    }

    /** `<os>-<arch>`, as the build names the directory it bundles the library in. */
    private fun platform(): String {
        val osName = System.getProperty("os.name").lowercase()
        val os =
            when {
                osName.startsWith("mac") -> "macos"
                osName.startsWith("linux") -> "linux"
                osName.startsWith("windows") -> "windows"
                else -> osName
            }
        val arch =
            when (val name = System.getProperty("os.arch")) {
                "aarch64", "arm64" -> "aarch64"
                "amd64", "x86_64" -> "x86_64"
                else -> name
            }
        return "$os-$arch"
    }
}
