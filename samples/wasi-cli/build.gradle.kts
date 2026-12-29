@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

val withComponents = providers.gradleProperty("kwasm.cliComponents").map { it.toBooleanStrict() }.getOrElse(true)

kotlin {
    jvmToolchain(17)
    val jvmHost = jvm()
    iosSimulatorArm64()
    wasmWasi {
        wasmtime()
        binaries.executable()
    }

    for (target in listOf(macosArm64(), linuxArm64(), linuxX64())) {
        target.binaries.executable {
            entryPoint = "io.heapy.kwasm.cli.main"
            baseName = "kwasm"
        }
    }

    sourceSets {
        for (host in listOf(jvmMain.get(), nativeMain.get())) {
            host.kotlin.srcDir("src/hostMain/kotlin")
            host.kotlin.srcDir(if (withComponents) "src/withComponents/kotlin" else "src/preview1/kotlin")
            host.dependencies {
                implementation(project(":wasi"))
                if (withComponents) implementation(project(":wasi-components"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.io.core)
            }
        }
        for (host in listOf(jvmTest.get(), nativeTest.get())) {
            host.kotlin.srcDir("src/hostTest/kotlin")
            host.dependencies {
                implementation(kotlin("test"))
                implementation(project(":snapshot"))
            }
        }
    }

    val jvmProgram = jvmHost.compilations.getByName("main")
    tasks.register<Sync>("stageJvmCommand") {
        from(jvmProgram.output.allOutputs) { into("classes") }
        from(jvmProgram.runtimeDependencyFiles) { into("lib") }
        into(layout.buildDirectory.dir("command"))
    }
}

// Use one linked guest for both hosts. The Native test must consume the
// actual file written by the JVM test, even when Gradle restores cached outputs.
val guest = layout.buildDirectory.file(
    "compileSync/wasmWasi/main/productionExecutable/kotlin/kwasm-samples-wasi-cli.wasm",
)
val checkpoint = layout.buildDirectory.file("jvm-command.kwasm")
val captureCommand = tasks.named<Test>("jvmTest") {
    dependsOn("compileProductionExecutableKotlinWasmWasi")
    inputs.file(guest)
    outputs.file(checkpoint)
}
tasks.withType<KotlinNativeTest>().configureEach {
    dependsOn(captureCommand)
    if (this is KotlinNativeSimulatorTest) {
        // simctl starts its child in a separate working directory.
        environment("SIMCTL_CHILD_KWASM_COMMAND_TEST_DIR", projectDir.absolutePath)
    } else {
        workingDir = projectDir.absolutePath
    }
    inputs.files(guest, checkpoint)
}
