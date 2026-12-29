import groovy.json.JsonSlurper
import kotlinx.benchmark.gradle.NativeBenchmarkExec
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.testing.AbstractTestTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlinx.benchmark)
}

val coreMarkPath = providers.environmentVariable("KWASM_COREMARK_WASM")
val hasCoreMarkAsset = coreMarkPath.map { it.isNotBlank() }.orElse(false)
val coreMarkFixedIterations = 100

tasks.withType<AbstractTestTask>().configureEach {
    val fixture = coreMarkPath.orNull
    inputs.property("coreMarkConfigured", hasCoreMarkAsset)
    if (!fixture.isNullOrBlank()) {
        inputs.file(fixture).withPropertyName("coreMarkFixture").withPathSensitivity(PathSensitivity.NONE)
        inputs.property("coreMarkExport", providers.environmentVariable("KWASM_COREMARK_EXPORT").orElse("run"))
    }
}

/**
 * Forks per measured benchmark.
 *
 * One fork is not enough to gate on: on some machines the JIT settles into one
 * of two stable states per JVM, so a single fork samples a mode rather than the
 * distribution. Measured spread across byte-identical jars was 7.1% on the SHA
 * workload and 5.7% on JSON — wider than the 5% `SUSP-5` budget and comparable
 * to the 10% self-history threshold, which made both unresolvable. Smoke
 * profiles keep fork 0 because they assert wiring, not timing.
 */
val measurementForks = 5
val threadStudy = providers.gradleProperty("kwasm.threadStudy").orNull
val proposalStudy = providers.gradleProperty("kwasm.proposalStudy").orNull.toBoolean()

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    for (host in listOf(macosArm64(), linuxArm64(), linuxX64())) {
        if (threadStudy != null) host.binaries.executable("threadStudy", listOf(NativeBuildType.RELEASE)) {
            entryPoint = "io.heapy.kwasm.benchmarks.threads.main"
            baseName = "thread-study"
        }
        if (proposalStudy) host.binaries.executable("proposalStudy", listOf(NativeBuildType.RELEASE)) {
            entryPoint = "io.heapy.kwasm.benchmarks.proposals.main"
            baseName = "proposal-study"
        }
        host.binaries.executable("memoryStudy", listOf(NativeBuildType.RELEASE)) {
            entryPoint = "io.heapy.kwasm.benchmarks.memory.main"
            baseName = "memory-study"
        }
        host.binaries.executable("registerStudy", listOf(NativeBuildType.RELEASE)) {
            entryPoint = "io.heapy.kwasm.benchmarks.study.main"
            baseName = "register-study"
        }
    }

    sourceSets {
        commonMain {
            kotlin.srcDir("fixtures/audio")
            if (proposalStudy) kotlin.srcDir("proposals/src")
            if (threadStudy != null) {
                require(threadStudy == "cooperative" || threadStudy == "trial")
                kotlin.srcDir("threads/src")
                kotlin.srcDir("threads/$threadStudy")
            }
        }
        if (threadStudy != null) {
            jvmMain { kotlin.srcDir("threads/jvm") }
            nativeMain { kotlin.srcDir("threads/native") }
        }
        commonMain.dependencies {
            implementation(project(":bindgen-runtime"))
            implementation(project(":core"))
            implementation(project(":snapshot"))
            implementation(project(":test-support-wat"))
            implementation(project(":wasi"))
            implementation(libs.chasm.kmp)
            implementation(libs.kotlinx.benchmark.runtime)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

benchmark {
    configurations {
        val dedicatedProfiles = mapOf(
            "wasmGc" to listOf("WasmGcBenchmark"),
            "moduleReuse" to listOf("ModuleReuseBenchmark"),
            "guestCalls" to listOf("GuestCallBenchmark"),
            "guestExceptions" to listOf("GuestExceptionBenchmark"),
            "resources" to listOf("LinearMemoryBenchmark", "HeapBoundaryBenchmark"),
        )
        val separateWorkloads = dedicatedProfiles.values.flatten() + listOf(
            "PinnedChasmBenchmark", "I32ExpressionPlanBenchmark",
        )
        named("main") {
            warmups = 3
            iterations = 5
            iterationTime = 1
            iterationTimeUnit = "s"
            outputTimeUnit = "ms"
            mode = "avgt"
            reportFormat = "json"
            if (!hasCoreMarkAsset.get()) {
                exclude("ExternalCoreMarkBenchmark")
            } else {
                // Keep the history profile comparable to revisions with only the unmetered row.
                exclude("ExternalCoreMarkBenchmark.coreMarkUnitFuel")
            }
            for (workload in separateWorkloads) exclude(workload)
            advanced("jvmForks", measurementForks)
            advanced("nativeFork", "perBenchmark")
            advanced("nativeGCAfterIteration", true)
        }
        register("smoke") {
            // Native uses warmup work to calibrate the operation count; zero
            // warmups yields a zero-cycle Infinity/NaN measurement.
            warmups = 1
            iterations = 1
            iterationTime = 50
            iterationTimeUnit = "ms"
            outputTimeUnit = "ms"
            mode = "avgt"
            reportFormat = "json"
            exclude("fib35")
            exclude("Snapshot64MiBBenchmark")
            exclude("ExternalCoreMarkBenchmark")
            for (workload in separateWorkloads) exclude(workload)
            advanced("jvmForks", 0)
        }
        register("hotSmoke") {
            warmups = 1
            iterations = 1
            iterationTime = 50
            iterationTimeUnit = "ms"
            outputTimeUnit = "ms"
            mode = "avgt"
            reportFormat = "json"
            include("GuestWorkloadsBenchmark.fib35CheckpointEnabled")
            include("GuestWorkloadsBenchmark.sha256LoopCheckpointEnabled")
            include("GuestWorkloadsBenchmark.jsonParseCheckpointEnabled")
            advanced("jvmForks", 0)
        }
        register("optimizationStudy") {
            warmups = 3
            iterations = 5
            iterationTime = 1
            iterationTimeUnit = "s"
            outputTimeUnit = "ms"
            mode = "avgt"
            reportFormat = "json"
            include("GuestWorkloadsBenchmark.fib35CheckpointEnabled")
            include("GuestWorkloadsBenchmark.sha256LoopCheckpointEnabled")
            include("GuestWorkloadsBenchmark.jsonParseCheckpointEnabled")
            advanced("jvmForks", measurementForks)
            advanced("nativeFork", "perBenchmark")
            advanced("nativeGCAfterIteration", true)
        }
        val shortProfiles = dedicatedProfiles + mapOf(
            "dispatch" to listOf(
                "TypedNumericStackBenchmark",
                "PackedOpcodeDispatchBenchmark.localTransferCheckpointEnabled",
                "PackedOpcodeDispatchBenchmark.firstInvokeCheckpointEnabled",
                "WasmGcBenchmark.arrayReadI32",
                "WasmGcBenchmark.structNewMixed",
                "ModuleReuseBenchmark.firstExecution",
                "ModuleReuseBenchmark.repeatedExecution",
                "ModuleReuseBenchmark.alternatingStores",
            ),
        )
        for ((profile, workloads) in shortProfiles) {
            register(profile) {
                warmups = 3
                iterations = 5
                iterationTime = 300
                iterationTimeUnit = "ms"
                outputTimeUnit = "ms"
                mode = "avgt"
                reportFormat = "json"
                for (workload in workloads) include(workload)
                advanced("jvmForks", 2)
                advanced("nativeFork", "perBenchmark")
                advanced("nativeGCAfterIteration", true)
            }
        }
        register("i32ExpressionPlan") {
            warmups = 3
            iterations = 5
            iterationTime = 1
            iterationTimeUnit = "s"
            outputTimeUnit = "ms"
            mode = "avgt"
            reportFormat = "json"
            include("I32ExpressionPlanBenchmark")
            advanced("jvmForks", measurementForks)
            advanced("nativeFork", "perBenchmark")
            advanced("nativeGCAfterIteration", true)
        }
        register("checkpointSmoke") {
            warmups = 1
            iterations = 1
            iterationTime = 50
            iterationTimeUnit = "ms"
            outputTimeUnit = "ms"
            mode = "avgt"
            reportFormat = "json"
            include("CallBoundaryBenchmark.hostToGuestPlainCheckpoint")
            include("GuestWorkloadsBenchmark.fib35Checkpoint")
            include("GuestWorkloadsBenchmark.sha256LoopCheckpoint")
            include("GuestWorkloadsBenchmark.jsonParseCheckpoint")
            advanced("jvmForks", 0)
        }
        register("external") {
            warmups = 3
            iterations = 5
            iterationTime = 1
            iterationTimeUnit = "s"
            outputTimeUnit = "ms"
            mode = "avgt"
            reportFormat = "json"
            include("ExternalCoreMarkBenchmark")
            advanced("jvmForks", measurementForks)
            advanced("nativeFork", "perBenchmark")
        }
        register("externalComparison") {
            warmups = 3
            iterations = 5
            iterationTime = 1
            iterationTimeUnit = "s"
            outputTimeUnit = "ms"
            mode = "avgt"
            reportFormat = "json"
            include("GuestWorkloadsBenchmark.fib35CheckpointEnabled")
            include("GuestWorkloadsBenchmark.sha256LoopCheckpointEnabled")
            include("GuestWorkloadsBenchmark.jsonParseCheckpointEnabled")
            include("ExternalCoreMarkBenchmark.coreMarkWasm")
            include("PinnedChasmBenchmark")
            advanced("jvmForks", measurementForks)
            advanced("nativeFork", "perBenchmark")
            advanced("nativeGCAfterIteration", true)
        }
        register("compiledReference") {
            warmups = 3
            iterations = 5
            iterationTime = 1
            iterationTimeUnit = "s"
            outputTimeUnit = "ms"
            mode = "avgt"
            reportFormat = "json"
            include("GuestWorkloadsBenchmark.fib35CheckpointEnabled")
            include("GuestWorkloadsBenchmark.sha256LoopCheckpointEnabled")
            include("GuestWorkloadsBenchmark.jsonParseCheckpointEnabled")
            include("ExternalCoreMarkBenchmark.coreMarkWasm")
            advanced("jvmForks", measurementForks)
            advanced("nativeFork", "perBenchmark")
            advanced("nativeGCAfterIteration", true)
        }
    }

    targets {
        register("jvm")
        register("macosArm64")
        register("linuxArm64")
        register("linuxX64")
    }
}

// Serialize measurements within a build. JMH takes a machine-wide lock,
// and overlapping Native runs would compete for the same CPU.
abstract class BenchmarkRunner : BuildService<BuildServiceParameters.None>

val benchmarkRunner = gradle.sharedServices.registerIfAbsent("kwasmBenchmarkRunner", BenchmarkRunner::class) {
    maxParallelUsages.set(1)
}

tasks.matching {
    it is NativeBenchmarkExec || (it is JavaExec && it.name.startsWith("jvm") && it.name.endsWith("Benchmark"))
}.configureEach {
    usesService(benchmarkRunner)
    // Configuration cache reuse can point a Native task at an existing report.
    doNotTrackState("Benchmark results must be measured on each invocation")
    doFirst {
        temporaryDir.resolve("started").writeText("")
    }
    doLast {
        // kotlinx-benchmark 0.5.0 can return exit code zero on a JMH failure.
        // Check the requested report even when other runs wrote valid files.
        val engine: String
        val report: File
        if (this is NativeBenchmarkExec) {
            engine = "Native"
            report = reportFile
        } else {
            engine = "JMH"
            val parameters = File(requireNotNull((this as JavaExec).args).single())
            report = File(parameters.readLines().single { it.startsWith("reportFile:") }.substringAfter(':'))
        }
        val start = temporaryDir.resolve("started").lastModified()
        check(report.isFile && report.length() > 0 && report.lastModified() >= start) {
            "$engine produced no new report at $report"
        }
        val rows = JsonSlurper().parse(report) as? List<*>
        check(!rows.isNullOrEmpty()) { "$engine reported no measurements in $report" }
    }
}

val gateTool = layout.projectDirectory.file("tools/performance_gate.py")
val compiledReferenceTool = layout.projectDirectory.file("tools/compiled_reference.py")
val upstreamLock = layout.projectDirectory.file("upstreams.lock.json")
val benchmarkTargets = listOf("jvm", "macosArm64", "linuxArm64", "linuxX64")
val canonicalFixtureDirectory = layout.buildDirectory.dir("compiled-reference/fixtures")
val fibFixture = canonicalFixtureDirectory.map { it.file("fib.wasm") }
val shaFixture = canonicalFixtureDirectory.map { it.file("sha256.wasm") }
val jsonFixture = canonicalFixtureDirectory.map { it.file("json.wasm") }
val jvmMainCompilation = kotlin.targets.getByName("jvm").compilations.getByName("main")

tasks.register<Sync>("stageRegisterStudyJvm") {
    group = "benchmark"
    description = "Stage an isolated JVM classpath for one register VM study build."
    dependsOn(jvmMainCompilation.compileTaskProvider)
    from(jvmMainCompilation.output.allOutputs) { into("classes") }
    from(checkNotNull(jvmMainCompilation.runtimeDependencyFiles)) { into("lib") }
    into(layout.buildDirectory.dir("register-study/jvm"))
}

tasks.register<JavaExec>("jvmWasmGcProbe") {
    group = "benchmark"
    description = "Measure WasmGC caller-thread allocations and observe exported reference lifetimes."
    dependsOn(jvmMainCompilation.compileTaskProvider)
    classpath(jvmMainCompilation.output.allOutputs, jvmMainCompilation.runtimeDependencyFiles)
    mainClass.set("io.heapy.kwasm.benchmarks.WasmGcProbeKt")
}

val verifyBenchmarkPins = tasks.register("verifyBenchmarkPins") {
    group = "verification"
    description = "Check comparison versions before starting a measured run."
    val version = libs.versions.chasm.get()
    val lock = upstreamLock.asFile
    inputs.file(lock)
    inputs.property("chasmVersion", version)
    doLast {
        val sources = (JsonSlurper().parse(lock) as Map<*, *>)["sources"] as Map<*, *>
        val pinned = (sources["chasm"] as Map<*, *>)["version"]
        check(pinned == version) {
            "Chasm dependency $version differs from the pinned release $pinned in $lock"
        }
    }
}

tasks.matching { it.name.endsWith("ExternalComparisonBenchmark") }.configureEach {
    dependsOn(verifyBenchmarkPins)
}

val exportBenchmarkFixtures = tasks.register<JavaExec>("exportBenchmarkFixtures") {
    val fixtureDirectory = canonicalFixtureDirectory
    group = "benchmark"
    description = "Export the generated canonical Wasm bytes for native runtime references."
    dependsOn(jvmMainCompilation.compileTaskProvider)
    classpath(jvmMainCompilation.output.allOutputs, jvmMainCompilation.runtimeDependencyFiles)
    mainClass.set("io.heapy.kwasm.benchmarks.BenchmarkFixtureExporterKt")
    outputs.files(fibFixture, shaFixture, jsonFixture)
    doFirst {
        setArgs(listOf(fixtureDirectory.get().asFile.absolutePath))
    }
}

benchmarkTargets.forEach { target ->
    val capitalized = target.replaceFirstChar { it.uppercaseChar() }
    val rawReportRoot = layout.buildDirectory.dir("reports/benchmarks/main")
    val rawExternalReportRoot =
        layout.buildDirectory.dir("reports/benchmarks/externalComparison")
    val rawCompiledReferenceReportRoot =
        layout.buildDirectory.dir("reports/benchmarks/compiledReference")
    val normalizedReport = layout.buildDirectory.file("performance/current-$target.json")
    val normalizedExternalReport =
        layout.buildDirectory.file("performance/external-current-$target.json")
    val externalComparisonsReport =
        layout.buildDirectory.file("performance/external-comparisons-$target.json")
    val normalizedCompiledReferenceReport =
        layout.buildDirectory.file("performance/compiled-reference-kwasm-$target.json")
    val rawWasmtimeReferenceReport =
        layout.buildDirectory.file("performance/compiled-reference-wasmtime-raw-$target.json")
    val compiledReferenceReport =
        layout.buildDirectory.file("performance/compiled-reference-$target.json")
    val gateReport = layout.buildDirectory.file("performance/gate-$target.json")

    val normalize = tasks.register<Exec>("normalize${capitalized}Benchmark") {
        group = "verification"
        description = "Normalize the $target kotlinx-benchmark report for history/comparison gates."
        dependsOn("${target}Benchmark")
        inputs.dir(rawReportRoot)
        inputs.file(gateTool)
        outputs.file(normalizedReport)
        commandLine(
            "python3",
            gateTool.asFile.absolutePath,
            "normalize",
            "--input-directory",
            rawReportRoot.get().asFile.absolutePath,
            "--target",
            target,
            "--output",
            normalizedReport.get().asFile.absolutePath,
        )
    }

    val normalizeExternal =
        tasks.register<Exec>("normalize${capitalized}ExternalComparison") {
            group = "verification"
            description =
                "Normalize the paired kwasm/Chasm $target comparison report."
            dependsOn("${target}ExternalComparisonBenchmark")
            inputs.dir(rawExternalReportRoot)
            inputs.file(gateTool)
            outputs.file(normalizedExternalReport)
            commandLine(
                "python3",
                gateTool.asFile.absolutePath,
                "normalize",
                "--input-directory",
                rawExternalReportRoot.get().asFile.absolutePath,
                "--target",
                target,
                "--output",
                normalizedExternalReport.get().asFile.absolutePath,
            )
        }

    val normalizeCompiledReference =
        tasks.register<Exec>("normalize${capitalized}CompiledReference") {
            group = "verification"
            description = "Normalize canonical kwasm rows for the $target compiled reference."
            dependsOn("${target}CompiledReferenceBenchmark")
            inputs.dir(rawCompiledReferenceReportRoot)
            inputs.file(gateTool)
            outputs.file(normalizedCompiledReferenceReport)
            commandLine(
                "python3",
                gateTool.asFile.absolutePath,
                "normalize",
                "--input-directory",
                rawCompiledReferenceReportRoot.get().asFile.absolutePath,
                "--target",
                target,
                "--output",
                normalizedCompiledReferenceReport.get().asFile.absolutePath,
            )
        }

    val runWasmtimeReference =
        tasks.register<Exec>("run${capitalized}WasmtimeReference") {
            val runnerPath = providers.environmentVariable("KWASM_WASMTIME_REFERENCE_RUNNER")
            val runnerPathValue = runnerPath.orNull.orEmpty()
            val coreMarkPathValue = coreMarkPath.orNull.orEmpty()
            val fibFixtureFile = fibFixture
            val shaFixtureFile = shaFixture
            val jsonFixtureFile = jsonFixture
            group = "verification"
            description = "Measure the pinned Wasmtime/Cranelift reference for $target."
            dependsOn(exportBenchmarkFixtures)
            mustRunAfter(normalizeCompiledReference)
            inputs.file(compiledReferenceTool)
            inputs.files(fibFixture, shaFixture, jsonFixture)
            inputs.property("runnerPath", runnerPathValue)
            inputs.property("coreMarkPath", coreMarkPathValue)
            if (runnerPathValue.isNotEmpty()) {
                inputs.file(runnerPathValue)
            }
            if (coreMarkPathValue.isNotEmpty()) {
                inputs.file(coreMarkPathValue)
            }
            outputs.file(rawWasmtimeReferenceReport)
            doFirst {
                check(runnerPathValue.isNotEmpty()) {
                    "KWASM_WASMTIME_REFERENCE_RUNNER must name the pinned Wasmtime runner"
                }
                check(coreMarkPathValue.isNotEmpty()) {
                    "KWASM_COREMARK_WASM must name the checksum-pinned CoreMark fixture"
                }
                rawWasmtimeReferenceReport.get().asFile.parentFile.mkdirs()
                commandLine(
                    runnerPathValue,
                    rawWasmtimeReferenceReport.get().asFile.absolutePath,
                    target,
                    fibFixtureFile.get().asFile.absolutePath,
                    shaFixtureFile.get().asFile.absolutePath,
                    jsonFixtureFile.get().asFile.absolutePath,
                    coreMarkPathValue,
                    "fixed-coremark-100",
                )
            }
        }

    tasks.register<Exec>("${target}CompiledReferenceReport") {
        val machineDescription =
            providers.environmentVariable("KWASM_BENCHMARK_MACHINE")
                .orElse(
                    "${System.getProperty("os.name")} " +
                        "${System.getProperty("os.arch")} " +
                        "${System.getProperty("os.version")}",
                )
        val coreMarkPathValue = coreMarkPath.orNull.orEmpty()
        val compiledReferenceToolPath = compiledReferenceTool.asFile.absolutePath
        val upstreamLockPath = upstreamLock.asFile.absolutePath
        val fibFixtureFile = fibFixture
        val shaFixtureFile = shaFixture
        val jsonFixtureFile = jsonFixture
        group = "verification"
        description =
            "Create the separate informational kwasm/Wasmtime report for $target."
        dependsOn(normalizeCompiledReference, runWasmtimeReference)
        inputs.file(normalizedCompiledReferenceReport)
        inputs.file(rawWasmtimeReferenceReport)
        inputs.file(compiledReferenceTool)
        inputs.file(upstreamLock)
        inputs.files(fibFixture, shaFixture, jsonFixture)
        inputs.property("coreMarkPath", coreMarkPathValue)
        inputs.property("machineDescription", machineDescription)
        if (coreMarkPathValue.isNotEmpty()) {
            inputs.file(coreMarkPathValue)
        }
        outputs.file(compiledReferenceReport)
        doFirst {
            check(coreMarkPathValue.isNotEmpty()) {
                "KWASM_COREMARK_WASM must name the checksum-pinned CoreMark fixture"
            }
            commandLine(
                "python3",
                compiledReferenceToolPath,
                "--kwasm",
                normalizedCompiledReferenceReport.get().asFile.absolutePath,
                "--wasmtime",
                rawWasmtimeReferenceReport.get().asFile.absolutePath,
                "--output",
                compiledReferenceReport.get().asFile.absolutePath,
                "--target",
                target,
                "--fib-wasm",
                fibFixtureFile.get().asFile.absolutePath,
                "--sha-wasm",
                shaFixtureFile.get().asFile.absolutePath,
                "--json-wasm",
                jsonFixtureFile.get().asFile.absolutePath,
                "--coremark-wasm",
                coreMarkPathValue,
                "--machine",
                machineDescription.get(),
                "--measurement-command",
                "./gradlew :benchmarks:${target}CompiledReferenceReport",
                "--upstream-lock",
                upstreamLockPath,
            )
        }
    }

    tasks.register<Exec>("${target}ExternalComparisonReport") {
        val machineDescription =
            providers.environmentVariable("KWASM_BENCHMARK_MACHINE")
                .orElse(
                    "${System.getProperty("os.name")} " +
                        "${System.getProperty("os.arch")} " +
                        "${System.getProperty("os.version")}",
                )
        val coreMarkPathValue = coreMarkPath.orNull.orEmpty()
        val machineDescriptionValue = machineDescription.get()
        group = "verification"
        description =
            "Extract checksum-pinned same-process kwasm/Chasm evidence for $target."
        dependsOn(normalizeExternal)
        inputs.file(normalizedExternalReport)
        inputs.file(gateTool)
        inputs.file(upstreamLock)
        inputs.property("chasmVersion", libs.versions.chasm.get())
        inputs.property("coreMarkPath", coreMarkPathValue)
        inputs.property("coreMarkFixedIterations", coreMarkFixedIterations)
        inputs.property("machineDescription", machineDescriptionValue)
        if (coreMarkPathValue.isNotEmpty()) {
            inputs.file(coreMarkPathValue)
        }
        outputs.file(externalComparisonsReport)
        commandLine(
            "python3",
            gateTool.asFile.absolutePath,
            "extract-external",
            "--chasm-version",
            libs.versions.chasm.get(),
            "--input",
            normalizedExternalReport.get().asFile.absolutePath,
            "--output",
            externalComparisonsReport.get().asFile.absolutePath,
            "--coremark-wasm",
            coreMarkPathValue,
            "--coremark-iterations",
            coreMarkFixedIterations.toString(),
            "--measurement-command",
            "./gradlew :benchmarks:${target}ExternalComparisonBenchmark",
            "--machine",
            machineDescriptionValue,
            "--upstream-lock",
            "../upstreams.lock.json",
        )
    }

    tasks.register<Exec>("${target}PerformanceGate") {
        val baselinePath = providers.gradleProperty("kwasm.benchmark.baseline")
        val externalComparisonsPath =
            providers.gradleProperty("kwasm.benchmark.externalComparisons")
        val maxRegressionPercent =
            providers.gradleProperty("kwasm.benchmark.maxRegressionPercent").orElse("10")
        val enforceSnapshotTarget =
            providers.gradleProperty("kwasm.benchmark.enforceSnapshotTarget").orElse("false")
        val enforceCheckpointOverhead =
            providers.gradleProperty("kwasm.benchmark.enforceCheckpointOverhead").orElse("true")
        val baselineFile =
            baselinePath.orNull
                ?.takeIf(String::isNotBlank)
                ?.let(rootProject::file)
        val externalComparisonsFile =
            externalComparisonsPath.orNull
                ?.takeIf(String::isNotBlank)
                ?.let(rootProject::file)

        group = "verification"
        description =
            "Enforce checkpoint, startup, and optional self-history gates for $target."
        dependsOn(normalize)
        inputs.file(normalizedReport)
        inputs.file(gateTool)
        inputs.file(upstreamLock)
        inputs.property("baselinePath", baselinePath.orElse(""))
        inputs.property("externalComparisonsPath", externalComparisonsPath.orElse(""))
        inputs.property("maxRegressionPercent", maxRegressionPercent)
        inputs.property("enforceSnapshotTarget", enforceSnapshotTarget)
        inputs.property("enforceCheckpointOverhead", enforceCheckpointOverhead)
        baselineFile?.let(inputs::file)
        externalComparisonsFile?.let(inputs::file)
        outputs.file(gateReport)

        val arguments = mutableListOf(
            "python3",
            gateTool.asFile.absolutePath,
            "verify",
            "--current",
            normalizedReport.get().asFile.absolutePath,
            "--output",
            gateReport.get().asFile.absolutePath,
            "--max-regression-percent",
            maxRegressionPercent.get(),
        )
        baselineFile?.let {
            arguments += listOf("--baseline", it.absolutePath)
        }
        externalComparisonsFile?.let {
            arguments += listOf("--external-comparisons", it.absolutePath)
        }
        if (enforceSnapshotTarget.get().toBooleanStrict()) {
            arguments += "--enforce-snapshot-target"
        }
        if (!enforceCheckpointOverhead.get().toBooleanStrict()) {
            arguments += "--advisory-checkpoint-overhead"
        }
        commandLine(arguments)
    }
}

tasks.register<Exec>("performanceGateToolTest") {
    group = "verification"
    dependsOn(verifyBenchmarkPins)
    description = "Run deterministic tests for the machine-readable performance tools."
    commandLine(
        "python3",
        "-m",
        "unittest",
        "discover",
        "-s",
        layout.projectDirectory.dir("tools").asFile.absolutePath,
        "-p",
        "test_*.py",
    )
}
