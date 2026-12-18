@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import java.io.File
import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.Kotlin2JsCompile

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    `maven-publish`
}

val useNewWasmExceptionProposal =
    providers.gradleProperty("kwasm.kotlinWasmUseNewExceptionProposal")
        .map { it.toBooleanStrict() }
        .orElse(true)

kotlin {
    explicitApiWarning()
    jvmToolchain(17)
    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }
    android {
        namespace = "io.heapy.kwasm.bindgen"
        compileSdk = 36
        minSdk = 26
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        withHostTest {}
    }
    jvm { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    iosArm64()
    iosSimulatorArm64()
    linuxArm64()
    linuxX64()
    macosArm64()
    wasmJs {
        nodejs()
    }
    wasmWasi {
        nodejs()
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":annotations"))
            api(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.cbor)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.dependencies {
            implementation(project(":core"))
        }
        // Both guest targets compile the same raw transport probes against their own KSP output.
        wasmJsTest.get().kotlin.srcDir("src/wasmGuestTest/kotlin")
        wasmWasiTest.get().kotlin.srcDir("src/wasmGuestTest/kotlin")
        wasmWasiTest.dependencies {
            implementation(libs.kotlinx.serialization.json)
        }
    }
}

tasks.withType<Kotlin2JsCompile>().configureEach {
    if (name.endsWith("KotlinWasmWasi")) {
        compilerOptions.freeCompilerArgs.add(
            if (useNewWasmExceptionProposal.get()) {
                "-Xwasm-use-new-exception-proposal"
            } else {
                "-Xwasm-use-new-exception-proposal=false"
            },
        )
    }
}

// The test KSP output deliberately links against the bindgen host ABI. The
// stock Kotlin/Wasm Node runners cannot supply those application imports; the
// JVM contract test below links both binaries and verifies their ABI instead.
listOf("wasmJsNodeTest", "wasmWasiNodeTest").forEach { taskName ->
    tasks.named(taskName) {
        enabled = false
    }
}

dependencies {
    add("kspJvmTest", project(":bindgen-ksp"))
    add("kspWasmJsTest", project(":bindgen-ksp"))
    add("kspWasmWasiTest", project(":bindgen-ksp"))
}

val wasmJsBindgenContractBinary = layout.buildDirectory.file(
    "compileSync/wasmJs/test/testDevelopmentExecutable/kotlin/kwasm-bindgen-api-test.wasm",
)
val wasmWasiBindgenContractBinary = layout.buildDirectory.file(
    "compileSync/wasmWasi/test/testDevelopmentExecutable/kotlin/kwasm-bindgen-api-test.wasm",
)

tasks.named<Test>("jvmTest") {
    dependsOn(
        "wasmJsTestTestDevelopmentExecutableCompileSync",
        "compileTestDevelopmentExecutableKotlinWasmWasi",
    )
    inputs.files(wasmJsBindgenContractBinary, wasmWasiBindgenContractBinary)
    systemProperty(
        "kwasm.bindgen.contract.binaries",
        listOf(
            wasmJsBindgenContractBinary.get().asFile.absolutePath,
            wasmWasiBindgenContractBinary.get().asFile.absolutePath,
        ).joinToString(File.pathSeparator),
    )
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        artifactId =
            if (name == "kotlinMultiplatform") {
                "kwasm-bindgen-api"
            } else {
                "kwasm-bindgen-api-$name"
            }
        pom {
            name = "kwasm bindgen API"
            description = "Shared boundary annotations and versioned codec for kwasm bindgen"
            url = "https://github.com/heapy/kwasm"
            licenses {
                license {
                    name = "Apache License 2.0"
                    url = "https://www.apache.org/licenses/LICENSE-2.0"
                }
            }
        }
    }
}
