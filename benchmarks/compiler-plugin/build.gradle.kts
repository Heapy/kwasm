@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }

kotlin {
    jvmToolchain(17)
    wasmWasi {
        wasmtime()
        binaries.executable()
    }
    val host = jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
            optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
            optIn.add("io.heapy.kwasm.InternalKwasmApi")
        }
    }
    sourceSets.jvmMain {
        kotlin.srcDir("../src/commonMain/kotlin/io/heapy/kwasm/benchmarks/study/plugin")
        dependencies {
            compileOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
            implementation(project(":core"))
            implementation(project(":wasi"))
            implementation(libs.kotlinx.coroutines.core)
        }
    }

    val main = host.compilations.getByName("main")
    tasks.register<Sync>("stagePlugin") {
        from(main.output.allOutputs) { into("classes") }
        from(main.runtimeDependencyFiles) { into("lib") }
        into(layout.buildDirectory.dir("stage"))
    }
}
