import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

val withComponents = findProject(":wasi-components") != null
val serviceStudy = providers.gradleProperty("kwasm.wasiServiceStudy").orNull.toBoolean()
require(!serviceStudy || withComponents)

kotlin {
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }
    val host = jvm { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    for (target in listOf(macosArm64(), linuxArm64(), linuxX64())) {
        target.binaries.executable(listOf(NativeBuildType.RELEASE)) {
            baseName = "wasi-study"
            entryPoint = "io.heapy.kwasm.benchmarks.wasi.main"
        }
    }

    sourceSets {
        for (src in listOf(commonMain, jvmMain, nativeMain)) {
            src.configure {
                kotlin.srcDir("../src/$name/kotlin")
                kotlin.include("io/heapy/kwasm/benchmarks/PlatformBinary*.kt", "io/heapy/kwasm/benchmarks/wasi/**")
            }
        }
        commonMain {
            kotlin.srcDir(when {
                serviceStudy -> "src/services/kotlin"
                withComponents -> "src/components/kotlin"
                else -> "src/baseline/kotlin"
            })
            dependencies {
                implementation(project(":core"))
                implementation(project(":wasi"))
                implementation(project(":snapshot"))
                implementation(libs.kotlinx.coroutines.core)
                if (withComponents) implementation(project(":wasi-components"))
            }
        }
    }

    val jvmMain = host.compilations.getByName("main")
    tasks.register<Sync>("stageJvm") {
        from(jvmMain.output.allOutputs)
        into(layout.buildDirectory.dir("stage"))
        into("lib") { from(jvmMain.runtimeDependencyFiles) }
    }
}
