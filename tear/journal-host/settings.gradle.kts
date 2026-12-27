// The journal store host: a tear host (tear's JSON-lines host protocol) that serves a model test of the JournalStore
// contract against the store you name. A build of its own, outside the library's: it needs tear's Kotlin host helper,
// which tear doesn't publish, so `mise run tear:fetch` unpacks it from tear's release source into tear/build first.
// `mise run tear:journal` does both and runs the test.
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
    // The library's versions, so the host builds against what the library tests with.
    versionCatalogs {
        create("libs") {
            from(files("../../kotlin/gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "journal-host"

// The library and its JDBC adapter, as `dev.alessandrojcm:koog-codemode` and `dev.alessandrojcm:koog-codemode-jdbc`.
// Named, because Gradle names an included build after its directory, and tear's helper below is in a `kotlin` too.
includeBuild("../../kotlin") {
    name = "koog-codemode"
}

// tear's Kotlin host helper, `dev.tear:tear-host`, built from tear's own sources as tear's examples do.
val tearVersion = "0.4.0"
val tearHost = file("../build/tear-$tearVersion/hosts/kotlin")
check(tearHost.isDirectory) {
    "tear's Kotlin host helper is missing from $tearHost: run `mise run tear:fetch` first"
}
includeBuild(tearHost)
