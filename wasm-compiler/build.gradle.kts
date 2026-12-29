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
    val jvm = jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    val fixtures = jvm.compilations.create("fixtureGenerator") {
        associateWith(jvm.compilations.getByName("main"))
        defaultSourceSet.dependencies { implementation(project(":test-support-wat")) }
    }
    val generateFixtures = tasks.register<JavaExec>("generateCompilerFixtures") {
        val input = layout.projectDirectory.file("src/jvmFixtureGenerator/contract.wat")
        val output = layout.buildDirectory.dir("generated/kwasm/fixtures")
        val strings = layout.projectDirectory.file("src/jvmFixtureGenerator/string-views.wat")
        inputs.files(input, strings).withPathSensitivity(PathSensitivity.NAME_ONLY)
        outputs.dir(output)
        classpath(fixtures.output.allOutputs, fixtures.runtimeDependencyFiles)
        mainClass.set("io.heapy.kwasm.compiler.FixturesKt")
        args(input.asFile, output.get().asFile, strings.asFile)
    }
    macosArm64()
    linuxArm64()
    linuxX64()
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            implementation(project(":snapshot"))
        }
        jvmMain.dependencies { implementation(libs.asm) }
        commonTest { kotlin.srcDir(generateFixtures) }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":test-support-wat"))
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        artifactId = if (name == "kotlinMultiplatform") "kwasm-compiler" else "kwasm-compiler-$name"
        pom {
            name = "kwasm compiler"
            description = "Store-independent SSA analysis and host code generation for kwasm"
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
