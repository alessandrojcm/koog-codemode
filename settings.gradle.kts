pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    // Downloads the JDK the build's toolchain asks for when the machine has none.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "koog-codemode"

// The native library and its generated UniFFI bindings: an implementation detail of the root project, the library.
include(":ffi")

// The calculator example, built and tested with the library.
include(":examples:calculator")

// The Temporal supervisor adapter, published as koog-codemode-temporal.
include(":temporal")

// The JDBC (PostgreSQL) journal and snapshot stores, for durable program runs shared by several nodes.
include(":jdbc")
