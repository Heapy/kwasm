import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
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
        namespace = "io.heapy.kwasm.wasi.components"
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

    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.getByName("main").cinterops.create("network") {
            defFile(project.file("src/nativeInterop/cinterop/network.def"))
            includeDirs(project.file("src/nativeInterop/cinterop"))
        }
    }

    sourceSets {
        androidMain { kotlin.srcDir("src/jvmMain/kotlin") }
        commonMain.dependencies {
            api(project(":component"))
            api(project(":wasi"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":test-support-wat"))
        }
    }
}

tasks.named<Test>("jvmTest") {
    val wit = rootProject.layout.projectDirectory.file("wasm-tck/components/stable.wit.txt")
    inputs.file(wit).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("kwasm.stableWit", wit.asFile.absolutePath)
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        artifactId = if (name == "kotlinMultiplatform") "kwasm-wasi-components" else "kwasm-wasi-components-$name"
        pom {
            name = "kwasm wasi-components"
            description = "WASI host interfaces for WebAssembly components"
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
