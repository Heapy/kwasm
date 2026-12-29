import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins { alias(libs.plugins.kotlin.multiplatform) }

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }
    val host = jvm { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    val generator = host.compilations.create("generator") {
        defaultSourceSet.dependencies { implementation(project(":compiler")) }
    }
    val policies = providers.gradleProperty("kwasm.modulePolicies").getOrElse("kotlin")
    val generated = layout.buildDirectory.dir("generated/kwasm")
    val checks = layout.buildDirectory.dir("generated/fixtures")
    val jvmRegistry = layout.buildDirectory.dir("generated/jvmRegistry")
    val jvmClasses = layout.buildDirectory.dir("generated/jvmClasses")
    val nativeRegistry = layout.buildDirectory.dir("generated/nativeRegistry")
    val foreignSources = layout.buildDirectory.dir("generated/foreign")
    val nativeTarget = providers.gradleProperty("kwasm.moduleNative").getOrElse("none")
    val ios = nativeTarget.startsWith("ios")
    val dynamic = policies.split(',').any { it == "patch" || it == "clang" }
    require(!ios || !dynamic) { "iOS supports static code only" }
    val foreign = dynamic || policies.split(',').any { it == "c" || it == "llvm" }
    require(!foreign || nativeTarget in listOf("macosArm64", "linuxArm64", "linuxX64", "iosArm64", "iosSimulatorArm64"))
    val inputsDir = rootProject.file(providers.gradleProperty("kwasm.moduleInputs").getOrElse("benchmarks/build/module-inputs"))
    val cases = providers.gradleProperty("kwasm.moduleCases").getOrElse("state,scalar")
    tasks.register<JavaExec>("surveyLoops") {
        val output = layout.buildDirectory.file("reports/loop-survey.csv")
        val sites = layout.buildDirectory.file("reports/jvm-loops.csv")
        val frames = layout.buildDirectory.file("reports/loop-frames.csv")
        inputs.property("cases", cases)
        inputs.files(cases.split(',').map { inputsDir.resolve("$it.wasm") }).withPathSensitivity(PathSensitivity.NAME_ONLY)
        outputs.files(output, sites, frames)
        classpath(generator.output.allOutputs, generator.runtimeDependencyFiles)
        mainClass.set("io.heapy.kwasm.study.SurveyKt")
        args(inputsDir, cases, output.get().asFile, sites.get().asFile, frames.get().asFile)
    }
    val compileGuests = tasks.register<JavaExec>("compileGuests") {
        val budget = providers.gradleProperty("kwasm.moduleBudget").getOrElse(Int.MAX_VALUE.toString())
        inputs.property("cases", cases)
        inputs.property("policies", policies)
        inputs.property("budget", budget)
        inputs.files(cases.split(',').flatMap { listOf(inputsDir.resolve("$it.wasm"), inputsDir.resolve("$it.profile")) })
            .withPathSensitivity(PathSensitivity.NAME_ONLY)
        inputs.property("target", nativeTarget)
        outputs.dirs(generated, checks, jvmRegistry, jvmClasses, nativeRegistry, foreignSources)
        classpath(generator.output.allOutputs, generator.runtimeDependencyFiles)
        mainClass.set("io.heapy.kwasm.study.GenerateKt")
        args(inputsDir, generated.get().asFile, cases, policies, budget, jvmRegistry.get().asFile, jvmClasses.get().asFile,
            nativeTarget, nativeRegistry.get().asFile, foreignSources.get().asFile, checks.get().asFile)
    }
    val archive = layout.buildDirectory.file("foreign/$nativeTarget/libkwasm.a")
    val compileForeign = tasks.register<Exec>("compileForeign") {
        inputs.dir(compileGuests.map { foreignSources.get() })
        inputs.dir("src/nativeInterop/cinterop")
        inputs.file("native.py")
        inputs.property("target", nativeTarget)
        inputs.property("dynamic", dynamic)
        for (env in listOf("KWASM_CC", "KWASM_AR", "KWASM_SYSROOT")) {
            inputs.property(env, providers.environmentVariable(env).orElse(""))
        }
        outputs.file(archive)
        commandLine("python3", "native.py", nativeTarget, foreignSources.get().asFile, archive.get().asFile)
        if (dynamic) args("--jit")
    }
    val targets = if (ios) listOf(iosArm64(), iosSimulatorArm64()) else listOf(macosArm64(), linuxArm64(), linuxX64())
    for (target in targets) {
        if (foreign) target.compilations.getByName("main").cinterops.create("foreign") {
            includeDirs(layout.projectDirectory.dir("src/nativeInterop/cinterop").asFile)
        }
        if (foreign && target.name == nativeTarget) target.binaries.getTest(NativeBuildType.DEBUG).apply {
            linkerOpts(archive.get().asFile.absolutePath)
            linkTaskProvider.configure { inputs.file(compileForeign.map { archive.get() }) }
        }
        if (!ios) target.binaries.executable(listOf(NativeBuildType.RELEASE)) {
            entryPoint = "io.heapy.kwasm.study.main"
            baseName = "module-study"
            if (foreign && target.name == nativeTarget) {
                linkerOpts(archive.get().asFile.absolutePath)
                linkTaskProvider.configure {
                    inputs.file(compileForeign.map { archive.get() })
                }
            }
        }
    }
    sourceSets {
        commonMain {
            kotlin.srcDir(compileGuests.map { generated.get() })
            dependencies { implementation(project(":core")) }
            if (!ios) {
                kotlin.srcDir("src/driver/kotlin")
                dependencies {
                    implementation(project(":benchmarks"))
                    implementation(project(":vector"))
                }
            }
        }
        commonTest {
            kotlin.srcDir(compileGuests.map { checks.get() })
            dependencies {
                implementation(kotlin("test"))
                implementation(project(":snapshot"))
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        jvmTest.dependencies { runtimeOnly(files(jvmClasses).builtBy(compileGuests)) }
        nativeMain {
            kotlin.srcDir(compileGuests.map { nativeRegistry.get() })
            if (foreign) kotlin.srcDir("src/foreign/kotlin")
            if (dynamic) {
                kotlin.srcDir("src/nativeJit/kotlin")
                dependencies { implementation(project(":compiler")) }
            }
        }
        jvmMain {
            kotlin.srcDir(compileGuests.map { jvmRegistry.get() })
            dependencies { compileOnly(files(jvmClasses).builtBy(compileGuests)) }
            if (policies.split(',').any { it == "jit" || it == "jit-closed" }) {
                kotlin.srcDir("src/jit/kotlin")
                dependencies {
                    implementation(project(":compiler"))
                    implementation(project(":snapshot"))
                }
            }
        }
    }
    val main = host.compilations.getByName("main")
    tasks.register<Sync>("stageJvm") {
        from(main.output.allOutputs) { into("classes") }
        from(compileGuests.map { jvmClasses.get() }) { into("classes") }
        from(main.runtimeDependencyFiles) { into("lib") }
        into(layout.buildDirectory.dir("stage"))
    }
}
