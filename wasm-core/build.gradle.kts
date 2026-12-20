import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinMetadataTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompileCommon

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    `maven-publish`
}

/**
 * Assertion level for validated interpreter paths. Tests and debug builds turn
 * the redundant tag and bounds assertions on; a release build leaves them off
 * so the typed value-stack accessors stay branch-free. The value is a
 * compile-time constant on every target, so an off build carries no residual
 * load or branch.
 */
val validatedStackChecks: Provider<Boolean> =
    providers.gradleProperty("kwasm.validatedStackChecks")
        .map(String::toBooleanStrict)
        .orElse(false)

// Schedule C selects superinstructions without an accumulator. See benchmarks/REGISTER_STUDY.md.
val registerVariant = providers.gradleProperty("kwasm.registerVariant").orElse("C")

val vectorFusion = providers.gradleProperty("kwasm.vectorFusion").map(String::toBooleanStrict).orElse(true)
val sharedRegisterDispatch = registerVariant.map { it == "shared" }

val generateValidatedStackChecks = tasks.register("generateValidatedStackChecks") {
    val enabled = validatedStackChecks
    val variant = registerVariant
    val fuseVectors = vectorFusion
    val outputDirectory = layout.buildDirectory.dir("generated/validatedStackChecks/kotlin")
    inputs.property("enabled", enabled)
    inputs.property("registerVariant", variant)
    inputs.property("vectorFusion", fuseVectors)
    outputs.dir(outputDirectory)
    doLast {
        val mode = variant.get()
        require(mode in listOf("A", "B", "C", "D", "shared")) {
            "kwasm.registerVariant must be A, B, C, D or shared"
        }
        // Only the shared benchmark build chooses the schedule at runtime.
        val handlers = if (mode == "shared") "D" else mode
        val file = outputDirectory.get()
            .file("io/heapy/kwasm/ValidatedStackChecks.kt")
            .asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            package io.heapy.kwasm

            internal const val CHECK_VALIDATED_TYPED_STACK_TAGS: Boolean = ${enabled.get()}
            internal const val USE_VECTOR_FUSION: Boolean = ${fuseVectors.get()}
            internal const val HAS_REGISTER_ACCUMULATOR: Boolean = ${handlers == "B" || handlers == "D"}
            internal const val HAS_REGISTER_SUPERINSTRUCTIONS: Boolean = ${handlers == "C" || handlers == "D"}
            """.trimIndent() + "\n",
        )
        if (mode != "shared") {
            file.appendText(
                """
                internal const val USE_REGISTER_ACCUMULATOR: Boolean = HAS_REGISTER_ACCUMULATOR
                internal const val USE_REGISTER_SUPERINSTRUCTIONS: Boolean = HAS_REGISTER_SUPERINSTRUCTIONS
                """.trimIndent() + "\n",
            )
        }
    }
}

kotlin {
    explicitApiWarning()
    jvmToolchain(17)
    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }

    android {
        namespace = "io.heapy.kwasm"
        compileSdk = 36
        minSdk = 26
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        withHostTest {}
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    iosArm64()
    iosSimulatorArm64()
    linuxArm64()
    linuxX64()
    macosArm64()

    sourceSets {
        commonMain {
            kotlin.srcDir("src")
            kotlin.srcDir(generateValidatedStackChecks)
            dependencies {
                api(project(":annotations"))
                api(libs.kotlinx.coroutines.core)
            }
        }
        androidMain {
            kotlin.srcDir("src@android")
        }
        jvmMain {
            kotlin.srcDir("src@jvm")
        }
        listOf(
            "iosArm64Main",
            "iosSimulatorArm64Main",
            "linuxArm64Main",
            "linuxX64Main",
            "macosArm64Main",
        ).forEach { sourceSetName ->
            getByName(sourceSetName).kotlin.srcDir("src@native")
        }
        if (sharedRegisterDispatch.get()) {
            commonMain { kotlin.srcDir("study") }
            jvmMain { kotlin.srcDir("study@jvmAndAndroid") }
            androidMain { kotlin.srcDir("study@jvmAndAndroid") }
            nativeMain { kotlin.srcDir("study@native") }
        }
        commonTest {
            kotlin.srcDir("test")
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        listOf(
            "iosArm64Test",
            "iosSimulatorArm64Test",
            "linuxArm64Test",
            "linuxX64Test",
            "macosArm64Test",
        ).forEach { sourceSetName ->
            getByName(sourceSetName).kotlin.srcDir("test@native")
        }
        jvmTest {
            kotlin.srcDir("jvmTest")
            kotlin.srcDir("test@jvm")
            kotlin.srcDir("test@jvmAndAndroid")
        }
        named("androidHostTest") {
            kotlin.srcDir("test@jvmAndAndroid")
        }
    }
}

kotlin.targets.withType<KotlinMetadataTarget>().configureEach {
    compilations.configureEach {
        if (name == "commonMain") {
            compileTaskProvider.configure {
                @Suppress("DEPRECATION")
                (this as KotlinCompileCommon).moduleName.set("kwasm-core_commonMain")
            }
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        artifactId = if (name == "kotlinMultiplatform") "kwasm-core" else "kwasm-core-$name"
        pom {
            name = "kwasm core"
            description = "Suspendable WebAssembly runtime for Kotlin Multiplatform"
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
