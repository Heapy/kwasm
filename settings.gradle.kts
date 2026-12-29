pluginManagement {
    repositories {
        google()
        // Shared GitHub-hosted runners can hit Maven Central's request limit.
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    // Keep compiler, serialization plugin and Gradle plugin dependencies in
    // sync when testing a second compiler or running the CodeQL extractor.
    providers.gradleProperty("kwasm.kotlinVersion").orNull?.let { kotlinVersion ->
        versionCatalogs.create("libs") {
            version("kotlin", kotlinVersion)
        }
    }
    repositories {
        google()
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "kwasm"

include(
    ":annotations",
    ":benchmark-guest",
    ":benchmarks",
    ":bindgen-api",
    ":bindgen-ksp",
    ":bindgen-runtime",
    ":compiler",
    ":component",
    ":core",
    ":footprint-baseline",
    ":footprint-core",
    ":gradle-plugin",
    ":samples-cli",
    ":samples-wasi-cli",
    ":snapshot",
    ":tck",
    ":test-support-wat",
    ":wasi",
    ":wasi-components",
)

project(":annotations").projectDir = file("wasm-annotations")
project(":benchmark-guest").projectDir = file("benchmarks/guest")
project(":benchmarks").projectDir = file("benchmarks")
project(":bindgen-api").projectDir = file("wasm-bindgen-api")
project(":bindgen-ksp").projectDir = file("wasm-bindgen-ksp")
project(":bindgen-runtime").projectDir = file("wasm-bindgen-runtime")
project(":compiler").projectDir = file("wasm-compiler")
project(":component").projectDir = file("wasm-component")
project(":core").projectDir = file("wasm-core")
project(":footprint-baseline").projectDir = file("benchmarks/footprint/baseline")
project(":footprint-core").projectDir = file("benchmarks/footprint/core")
project(":gradle-plugin").projectDir = file("wasm-gradle-plugin")
project(":samples-cli").projectDir = file("wasm-cli")
project(":samples-wasi-cli").projectDir = file("samples/wasi-cli")
project(":snapshot").projectDir = file("wasm-snapshot")
project(":tck").projectDir = file("wasm-tck")
project(":test-support-wat").projectDir = file("wasm-wat")
project(":wasi").projectDir = file("wasm-wasi")
project(":wasi-components").projectDir = file("wasm-wasi-components")

// Hosts can request the precompiled kernels without the experimental code generators.
if (providers.gradleProperty("kwasm.optimizingStudy").orNull == "true") {
    include(":optimizing-study")
    project(":optimizing-study").projectDir = file("benchmarks/optimizing")
}
val vectorStudy = providers.gradleProperty("kwasm.vectorStudy").orNull == "true"
val moduleStudy = providers.gradleProperty("kwasm.moduleStudy").orNull == "true"
if (moduleStudy) {
    include(":module-study")
    project(":module-study").projectDir = file("benchmarks/module-study")
}
if (vectorStudy || moduleStudy || providers.gradleProperty("kwasm.vector").orNull == "true") {
    include(":vector")
    project(":vector").projectDir = file("wasm-vector")
}
if (vectorStudy) {
    include(":vector-study")
    project(":vector-study").projectDir = file("benchmarks/vector-study")
}

if (providers.gradleProperty("kwasm.wasiStudy").orNull == "true") {
    include(":wasi-study")
    project(":wasi-study").projectDir = file("benchmarks/wasi-study")
}

if (providers.gradleProperty("kwasm.compilerPluginStudy").orNull == "true") {
    include(":compiler-plugin-study")
    project(":compiler-plugin-study").projectDir = file("benchmarks/compiler-plugin")
}
