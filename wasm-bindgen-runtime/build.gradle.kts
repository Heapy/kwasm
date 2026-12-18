import java.io.File
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTargetWithHostTests
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.ksp)
    `maven-publish`
}

kotlin {
    explicitApiWarning()
    jvmToolchain(17)
    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }

    android {
        namespace = "io.heapy.kwasm.bindgen.runtime"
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
        commonMain.dependencies {
            api(project(":bindgen-api"))
            api(project(":core"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":snapshot"))
            implementation(project(":test-support-wat"))
            implementation(project(":wasi"))
        }
        nativeTest.dependencies {
            implementation(libs.kotlinx.io.core)
        }
    }
}

dependencies {
    add("kspJvmTest", project(":bindgen-ksp"))
}

val currentKotlinWasmCompatibilityBinary = project(":bindgen-api").layout.buildDirectory.file(
    "compileSync/wasmWasi/test/testDevelopmentExecutable/kotlin/kwasm-bindgen-api-test.wasm",
)
val additionalKotlinWasmCompatibilityBinaries: List<File> =
    providers.gradleProperty("kwasm.kotlinWasmCompatibilityBinaries")
        .orNull
        ?.split(File.pathSeparatorChar)
        ?.filter(String::isNotBlank)
        ?.map(rootProject::file)
        .orEmpty()
val additionalKotlinWasmCompatibilityVersions: List<String> =
    providers.gradleProperty("kwasm.kotlinWasmCompatibilityVersions")
        .orNull
        ?.split(',')
        ?.map(String::trim)
        ?.filter(String::isNotBlank)
        .orEmpty()
require(
    additionalKotlinWasmCompatibilityBinaries.size ==
        additionalKotlinWasmCompatibilityVersions.size,
) {
    "kwasm.kotlinWasmCompatibilityBinaries and " +
        "kwasm.kotlinWasmCompatibilityVersions must contain the same number of rows"
}
val currentKotlinCompilerVersion = libs.versions.kotlin.get()
val currentKotlinWasmUsesNewExceptionProposal =
    providers.gradleProperty("kwasm.kotlinWasmUseNewExceptionProposal")
        .map { it.toBooleanStrict() }
        .orElse(true)
val currentKotlinCompilerRow =
    "$currentKotlinCompilerVersion-" +
        if (currentKotlinWasmUsesNewExceptionProposal.get()) {
            "new-eh"
        } else {
            "legacy-eh"
        }
val kotlinWasmCompatibilityBinaries =
    listOf(currentKotlinWasmCompatibilityBinary.get().asFile) +
        additionalKotlinWasmCompatibilityBinaries
val kotlinWasmCompatibilityVersions =
    listOf(currentKotlinCompilerRow) +
        additionalKotlinWasmCompatibilityVersions
val requiredKotlinWasmCompatibilityVersions =
    providers.gradleProperty("kwasm.kotlinWasmCompatibilityRequiredVersions")
        .orNull
        ?.split(',')
        ?.map(String::trim)
        ?.filter(String::isNotBlank)
        ?: listOf(currentKotlinCompilerRow)

val guestCodeSamples = providers.gradleProperty("kwasm.guestCodeSamples").orNull?.toInt() ?: 0
require(guestCodeSamples >= 0)
val profileHeap = providers.gradleProperty("kwasm.profileGuestHeap").orNull.toBoolean()

// Keep ordinary tests fast. Timed runs need the same optimizer as Native benchmarks.
if (guestCodeSamples > 0) {
    kotlin.targets.withType<KotlinNativeTargetWithHostTests>().configureEach {
        binaries.test(listOf(NativeBuildType.RELEASE))
        val release = binaries.getTest(NativeBuildType.RELEASE)
        testRuns.named("test") { setExecutionSourceFrom(release) }
    }
}

tasks.withType<KotlinNativeTest>().configureEach {
    dependsOn(":bindgen-api:compileTestDevelopmentExecutableKotlinWasmWasi")
    inputs.files(kotlinWasmCompatibilityBinaries).withPropertyName("kotlinWasmCompatibilityBinaries")
    inputs.property("kotlinWasmCompatibilityVersions", kotlinWasmCompatibilityVersions)
    inputs.property("requiredKotlinWasmCompatibilityVersions", requiredKotlinWasmCompatibilityVersions)
    inputs.property("profileGuestHeap", profileHeap)
    inputs.property("guestCodeSamples", guestCodeSamples)
    val prefix = if (this is KotlinNativeSimulatorTest) "SIMCTL_CHILD_" else ""
    environment(prefix + "KWASM_COMPILER_BINARIES", kotlinWasmCompatibilityBinaries.joinToString(":") { it.absolutePath })
    environment(prefix + "KWASM_COMPILER_VERSIONS", kotlinWasmCompatibilityVersions.joinToString(","))
    environment(prefix + "KWASM_COMPILER_REQUIRED", requiredKotlinWasmCompatibilityVersions.joinToString(","))
    environment(prefix + "KWASM_PROFILE_GUEST_HEAP", profileHeap.toString())
    environment(prefix + "KWASM_GUEST_CODE_SAMPLES", guestCodeSamples.toString())
    if (guestCodeSamples > 0) testLogging.showStandardStreams = true
}

tasks.named<Test>("jvmTest") {
    systemProperty("kwasm.profileGuestHeap", profileHeap)
    systemProperty("kwasm.guestCodeSamples", guestCodeSamples)
    if (profileHeap || guestCodeSamples > 0) testLogging.showStandardStreams = true
    dependsOn(":bindgen-api:compileTestDevelopmentExecutableKotlinWasmWasi")
    inputs.files(kotlinWasmCompatibilityBinaries)
        .withPropertyName("kotlinWasmCompatibilityBinaries")
    inputs.property(
        "kotlinWasmCompatibilityVersions",
        kotlinWasmCompatibilityVersions,
    )
    inputs.property(
        "requiredKotlinWasmCompatibilityVersions",
        requiredKotlinWasmCompatibilityVersions,
    )
    systemProperty(
        "kwasm.kotlin.wasm.compatibility.binaries",
        kotlinWasmCompatibilityBinaries.joinToString(File.pathSeparator),
    )
    systemProperty(
        "kwasm.kotlin.wasm.compatibility.versions",
        kotlinWasmCompatibilityVersions.joinToString(","),
    )
    systemProperty(
        "kwasm.kotlin.wasm.compatibility.required.versions",
        requiredKotlinWasmCompatibilityVersions.joinToString(","),
    )
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        artifactId =
            if (name == "kotlinMultiplatform") {
                "kwasm-bindgen-runtime"
            } else {
                "kwasm-bindgen-runtime-$name"
            }
        pom {
            name = "kwasm bindgen runtime adapter"
            description = "Instance-backed transport for generated kwasm bindings"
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
