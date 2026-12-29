import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    `maven-publish`
}

kotlin {
    explicitApi()
    jvmToolchain(17)
    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }
    jvm { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    for (target in listOf(macosArm64(), linuxArm64(), linuxX64(), iosSimulatorArm64(), iosArm64())) {
        target.compilations.getByName("main").cinterops.create("loops") {
            includeDirs(layout.projectDirectory.dir("src/nativeInterop/cinterop").asFile)
        }
    }
    sourceSets {
        commonMain.dependencies { api(project(":core")) }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":test-support-wat"))
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("--add-modules", "jdk.incubator.vector"))
}

tasks.withType<Test>().configureEach {
    jvmArgs("--add-modules", "jdk.incubator.vector")
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        artifactId = if (name == "kotlinMultiplatform") "kwasm-vector" else "kwasm-vector-$name"
        pom {
            name = "kwasm vector loops"
            description = "Precompiled JVM and Native SIMD loops for kwasm"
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
