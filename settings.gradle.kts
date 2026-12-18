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

// The examples, built and tested with the library: the calculator, a tone-analysis fan-out, the number-guessing agent,
// Koog's CustomSubgraph example with its research subgraph in code mode, and durable code mode failing over between
// nodes.
include(":examples:calculator")
include(":examples:tone")
include(":examples:guesser")
include(":examples:durable")
// Koog's Banking notebook, ported to code mode with durable transfers.
include(":examples:banking")
// Koog's SubgraphWithTask project generator in code mode, with durable side effects.
include(":examples:projectgen")
include(":examples:custom-subgraph")
// Durable code mode on its existing journal stores: in memory in one process, and on PostgreSQL across two processes.
include(":examples:journal-memory")
include(":examples:journal-postgres")
// What the examples share: OpenCode Go for live runs.
include(":examples:support")
// Extending the library with your own storage: a journal and snapshot store on Redis, tested against Redis in Docker.
include(":examples:journal-redis")

// The adapter modules are named after their artifacts, so that a composite build (`includeBuild`), which substitutes
// projects by `group:projectName`, resolves `dev.alessandrojcm:koog-codemode-<adapter>` with no substitution rules.
// Their directories keep the short names.

// The Temporal supervisor adapter.
include(":koog-codemode-temporal")
project(":koog-codemode-temporal").projectDir = file("temporal")

// The JDBC (PostgreSQL) journal and snapshot stores, for durable program runs shared by several nodes.
include(":koog-codemode-jdbc")
project(":koog-codemode-jdbc").projectDir = file("jdbc")

// Durable program runs on Koog's OpenTelemetry spans.
include(":koog-codemode-opentelemetry")
project(":koog-codemode-opentelemetry").projectDir = file("opentelemetry")
