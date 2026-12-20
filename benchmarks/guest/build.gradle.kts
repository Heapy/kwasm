@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    wasmWasi {
        wasmtime()
        binaries.executable()
    }

    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }

    // Compile the actual front end into one fixed guest for both host runtimes.
    sourceSets.commonMain {
        kotlin.srcDir("../../wasm-wat/src")
        kotlin.srcDir("../../wasm-core/src/io/heapy/kwasm/binary")
        kotlin.srcDir("../../wasm-core/src/io/heapy/kwasm/ir")
        dependencies { implementation(project(":annotations")) }
    }
}
