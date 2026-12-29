package io.heapy.kwasm.gradle

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.Instance
import io.heapy.kwasm.RegionId
import io.heapy.kwasm.StepInterpreter
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.CompilationProfile
import io.heapy.kwasm.wat.WatComposer
import org.junit.Assume.assumeFalse
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.StringWriter
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

public class KwasmPluginFunctionalTest {
    @Test
    public fun `plugin prepares bindings and embeds an explicit wasm deterministically`() {
        withFixture { fixture ->
            val wasmBytes = minimalWasm()
            fixture.resolve("guest.wasm").writeBytes(wasmBytes)
            fixture.resolve("settings.gradle.kts").writeText(
                """
                rootProject.name = "kwasm-plugin-fixture"
                """.trimIndent(),
            )
            fixture.resolve("build.gradle.kts").writeText(
                """
                plugins {
                    id("io.heapy.kwasm")
                }

                kwasm {
                    guestPath.set(layout.projectDirectory.file("guest.wasm"))
                    generatedBindingsDirectory.set(
                        layout.buildDirectory.dir("kwasm-test/bindings"),
                    )
                    embeddedResourceOutput.set(
                        layout.buildDirectory.file("kwasm-test/resources/module.wasm"),
                    )
                    devMode.set(true)
                }
                """.trimIndent(),
            )

            val first = runner(fixture, ASSEMBLE_KWASM_TASK_NAME, "--build-cache").build()

            assertSuccessfulOrFromCache(
                first.task(":$PREPARE_KWASM_BINDINGS_TASK_NAME")?.outcome,
            )
            assertSuccessfulOrFromCache(
                first.task(":$EMBED_KWASM_GUEST_TASK_NAME")?.outcome,
            )
            assertTrue(fixture.resolve("build/kwasm-test/bindings").isDirectory)
            assertContentEquals(
                wasmBytes,
                fixture.resolve("build/kwasm-test/resources/module.wasm").readBytes(),
            )
            val firstManifest =
                fixture.resolve("build/generated/kwasm/reload/reload.properties")
            assertTrue(firstManifest.isFile)
            assertTrue(firstManifest.readText().contains("sha256=${sha256(wasmBytes)}"))

            val second = runner(fixture, ASSEMBLE_KWASM_TASK_NAME, "--build-cache").build()

            assertEquals(
                TaskOutcome.UP_TO_DATE,
                second.task(":$PREPARE_KWASM_BINDINGS_TASK_NAME")?.outcome,
            )
            assertEquals(
                TaskOutcome.UP_TO_DATE,
                second.task(":$EMBED_KWASM_GUEST_TASK_NAME")?.outcome,
            )
            assertEquals(
                TaskOutcome.UP_TO_DATE,
                second.task(":$KWASM_DEV_RELOAD_TASK_NAME")?.outcome,
            )
            assertTrue(second.output.contains("Reusing configuration cache."))

            fixture.resolve("build/kwasm-test/bindings").deleteRecursively()
            fixture.resolve("build/kwasm-test/resources/module.wasm").delete()
            firstManifest.delete()
            val restored = runner(fixture, ASSEMBLE_KWASM_TASK_NAME, "--build-cache").build()

            assertEquals(
                TaskOutcome.FROM_CACHE,
                restored.task(":$PREPARE_KWASM_BINDINGS_TASK_NAME")?.outcome,
            )
            assertEquals(
                TaskOutcome.FROM_CACHE,
                restored.task(":$EMBED_KWASM_GUEST_TASK_NAME")?.outcome,
            )
            assertEquals(
                TaskOutcome.FROM_CACHE,
                restored.task(":$KWASM_DEV_RELOAD_TASK_NAME")?.outcome,
            )

            val changedBytes = wasmBytes + byteArrayOf(0x00)
            fixture.resolve("guest.wasm").writeBytes(changedBytes)
            val reloaded = runner(fixture, KWASM_DEV_RELOAD_TASK_NAME, "--build-cache").build()

            assertSuccessfulOrFromCache(
                reloaded.task(":$KWASM_DEV_RELOAD_TASK_NAME")?.outcome,
            )
            val changedManifest = firstManifest.readText()
            assertTrue(changedManifest.contains("sha256=${sha256(changedBytes)}"))
            assertNotEquals(sha256(wasmBytes), sha256(changedBytes))
        }
    }

    @Test
    public fun `continuous reload watches the linked wasm and debounces changes`() {
        withFixture { fixture ->
            val initialBytes = minimalWasm()
            val intermediateBytes = initialBytes + byteArrayOf(0x01)
            val finalBytes = initialBytes + byteArrayOf(0x02, 0x03)
            val guest = fixture.resolve("guest.wasm")
            val embedded = fixture.resolve("build/dev-reload/resources/guest.wasm")
            val manifest = fixture.resolve("build/dev-reload/reload.properties")
            guest.writeBytes(initialBytes)
            fixture.resolve("settings.gradle.kts").writeText(
                """
                rootProject.name = "kwasm-plugin-fixture"
                """.trimIndent(),
            )
            fixture.resolve("build.gradle.kts").writeText(
                """
                plugins {
                    id("io.heapy.kwasm")
                }

                kwasm {
                    guestPath.set(layout.projectDirectory.file("guest.wasm"))
                    embeddedResourceOutput.set(
                        layout.buildDirectory.file("dev-reload/resources/guest.wasm"),
                    )
                    devReloadManifest.set(
                        layout.buildDirectory.file("dev-reload/reload.properties"),
                    )
                    devMode.set(true)
                }
                """.trimIndent(),
            )

            val standardInput = PipedInputStream()
            val stopSignal = PipedOutputStream(standardInput)
            val liveOutput = StringWriter()
            val executor = Executors.newSingleThreadExecutor()
            val watching = executor.submit(Callable<BuildResult> {
                runner(
                    fixture,
                    KWASM_DEV_RELOAD_TASK_NAME,
                    "--continuous",
                    "-Dorg.gradle.continuous.quietperiod=600",
                )
                    .withContinuousBuildInput(standardInput)
                    .forwardStdOutput(liveOutput)
                    .forwardStdError(liveOutput)
                    .build()
            })
            try {
                awaitCondition("initial reload manifest") {
                    manifest.isFile &&
                        manifest.readText().contains("sha256=${sha256(initialBytes)}")
                }

                awaitCondition("Gradle continuous-build wait loop") {
                    watching.isDone ||
                        liveOutput.toString().contains("Waiting for changes to input files...")
                }
                if (watching.isDone) {
                    val earlyResult = watching.get(5L, TimeUnit.SECONDS)
                    assumeFalse(
                        "Gradle file-system watching is unavailable on this test host",
                        earlyResult.output.contains(
                            "Exiting continuous build as Gradle does not watch " +
                                "any file system locations.",
                        ),
                    )
                    assertTrue(false, "continuous reload exited before its wait loop")
                }

                guest.writeBytes(intermediateBytes)
                Thread.sleep(150L)
                assertTrue(
                    manifest.readText().contains("sha256=${sha256(initialBytes)}"),
                    "the debounce quiet period must not publish an intermediate write",
                )
                guest.writeBytes(finalBytes)

                awaitCondition("debounced reload publication") {
                    manifest.isFile &&
                        embedded.isFile &&
                        manifest.readText().contains("sha256=${sha256(finalBytes)}") &&
                        embedded.readBytes().contentEquals(finalBytes)
                }

                assertTrue(!watching.isDone, "continuous reload exited before cancellation")
                stopSignal.write(4)
                stopSignal.flush()
                val result = watching.get(20L, TimeUnit.SECONDS)
                assertTrue(result.output.contains("Change detected, executing build..."))
                assertTrue(result.output.contains("Build cancelled."))
                assertTrue(
                    fixture.walkTopDown().none { it.name.endsWith(".kwasm-tmp") },
                    "atomic publication must clean temporary siblings",
                )
            } finally {
                if (!watching.isDone) {
                    runCatching {
                        stopSignal.write(4)
                        stopSignal.flush()
                    }
                }
                stopSignal.close()
                standardInput.close()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(20L, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    public fun `guest project compilation is wired and its wasm output is embedded`() {
        withFixture { fixture ->
            fixture.resolve("guest/source.wasm").writeBytes(minimalWasm())
            fixture.writeSettingsWithRepositories(includeGuest = true)
            fixture.resolve("build.gradle.kts").writeText(
                """
                plugins {
                    id("io.heapy.kwasm")
                }

                kwasm {
                    guestProject(":guest")
                    aot { enabled.set(true) }
                    embeddedResourceOutput.set(
                        layout.buildDirectory.file("embedded/from-guest.wasm"),
                    )
                }
                """.trimIndent(),
            )
            fixture.resolve("guest/build.gradle.kts").writeText(
                """
                tasks.register<Copy>("wasmWasiProductionExecutableCompileSync") {
                    from(layout.projectDirectory.file("source.wasm"))
                    into(layout.buildDirectory.dir("wasm"))
                    rename { "compiled-guest.wasm" }
                    outputs.file(
                        layout.buildDirectory.file("wasm/compiled-guest.wasm"),
                    )
                }
                """.trimIndent(),
            )

            val result = runner(fixture, EMBED_KWASM_GUEST_TASK_NAME, KWASM_AOT_COMPILE_TASK_NAME).build()
            assertSuccessfulOrFromCache(result.task(":$KWASM_AOT_COMPILE_TASK_NAME")?.outcome)
            assertTrue(fixture.resolve("build/generated/kwasm/aot/KwasmAot.kt").readText().contains(sha256(minimalWasm())))

            assertEquals(
                TaskOutcome.SUCCESS,
                result.task(":guest:wasmWasiProductionExecutableCompileSync")?.outcome,
            )
            assertEquals(
                TaskOutcome.SUCCESS,
                result.task(":$EMBED_KWASM_GUEST_TASK_NAME")?.outcome,
            )
            assertContentEquals(
                minimalWasm(),
                fixture.resolve("build/embedded/from-guest.wasm").readBytes(),
            )
        }
    }

    @Test
    public fun `host and wasm guest receive KSP bindgen wiring only for production`() {
        withFixture { fixture ->
            fixture.resolve("guest.wasm").writeBytes(minimalWasm())
            fixture.writeSettingsWithRepositories(includeGuest = true)
            fixture.resolve("build.gradle.kts").writeText(
                """
                plugins {
                    id("org.jetbrains.kotlin.jvm")
                    id("io.heapy.kwasm")
                }

                kwasm {
                    guestProject(":guest")
                    guestPath.set(layout.projectDirectory.file("guest.wasm"))
                    bindgenProcessorClasspath.from(
                        files(${kotlinStringLiteral(processorJar().absolutePath)}),
                    )
                }

                gradle.projectsEvaluated {
                    check(rootProject.extensions.findByName("ksp") != null) {
                        "host KSP extension was not registered"
                    }
                    check(
                        rootProject.configurations
                            .getByName("ksp")
                            .allDependencies
                            .isNotEmpty(),
                    ) {
                        "host KSP processor dependency was not wired"
                    }
                    check(rootProject.tasks.findByName("kspKotlin") != null) {
                        "host KSP task was not registered"
                    }

                    val guest = project(":guest")
                    check(guest.extensions.findByName("ksp") != null) {
                        "guest KSP extension was not registered"
                    }
                    check(
                        guest.configurations
                            .getByName("kspWasmWasi")
                            .allDependencies
                            .isNotEmpty(),
                    ) {
                        "guest production KSP processor dependency was not wired"
                    }
                    check(
                        guest.configurations
                            .getByName("kspWasmWasiTest")
                            .allDependencies
                            .isEmpty(),
                    ) {
                        "guest test KSP processor dependency should be empty"
                    }
                    check(guest.tasks.findByName("kspKotlinWasmWasi") != null) {
                        "guest KSP task was not registered"
                    }
                }
                """.trimIndent(),
            )
            fixture.resolve("guest/build.gradle.kts").writeText(
                """
                plugins {
                    id("org.jetbrains.kotlin.multiplatform")
                }

                kotlin {
                    wasmWasi()
                }
                """.trimIndent(),
            )

            val first = runner(fixture, "help").build()

            assertEquals(TaskOutcome.SUCCESS, first.task(":help")?.outcome)

            val second = runner(fixture, "help").build()

            assertEquals(TaskOutcome.SUCCESS, second.task(":help")?.outcome)
            assertTrue(second.output.contains("Reusing configuration cache."))
        }
    }

    @Test
    public fun `prepare task runs bindgen and collects its generated Kotlin source`() {
        withFixture { fixture ->
            val processorCoordinates = installProcessor(fixture)
            fixture.writeSettingsWithRepositories(localProcessor = true)
            fixture.resolve("build.gradle.kts").writeText(
                """
                plugins {
                    id("org.jetbrains.kotlin.jvm")
                    id("io.heapy.kwasm")
                }

                kwasm {
                    bindgenProcessorDependency.set(
                        ${kotlinStringLiteral(processorCoordinates)},
                    )
                }
                """.trimIndent(),
            )
            fixture.resolve(
                "src/main/kotlin/io/heapy/kwasm/bindgen/Annotations.kt",
            ).apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package io.heapy.kwasm.bindgen

                    @Target(AnnotationTarget.CLASS)
                    annotation class WasmBoundary(val name: String = "")

                    @Target(AnnotationTarget.FUNCTION)
                    annotation class WasmExport(val name: String = "")
                    """.trimIndent(),
                )
            }
            fixture.resolve("src/main/kotlin/example/Greeter.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package example

                    import io.heapy.kwasm.bindgen.WasmBoundary
                    import io.heapy.kwasm.bindgen.WasmExport

                    @WasmBoundary("example.greeter")
                    interface Greeter {
                        @WasmExport("greet")
                        fun greet(name: String): String
                    }
                    """.trimIndent(),
                )
            }

            val first = runner(
                fixture,
                PREPARE_KWASM_BINDINGS_TASK_NAME,
                "--build-cache",
            ).build()

            assertSuccessfulOrFromCache(first.task(":kspKotlin")?.outcome)
            assertSuccessfulOrFromCache(
                first.task(":$PREPARE_KWASM_BINDINGS_TASK_NAME")?.outcome,
            )
            val aggregate =
                fixture.resolve(
                    "build/generated/kwasm/bindings/example/GreeterWasmBindings.kt",
                )
            assertTrue(aggregate.isFile)
            assertTrue(aggregate.readText().contains("class `GreeterHostClient`"))
            assertTrue(
                fixture.resolve("build/generated/kwasm/bindings/.kwasm-bindings")
                    .readText()
                    .contains("source=example/GreeterWasmBindings.kt"),
            )

            val second = runner(
                fixture,
                PREPARE_KWASM_BINDINGS_TASK_NAME,
                "--build-cache",
            ).build()

            assertEquals(
                TaskOutcome.UP_TO_DATE,
                second.task(":$PREPARE_KWASM_BINDINGS_TASK_NAME")?.outcome,
            )
        }
    }

    @Test
    public fun `embedded guest directory is consumed by the host jar`() {
        withFixture { fixture ->
            val wasmBytes = minimalWasm()
            fixture.resolve("guest.wasm").writeBytes(wasmBytes)
            fixture.writeSettingsWithRepositories()
            fixture.resolve("build.gradle.kts").writeText(
                """
                plugins {
                    id("org.jetbrains.kotlin.jvm")
                    id("io.heapy.kwasm")
                }

                kwasm {
                    guestPath.set(layout.projectDirectory.file("guest.wasm"))
                    bindgenProcessorClasspath.from(
                        files(${kotlinStringLiteral(processorJar().absolutePath)}),
                    )
                }
                """.trimIndent(),
            )

            val result = runner(fixture, "jar").build()

            assertSuccessfulOrFromCache(
                result.task(":$EMBED_KWASM_GUEST_TASK_NAME")?.outcome,
            )
            val jar = fixture.resolve("build/libs/kwasm-plugin-fixture.jar")
            assertTrue(jar.isFile)
            ZipFile(jar).use { zip ->
                val entry = assertNotNull(zip.getEntry("kwasm/guest.wasm"))
                assertContentEquals(wasmBytes, zip.getInputStream(entry).readBytes())
            }
        }
    }

    private fun hostRuntime(): String = listOf(
        Module::class.java, ExperimentalKwasmApi::class.java, kotlinx.coroutines.Job::class.java,
    ).joinToString { kotlinStringLiteral(File(it.protectionDomain.codeSource.location.toURI()).absolutePath) }

    @Test
    public fun `AOT follows the selected bytes and each semantic input and is relocatable`() {
        withFixture { fixture ->
            val input = fixture.resolve("guest.wasm")
            fun guest(value: Int) = WatComposer.compose(
                """(module (func (export "value") (result i32) i32.const $value) (func memory.size drop) (memory 1))""",
            )
            input.writeBytes(guest(42))
            fixture.writeSettingsWithRepositories()
            fixture.resolve("settings.gradle.kts").appendText("\nbuildCache { local { directory = file(\"test-cache\") } }")
            fixture.resolve("build.gradle.kts").writeText(
                """
                import io.heapy.kwasm.gradle.*
                plugins {
                    id("org.jetbrains.kotlin.jvm")
                    id("io.heapy.kwasm")
                }
                dependencies { implementation(files(${hostRuntime()})) }
                kwasm {
                    guestPath.set(layout.projectDirectory.file("guest.wasm"))
                    bindgenProcessorClasspath.from(files(${kotlinStringLiteral(processorJar().absolutePath)}))
                    aot {
                        enabled.set(!providers.gradleProperty("skip").isPresent)
                        backend.set(AotBackend.KOTLIN)
                        optimization.set(Optimization.valueOf(providers.gradleProperty("mode").getOrElse("SPEED")))
                        fallback.set(!providers.gradleProperty("strict").isPresent)
                        promoteGlobals.set(providers.gradleProperty("promote").isPresent)
                        canonicalizeNaNs.set(providers.gradleProperty("nan").isPresent)
                        if (providers.gradleProperty("useProfile").isPresent) {
                            profile.set(layout.projectDirectory.file("guest.profile"))
                        }
                    }
                }
                tasks.named<KwasmAotCompile>("kwasmAotCompile") {
                    generatorVersion.set(providers.gradleProperty("generator").orElse("test-v1"))
                }
                """.trimIndent(),
            )
            val name = ":$KWASM_AOT_COMPILE_TASK_NAME"
            val registry = fixture.resolve("build/generated/kwasm/aot/KwasmAot.kt")
            fun build(vararg args: String) = runner(fixture, *args, "--build-cache").build()
            val first = build("jar")
            assertEquals(TaskOutcome.SUCCESS, first.task(name)?.outcome)
            assertTrue("1/2 local functions" in first.output && "UnsupportedBody=1" in first.output)
            val original = registry.readText()
            assertTrue(sha256(input.readBytes()) in original)
            val jar = fixture.resolve("build/libs/kwasm-plugin-fixture.jar")
            fun hasClass() = ZipFile(jar).use { it.getEntry("io/heapy/kwasm/generated/KwasmAot.class") != null }
            assertTrue(hasClass())
            val repeat = build("jar")
            assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(name)?.outcome)
            assertTrue("Reusing configuration cache." in repeat.output)
            assertEquals(TaskOutcome.FROM_CACHE, build("clean", "jar").task(name)?.outcome)
            assertEquals(original, registry.readText())
            input.writeBytes(guest(43))
            assertEquals(TaskOutcome.SUCCESS, build("jar").task(name)?.outcome)
            assertTrue(sha256(input.readBytes()) in registry.readText())
            for (option in listOf("-Pmode=BASELINE", "-Pnan", "-Pgenerator=test-v2")) {
                assertEquals(TaskOutcome.SUCCESS, build(name, option).task(name)?.outcome)
            }
            assertEquals(TaskOutcome.SUCCESS, build(name, "-Ppromote").task(name)?.outcome)
            assertTrue("speed,globals" in registry.readText())
            val profile = fixture.resolve("guest.profile")
            profile.writeText("kwasm-profile-1 ${sha256(input.readBytes())}\n0 4 0\n")
            assertEquals(TaskOutcome.SUCCESS, build(name, "-PuseProfile").task(name)?.outcome)
            profile.writeText("kwasm-profile-1 ${sha256(guest(42))}\n0 4 0\n")
            val mismatch = build(name, "-PuseProfile")
            assertEquals(TaskOutcome.SUCCESS, mismatch.task(name)?.outcome)
            assertTrue("ignored a profile" in mismatch.output)
            val strict = runner(fixture, name, "-Pstrict").buildAndFail()
            assertTrue("function 1 (UnsupportedBody)" in strict.output)
            assertEquals(TaskOutcome.SKIPPED, build(name, "-Pskip").task(name)?.outcome)
            assertEquals(null, build("jar", "-Pskip").task(name))
            assertTrue(!hasClass())
        }
    }

    @Test
    public fun `linked AOT packages only selected regions and runs the shared child without a compiler`() {
        withFixture { fixture ->
            val bytes = WatComposer.compose("""
                (module
                  (type (struct (field i32)))
                  (func (param i32) (result i32) local.get 0 i32.const 1 i32.add)
                  (func (param (ref 0)) (result i32) local.get 0 struct.get 0 0 call 0)
                  (func (export "read") (param i32) (result i32) local.get 0 struct.new 0 call 1)
                  (func (export "count") (param i32) (result i32)
                    (loop local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0)
                    local.get 0))
            """.trimIndent())
            val guest = fixture.resolve("guest.wasm").apply { writeBytes(bytes) }
            val module = Module.decode(bytes)
            val store = Store(StoreConfig(fuelEnabled = true, initialFuel = 1000, listener = StepInterpreter))
            val (trace, remaining) = try {
                store.enableRegionProfiling(module)
                kotlinx.coroutines.runBlocking {
                    val instance = Instance.instantiate(store, module)
                    assertEquals(listOf(Value.I32(42)), instance.invoke("read", listOf(Value.I32(41))))
                    assertEquals(listOf(Value.I32(0)), instance.invoke("count", listOf(Value.I32(5))))
                }
                checkNotNull(store.regionProfile()) to store.fuel
            } finally {
                store.cancel()
            }
            val roots = setOf(RegionId(1, emptyList()), RegionId(3, listOf(0)))
            val chosen = trace.copy(regions = trace.regions.filter { it.region in roots }, calls = emptyList())
            assertEquals(roots, chosen.regions.map { it.region }.toSet())
            val profile = fixture.resolve("chosen.profile")
            profile.writeText(CompilationProfile.fromRegions(chosen).encode())
            fixture.writeSettingsWithRepositories()
            fixture.resolve("build.gradle.kts").writeText("""
                import io.heapy.kwasm.gradle.*
                plugins {
                    id("org.jetbrains.kotlin.jvm")
                    id("application")
                    id("io.heapy.kwasm")
                }
                application { mainClass.set("MainKt") }
                dependencies { implementation(files(${hostRuntime()})) }
                kwasm {
                    guestPath.set(layout.projectDirectory.file("guest.wasm"))
                    bindgenProcessorClasspath.from(files(${kotlinStringLiteral(processorJar().absolutePath)}))
                    aot {
                        enabled.set(true)
                        optimization.set(Optimization.LINKED)
                        profile.set(layout.projectDirectory.file("chosen.profile"))
                    }
                }
            """.trimIndent())
            fixture.resolve("src/main/kotlin/Main.kt").apply {
                parentFile.mkdirs()
                writeText("""
                    @file:OptIn(io.heapy.kwasm.ExperimentalKwasmApi::class, io.heapy.kwasm.InternalKwasmApi::class)
                    import io.heapy.kwasm.*
                    import io.heapy.kwasm.binary.Module
                    import io.heapy.kwasm.generated.KwasmAot
                    fun main() = kotlinx.coroutines.runBlocking {
                        val module = Module.decode(java.io.File("guest.wasm").readBytes())
                        val store = Store(StoreConfig(fuelEnabled = true, initialFuel = 1000))
                        check(KwasmAot.install(store, module))
                        store.enableRegionProfiling(module)
                        val instance = Instance.instantiate(store, module)
                        check(instance.invoke("read", listOf(Value.I32(41))) == listOf(Value.I32(42)))
                        check(instance.invoke("count", listOf(Value.I32(5))) == listOf(Value.I32(0)))
                        check(store.fuel == ${remaining}L)
                        val stats = checkNotNull(store.compiledStats())
                        check(stats.procedures?.entries == 1L && stats.exits == 0L)
                        val hits = store.regionProfile()!!.regions.filter { it.tier == RegionTier.Compiled && it.paid > 0 }
                        check(hits.map { it.region }.toSet() == setOf(RegionId(1, emptyList()), RegionId(3, listOf(0))))
                        store.cancel()
                    }
                """.trimIndent())
            }
            val result = runner(fixture, "run").build()
            assertTrue("2/2 selected regions" in result.output)
            val task = KWASM_AOT_COMPILE_TASK_NAME
            assertEquals(TaskOutcome.UP_TO_DATE, runner(fixture, task).build().task(":$task")?.outcome)
            profile.writeText(CompilationProfile.fromRegions(trace).encode())
            assertTrue("overlapping regions" in runner(fixture, task).buildAndFail().output)
            guest.writeBytes(minimalWasm())
            assertTrue("wrong profiled module" in runner(fixture, task).buildAndFail().output)
        }
    }

    @Test
    public fun `static AOT ships only the closed program and hands updated state to the ordinary VM`() {
        withFixture { fixture ->
            val bytes = WatComposer.compose("""
                (module
                  (global (mut i32) (i32.const 41))
                  (func (export "next") (result i32)
                    global.get 0 i32.const 1 i32.add global.set 0 global.get 0))
            """.trimIndent())
            fixture.resolve("guest.wasm").writeBytes(bytes)
            fixture.writeSettingsWithRepositories()
            fixture.resolve("build.gradle.kts").writeText(
                """
                plugins {
                    id("org.jetbrains.kotlin.jvm")
                    id("application")
                    id("io.heapy.kwasm")
                }
                application { mainClass.set("MainKt") }
                kwasm {
                    guestPath.set(layout.projectDirectory.file("guest.wasm"))
                    bindgenProcessorClasspath.from(files(${kotlinStringLiteral(processorJar().absolutePath)}))
                    aot {
                        enabled.set(true)
                        fallback.set(false)
                    }
                }
                """.trimIndent(),
            )
            fixture.resolve("src/main/kotlin/Main.kt").apply {
                parentFile.mkdirs()
                writeText("""
                    import io.heapy.kwasm.generated.KwasmAot
                    fun main() {
                        val program = KwasmAot()
                        check(program.function0() == 42)
                        check(KwasmAot.moduleSha256 == "${sha256(bytes)}")
                        java.io.File("saved.bin").writeBytes(program.snapshot())
                    }
                """.trimIndent())
            }
            // Stale output of a previous mixed host must never enter the static jar.
            fixture.resolve("build/generated/kwasm/resources/kwasm/guest.wasm").apply {
                parentFile.mkdirs()
                writeBytes(bytes)
            }
            val result = runner(fixture, "assembleKwasm", "installDist", "run").build()
            assertEquals(null, result.task(":$EMBED_KWASM_GUEST_TASK_NAME"))
            val files = fixture.resolve("build/install/kwasm-plugin-fixture/lib").listFiles()!!.toList()
            assertTrue(files.all { it.name.startsWith("kotlin-stdlib") || it.name.startsWith("annotations-") ||
                it.name == "kwasm-plugin-fixture.jar" }, files.toString())
            ZipFile(files.single { it.name == "kwasm-plugin-fixture.jar" }).use { jar ->
                assertTrue(jar.getEntry("io/heapy/kwasm/generated/KwasmAot.class") != null)
                val unexpected = jar.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.filter {
                    it.endsWith(".wasm") || it.startsWith("io/heapy/kwasm/") && !it.startsWith("io/heapy/kwasm/generated/")
                }.toList()
                assertTrue(unexpected.isEmpty(), unexpected.toString())
            }
            val store = Store(StoreConfig(canonicalizeNaNs = true))
            val restored = KwasmSnapshot.restore(fixture.resolve("saved.bin").readBytes(), Module.decode(bytes), store)
            kotlinx.coroutines.runBlocking {
                assertEquals(listOf(Value.I32(43)), restored.invoke("next"))
            }
            store.cancel()
            assertEquals(TaskOutcome.UP_TO_DATE,
                runner(fixture, "assembleKwasm", "installDist", "run").build().task(":$KWASM_AOT_COMPILE_TASK_NAME")?.outcome)
        }
    }

    @Test
    public fun `AOT registry is visible from commonMain`() {
        withFixture { fixture ->
            fixture.resolve("guest.wasm").writeBytes(minimalWasm())
            fixture.writeSettingsWithRepositories()
            fixture.resolve("build.gradle.kts").writeText(
                """
                plugins {
                    id("org.jetbrains.kotlin.multiplatform")
                    id("io.heapy.kwasm")
                }
                kotlin {
                    jvm()
                    sourceSets.commonMain.dependencies { implementation(files(${hostRuntime()})) }
                }
                kwasm {
                    guestPath.set(layout.projectDirectory.file("guest.wasm"))
                    bindgenProcessorClasspath.from(files(${kotlinStringLiteral(processorJar().absolutePath)}))
                    aot { enabled.set(true) }
                }
                """.trimIndent(),
            )
            fixture.resolve("src/commonMain/kotlin/Host.kt").apply {
                parentFile.mkdirs()
                writeText("""
                    @file:OptIn(io.heapy.kwasm.InternalKwasmApi::class)
                    fun count() = io.heapy.kwasm.generated.KwasmAot.artifact.regions.size
                """.trimIndent())
            }
            val result = runner(fixture, "compileKotlinJvm").build()
            assertSuccessfulOrFromCache(result.task(":$KWASM_AOT_COMPILE_TASK_NAME")?.outcome)
            assertSuccessfulOrFromCache(result.task(":compileKotlinJvm")?.outcome)
        }
    }

    // TestKit builds have their own settings and repository cache.
    private fun File.writeSettingsWithRepositories(
        includeGuest: Boolean = false,
        localProcessor: Boolean = false,
    ) {
        resolve("settings.gradle.kts").writeText(
            """
            rootProject.name = "kwasm-plugin-fixture"
            ${if (includeGuest) """include(":guest")""" else ""}

            dependencyResolutionManagement {
                repositories {
                    ${if (localProcessor) """maven { url = uri("local-repo") }""" else ""}
                    if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
                        maven("https://maven-central.storage-download.googleapis.com/maven2/")
                    }
                    mavenCentral()
                }
            }
            """.trimIndent(),
        )
    }

    private fun runner(projectDirectory: File, vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDirectory)
            .withPluginClasspath()
            .withArguments(*arguments, "--configuration-cache", "--stacktrace")

    /**
     * TestKit's implementation supports interactive stdin even though the
     * method is not exposed on the public GradleRunner return type.
     */
    private fun GradleRunner.withContinuousBuildInput(input: InputStream): GradleRunner {
        val method = javaClass.getMethod("withStandardInput", InputStream::class.java)
        method.invoke(this, input)
        return this
    }

    private fun withFixture(block: (File) -> Unit) {
        val fixture = Files.createTempDirectory("kwasm-gradle-plugin-test").toFile()
        try {
            fixture.resolve("guest").mkdirs()
            block(fixture)
        } finally {
            fixture.deleteRecursively()
        }
    }

    private fun minimalWasm(): ByteArray =
        byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)

    private fun processorJar(): File =
        File(
            requireNotNull(System.getProperty("kwasm.test.bindgenProcessorJar")) {
                "kwasm bindgen processor test jar was not configured"
            },
        )

    private fun installProcessor(fixture: File): String {
        val group = "io.heapy.kwasm.test"
        val artifact = "bindgen-processor"
        val version = "1.0"
        val moduleDirectory = fixture.resolve(
            "local-repo/${group.replace('.', '/')}/$artifact/$version",
        )
        moduleDirectory.mkdirs()
        processorJar().copyTo(
            moduleDirectory.resolve("$artifact-$version.jar"),
            overwrite = true,
        )
        moduleDirectory.resolve("$artifact-$version.pom").writeText(
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>$group</groupId>
              <artifactId>$artifact</artifactId>
              <version>$version</version>
            </project>
            """.trimIndent(),
        )
        return "$group:$artifact:$version"
    }

    private fun kotlinStringLiteral(value: String): String =
        buildString {
            append('"')
            value.forEach { character ->
                when (character) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '$' -> append("\\$")
                    else -> append(character)
                }
            }
            append('"')
        }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString(separator = "") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }

    private fun awaitCondition(
        description: String,
        timeoutMillis: Long = 120_000L,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (runCatching(condition).getOrDefault(false)) return
            Thread.sleep(25L)
        }
        assertTrue(condition(), "timed out waiting for $description")
    }

    private fun assertSuccessfulOrFromCache(outcome: TaskOutcome?) {
        assertTrue(
            outcome == TaskOutcome.SUCCESS || outcome == TaskOutcome.FROM_CACHE,
            "expected SUCCESS or FROM_CACHE but was $outcome",
        )
    }
}
