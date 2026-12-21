import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }
    val host = jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    for (target in listOf(macosArm64(), linuxArm64(), linuxX64(), iosSimulatorArm64(), iosArm64())) {
        val headers = layout.projectDirectory.dir("src/nativeInterop/cinterop")
        target.compilations.getByName("main").cinterops.create("kernels") {
            includeDirs(headers.asFile)
        }
        if (!target.name.startsWith("ios")) {
            target.binaries.executable(listOf(NativeBuildType.RELEASE)) {
                entryPoint = "io.heapy.kwasm.study.main"
                baseName = "vector-study"
            }
        }
    }

    sourceSets {
        commonMain {
            kotlin.srcDir("../fixtures/audio")
            dependencies {
                implementation(project(":core"))
                implementation(project(":test-support-wat"))
            }
        }
        jvmMain.dependencies {
            implementation("org.ow2.asm:asm:9.11.1")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":snapshot"))
        }
    }

    val jvmMain = host.compilations.getByName("main")
    tasks.register<Sync>("stageJvm") {
        from(jvmMain.output.allOutputs)
        into(layout.buildDirectory.dir("stage"))
        into("lib") { from(jvmMain.runtimeDependencyFiles) }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("--add-modules", "jdk.incubator.vector"))
}

tasks.withType<Test>().configureEach {
    jvmArgs("--add-modules", "jdk.incubator.vector")
}
