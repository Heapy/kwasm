package io.heapy.kwasm.tck

import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class NightlyFuzzTest {
    @Test
    fun moduleMutationsAreBoundedAndRequireACorpus() {
        assertEquals(0, NightlyFuzzConfiguration.parse(emptyList()).moduleMutationsPerInput)
        for (invalid in listOf("-1", "1025")) {
            assertFailsWith<IllegalArgumentException> {
                NightlyFuzzConfiguration.parse(
                    listOf("--corpus", "valid", "--module-mutations-per-input", invalid),
                )
            }
        }
        assertFailsWith<IllegalArgumentException> {
            NightlyFuzzConfiguration.parse(listOf("--module-mutations-per-input", "1"))
        }
    }

    @Test
    fun moduleMutationsReachValidationAndNeverChangeTheSource() {
        val temporary = Files.createTempDirectory("kwasm-mutation-counters-")
        try {
            val configuration = NightlyFuzzConfiguration(
                corpusDirectory = temporary,
                moduleMutationsPerInput = 1_024,
                maximumModuleBytes = 512,
            )
            val source = WatComposer.compose(
                """(module (func (export "add") (param i32 i32) (result i32)
                    local.get 0 local.get 1 i32.add))""",
            )
            val original = source.copyOf()
            fun run(): ModuleMutationReport {
                val runner = ModuleMutationRunner(configuration, FuzzEvidenceStore(temporary))
                repeat(2) { index -> runner.run(index, "case-$index.wasm", source) }
                return runner.report()
            }
            val report = run()
            assertEquals(2_048L, report.iterations)
            assertTrue(report.decoded > 0)
            assertTrue(report.decodeRejected > 0)
            assertTrue(report.validationRejected > 0)
            assertEquals(report, run())
            assertContentEquals(original, source)
            assertTrue(report.describe().contains("iterations=2048,"))
            assertTrue(Files.list(temporary).use { it.findAny().isEmpty })
        } finally {
            temporary.toFile().deleteRecursively()
        }
    }

    @Test
    fun unexpectedModuleMutationFailureRetainsTheExactInputAndReplayCoordinates() {
        val temporary = Files.createTempDirectory("kwasm-mutation-evidence-")
        try {
            val configuration = NightlyFuzzConfiguration(
                corpusDirectory = temporary,
                rawSeed = 5uL,
                moduleMutationsPerInput = 8,
            )
            val runner = ModuleMutationRunner(configuration, FuzzEvidenceStore(temporary))
            val source = WatComposer.compose("(module)")
            val failure = IllegalStateException("unexpected failure")
            val before = mutableListOf<ByteArray>()
            val caught = assertFailsWith<IllegalStateException> {
                runner.run(3, "case-3.wasm", source) { bytes ->
                    before.add(bytes.copyOf())
                    if (before.size == 4) throw failure
                }
            }
            assertSame(failure, caught)
            val finding = Files.list(temporary).use { it.toList().single() }
            assertContentEquals(before.last(), Files.readAllBytes(finding.resolve("input.wasm")))
            val metadata = Files.readString(finding.resolve("metadata.json"))
            for ((key, value) in mapOf(
                "kind" to "module-mutation",
                "corpusPath" to "case-3.wasm",
                "moduleIndex" to "3",
                "seed" to "6",
                "iteration" to "3",
            )) {
                assertTrue(metadata.contains("\"$key\": \"$value\""), metadata)
            }
            val replay = mutableListOf<ByteArray>()
            DecoderFuzzDriver.mutate(listOf(source), 6uL, iterations = 4, maximumMutations = 3) {
                replay.add(it)
            }
            before.zip(replay).forEach { (expected, actual) -> assertContentEquals(expected, actual) }
        } finally {
            temporary.toFile().deleteRecursively()
        }
    }

    @Test
    fun taskConfigurationContractIsStrictAndReproducible() {
        val configured = NightlyFuzzConfiguration.parse(
            listOf(
                "--raw-seed", "0x10",
                "--raw-iterations", "17",
                "--raw-max-bytes", "33",
                "--module-mutations-per-input", "64",
                "--snapshot-seed", "20",
                "--snapshot-mutation-iterations", "19",
                "--snapshot-property-iterations", "3",
                "--corpus", "corpus",
                "--require-differential",
                "--allow-no-callable-exports",
                "--wasmtime", "/tools/wasmtime",
                "--expected-wasmtime-version", "46.0.1",
                "--wasm3", "/tools/wasm3-stable/wasm3",
                "--expected-wasm3-version", "0.5.0",
                "--wasm3-secondary", "/tools/wasm3-main/wasm3",
                "--expected-wasm3-secondary-version", "0.5.2",
                "--artifacts", "evidence",
                "--max-modules", "23",
                "--max-invocations-per-module", "2",
                "--max-module-bytes", "65536",
                "--process-timeout-ms", "900",
                "--execution-fuel", "12345",
                "--max-runtime-memory-bytes", "131072",
                "--max-table-elements", "64",
                "--minimization-attempts", "7",
            ),
        )

        assertEquals(16uL, configured.rawSeed)
        assertEquals(17, configured.rawIterations)
        assertEquals(33, configured.rawMaximumInputBytes)
        assertEquals(64, configured.moduleMutationsPerInput)
        assertEquals(20uL, configured.snapshotSeed)
        assertEquals(19, configured.snapshotMutationIterations)
        assertEquals(3, configured.snapshotPropertyIterations)
        assertEquals(Path.of("corpus"), configured.corpusDirectory)
        assertTrue(configured.requireDifferential)
        assertFalse(configured.requireCallableExports)
        assertEquals("/tools/wasmtime", configured.wasmtimeExecutable)
        assertEquals("46.0.1", configured.expectedWasmtimeVersion)
        assertEquals("/tools/wasm3-stable/wasm3", configured.wasm3Executable)
        assertEquals("0.5.0", configured.expectedWasm3Version)
        assertEquals("/tools/wasm3-main/wasm3", configured.wasm3SecondaryExecutable)
        assertEquals("0.5.2", configured.expectedWasm3SecondaryVersion)
        assertEquals(Path.of("evidence"), configured.artifactDirectory)
        assertEquals(23, configured.maximumModules)
        assertEquals(2, configured.maximumInvocationsPerModule)
        assertEquals(65_536, configured.maximumModuleBytes)
        assertEquals(900, configured.processTimeoutMillis)
        assertEquals(12_345, configured.executionFuel)
        assertEquals(131_072, configured.maximumRuntimeMemoryBytes)
        assertEquals(64, configured.maximumTableElements)
        assertEquals(7, configured.minimizationAttempts)

        assertFailsWith<IllegalArgumentException> {
            NightlyFuzzConfiguration.parse(listOf("--require-differential"))
        }
        assertFailsWith<IllegalStateException> {
            NightlyFuzzConfiguration.parse(listOf("--not-an-option"))
        }
        assertFailsWith<IllegalArgumentException> {
            NightlyFuzzConfiguration.parse(listOf("--raw-iterations", "-1"))
        }
        // wasm3 without an expected version is rejected: a version-less
        // reference runtime cannot be reproduced or triaged.
        assertFailsWith<IllegalArgumentException> {
            NightlyFuzzConfiguration.parse(listOf("--wasm3", "/tools/wasm3"))
        }
        // wasm3 secondary requires the primary oracle too.
        assertFailsWith<IllegalArgumentException> {
            NightlyFuzzConfiguration.parse(
                listOf(
                    "--wasm3-secondary", "/tools/wasm3-main/wasm3",
                    "--expected-wasm3-secondary-version", "abc123",
                ),
            )
        }
    }

    @Test
    fun rejectsSourceRevisionAsWasm3ReportedVersion() {
        assertFailsWith<IllegalArgumentException> {
            NightlyFuzzConfiguration.parse(
                listOf(
                    "--wasm3", "/tools/wasm3-stable/wasm3",
                    "--expected-wasm3-version", "0.5.0",
                    "--wasm3-secondary", "/tools/wasm3-main/wasm3",
                    "--expected-wasm3-secondary-version",
                    "d77cd814aa0bc68cb1df917580a6304d34cfb30b",
                ),
            )
        }
    }

    @Test
    fun parsesWasmtimeScalarOutputIntoStableTypedValues() {
        val parsed = WasmtimeOutputParser.parseInvocation(
            CapturedProcessOutput(
                command = listOf("wasmtime"),
                exitCode = 0,
                timedOut = false,
                stdout = "-1\n9223372036854775807\nNaN\n-0\n",
                stderr =
                    """
                    warning: using `--invoke` with a function that takes arguments is experimental and may break in the future
                    warning: using `--invoke` with a function that returns values is experimental and may break in the future
                    """.trimIndent(),
            ),
            listOf("i32", "i64", "f32", "f64"),
        )

        assertEquals(
            DifferentialResult.Returned(
                listOf(
                    "i32:-1",
                    "i64:9223372036854775807",
                    "f32:nan",
                    "f64:0x8000000000000000",
                ),
            ),
            parsed,
        )
    }

    @Test
    fun normalizesWasmtimeTrapsAndRejectionsWithoutPathsOrBacktraces() {
        val trap = WasmtimeOutputParser.parseInvocation(
            failedWasmtime(
                """
                Error: failed to invoke `run`
                Caused by:
                  1: wasm trap: integer divide by zero
                """.trimIndent(),
            ),
            listOf("i32"),
        )
        assertEquals(DifferentialResult.Trapped("integer_divide_by_zero"), trap)

        for ((diagnostic, kind) in listOf(
            "array too large" to TrapKind.ARRAY_TOO_LARGE,
            "out of bounds array access" to TrapKind.ARRAY_OUT_OF_BOUNDS,
        )) {
            assertEquals(
                DifferentialResult.Trapped(canonicalTrap(kind)),
                WasmtimeOutputParser.parseInvocation(failedWasmtime("wasm trap: $diagnostic"), emptyList()),
            )
        }

        val rejected = WasmtimeOutputParser.parseInvocation(
            failedWasmtime("Error: failed to compile: invalid input WebAssembly code"),
            emptyList(),
        )
        assertEquals(DifferentialResult.Rejected("validation"), rejected)

        assertFailsWith<FuzzInfrastructureException> {
            WasmtimeOutputParser.parseInvocation(
                failedWasmtime("totally unfamiliar tool failure"),
                emptyList(),
            )
        }
        assertFailsWith<FuzzInfrastructureException> {
            WasmtimeOutputParser.parseInvocation(
                CapturedProcessOutput(
                    command = listOf("wasmtime"),
                    exitCode = -1,
                    timedOut = true,
                    stdout = "",
                    stderr = "",
                ),
                emptyList(),
            )
        }
    }

    @Test
    fun parsesOnlyStructuredWasmtimeVersionOutput() {
        assertEquals(
            "46.0.1",
            WasmtimeOutputParser.parseVersion(
                CapturedProcessOutput(
                    command = listOf("wasmtime", "--version"),
                    exitCode = 0,
                    timedOut = false,
                    stdout = "wasmtime 46.0.1 (release)\n",
                    stderr = "",
                ),
            ),
        )
        assertFailsWith<FuzzInfrastructureException> {
            WasmtimeOutputParser.parseVersion(
                CapturedProcessOutput(
                    command = listOf("wasmtime", "--version"),
                    exitCode = 0,
                    timedOut = false,
                    stdout = "46.0.1\n",
                    stderr = "",
                ),
            )
        }
    }

    // --- wasm3 interpreter parser tests (mirror the wasmtime tests above) ---
    // The wasm3 interpreter (github.com/wasm3/wasm3) prints scalar results
    // on *stderr* with a `Result: ` prefix, unlike wasmtime which uses stdout.

    @Test
    fun parsesWasm3ScalarOutputFromStderrIntoStableTypedValues() {
        val parsed = Wasm3OutputParser.parseInvocation(
            CapturedProcessOutput(
                command = listOf("wasm3"),
                exitCode = 0,
                timedOut = false,
                stdout = "",
                stderr = "Result: -1\nResult: 9223372036854775807\n",
            ),
            listOf("i32", "i64"),
        )
        assertEquals(
            DifferentialResult.Returned(listOf("i32:-1", "i64:9223372036854775807")),
            parsed,
        )
    }

    @Test
    fun parsesWasm3MultiValueResultAsCommaSeparatedOnOneLine() {
        val parsed = Wasm3OutputParser.parseInvocation(
            CapturedProcessOutput(
                command = listOf("wasm3"),
                exitCode = 0,
                timedOut = false,
                stdout = "",
                stderr = "Result: 7, 42\n",
            ),
            listOf("i32", "i32"),
        )
        assertEquals(
            DifferentialResult.Returned(listOf("i32:7", "i32:42")),
            parsed,
        )
    }

    @Test
    fun wasm3AbstainsWhenModuleNeedsNonMvpElementTable() {
        assertEquals(
            DifferentialResult.Abstained("wasm3-unsupported-non-mvp-element-table"),
            Wasm3OutputParser.parseInvocation(
                failedWasm3(
                    """
                    Error: [Fatal] repl_load: element table index must be zero for MVP
                    Error: element table index must be zero for MVP
                    """.trimIndent(),
                ),
                listOf("i32"),
            ),
        )
    }

    @Test
    fun wasm3AbstainsWhenModuleContainsRestrictedOpcode() {
        assertEquals(
            DifferentialResult.Abstained("wasm3-unsupported-restricted-opcode"),
            Wasm3OutputParser.parseInvocation(
                failedWasm3(
                    """
                    Error: [Fatal] repl_load: restricted opcode
                    Error: restricted opcode
                    """.trimIndent(),
                ),
                listOf("i64"),
            ),
        )
    }

    @Test
    fun normalizesWasm3TrapsViaCanonicalWasm3TrapTable() {
        // `[trap] unreachable executed` lacks the `wasm trap` substring that
        // the wasmtime-oriented canonicalTrap overload requires, so it must go
        // through canonicalWasm3Trap to map to the canonical `unreachable`.
        assertEquals(
            DifferentialResult.Trapped("unreachable"),
            Wasm3OutputParser.parseInvocation(
                failedWasm3("[trap] unreachable executed"),
                listOf("i32"),
            ),
        )
        assertEquals(
            DifferentialResult.Trapped("integer_divide_by_zero"),
            Wasm3OutputParser.parseInvocation(
                failedWasm3("[trap] integer divide by zero"),
                listOf("i32"),
            ),
        )
        assertEquals(
            DifferentialResult.Trapped("call_stack_exhausted"),
            Wasm3OutputParser.parseInvocation(
                failedWasm3("[trap] stack overflow"),
                listOf("i32"),
            ),
        )
        // program_exit / program_abort are wasm3-specific WASI signals recorded
        // as distinct canonicals so a divergence on them is minimized as a real
        // finding rather than treated as infrastructure noise.
        assertEquals(
            DifferentialResult.Trapped("program_exit"),
            Wasm3OutputParser.parseInvocation(
                failedWasm3("[trap] program called exit"),
                listOf("i32"),
            ),
        )
        assertFailsWith<FuzzInfrastructureException> {
            Wasm3OutputParser.parseInvocation(
                failedWasm3("totally unfamiliar tool failure"),
                emptyList(),
            )
        }
        assertFailsWith<FuzzInfrastructureException> {
            Wasm3OutputParser.parseInvocation(
                CapturedProcessOutput(
                    command = listOf("wasm3"),
                    exitCode = -1,
                    timedOut = true,
                    stdout = "",
                    stderr = "",
                ),
                emptyList(),
            )
        }
    }

    @Test
    fun parsesOnlyStructuredWasm3VersionOutput() {
        // wasm3 prints `Wasm3 v0.5.2 ...` (capital W); parser is case-insensitive.
        assertEquals(
            "0.5.2",
            Wasm3OutputParser.parseVersion(
                CapturedProcessOutput(
                    command = listOf("wasm3", "--version"),
                    exitCode = 0,
                    timedOut = false,
                    stdout = "Wasm3 v0.5.2 on linux\n",
                    stderr = "",
                ),
            ),
        )
        assertFailsWith<FuzzInfrastructureException> {
            Wasm3OutputParser.parseVersion(
                CapturedProcessOutput(
                    command = listOf("wasm3", "--version"),
                    exitCode = 0,
                    timedOut = false,
                    stdout = "0.5.2\n",
                    stderr = "",
                ),
            )
        }
    }

    @Test
    fun wasm3EngineAbstainsOnFloatResultTypesWithoutSpawning() = runBlocking {
        // wasm3 prints floats via lossy %.7g/%.15g, which loses precision bits.
        // The engine must abstain (and never start a subprocess) rather than
        // emit false divergences.
        val configuration = NightlyFuzzConfiguration(
            rawIterations = 0,
            snapshotMutationIterations = 0,
            snapshotPropertyIterations = 0,
            wasm3Executable = "/nonexistent/wasm3",
            expectedWasm3Version = "0.5.0",
            processTimeoutMillis = 100,
        )
        val engine = Wasm3DifferentialEngine(
            configuration,
            BoundedProcessRunner(),
            Files.createTempDirectory("kwasm-wasm3-abstain-").also { it.toFile().deleteOnExit() },
            executable = "/nonexistent/wasm3",
        )
        val result = engine.execute(
            byteArrayOf(0x00, 0x61, 0x73, 0x6D),
            DifferentialInvocation(export = "f", resultTypes = listOf("f32")),
        )
        assertIs<DifferentialResult.Abstained>(result)
        assertEquals("wasm3-prints-float-with-lossy-precision", result.reason)
    }

    @Test
    fun boundedProcessRunnerCapturesStreamsExitAndTimeout() {
        val runner = BoundedProcessRunner(maximumCapturedBytes = 128)
        val normal = runner.run(
            fixtureCommand("emit", "7"),
            Duration.ofSeconds(5),
        )
        assertEquals(7, normal.exitCode)
        assertEquals("fixture-out", normal.stdout)
        assertEquals("fixture-err", normal.stderr)
        assertFalse(normal.timedOut)

        val truncated = runner.run(
            fixtureCommand("large"),
            Duration.ofSeconds(5),
        )
        assertTrue(truncated.stdoutTruncated)
        assertEquals(128, truncated.stdout.length)

        val timedOut = runner.run(
            fixtureCommand("sleep"),
            Duration.ofMillis(100),
        )
        assertTrue(timedOut.timedOut)
        assertEquals(-1, timedOut.exitCode)
    }

    @Test
    fun immediateTimeoutCanClosePipesBeforeTheReadersStart() {
        val runner = BoundedProcessRunner()
        repeat(10) {
            val result = runner.run(fixtureCommand("sleep"), Duration.ofNanos(1))
            assertTrue(result.timedOut)
            assertEquals(-1, result.exitCode)
            assertFailsWith<FuzzInfrastructureException> {
                requireInfrastructureCompletion(result, "fixture")
            }
        }
    }

    @Test
    fun realKwasmAdapterReturnsAndTrapsWithTheSharedNormalization() = runBlocking {
        val bytes = WatComposer.compose(
            """
            (module
              (func (export "value")
                (param i32 i64 f32 f64)
                (result i32)
                local.get 0)
              (func (export "boom") (result i32)
                unreachable))
            """.trimIndent(),
        )
        val engine = KwasmDifferentialEngine(
            NightlyFuzzConfiguration(
                rawIterations = 0,
                snapshotMutationIterations = 0,
                snapshotPropertyIterations = 0,
            ),
        )
        assertEquals(
            DifferentialResult.Returned(listOf("i32:-1")),
            engine.execute(
                bytes,
                DifferentialInvocation(
                    export = "value",
                    arguments = listOf("-1", "2", "1.5", "-2.25"),
                    resultTypes = listOf("i32"),
                ),
            ),
        )
        assertEquals(
            DifferentialResult.Trapped("unreachable"),
            engine.execute(
                bytes,
                DifferentialInvocation("boom", resultTypes = listOf("i32")),
            ),
        )
    }

    private val bitAndTableModule = WatComposer.compose(
        """
        (module
          (type (func))
          (table 1 funcref)
          (func (export "bits64") (result i64)
            f64.const -nan:0xffffffffffe00
            i64.reinterpret_f64
            i64.popcnt
            i64.const 55
            i64.rotl)
          (func (export "bits32") (result i32)
            f32.const -nan:0x400123
            i32.reinterpret_f32)
          (func (export "outside") i32.const 1 call_indirect (type 0))
          (func (export "empty") i32.const 0 call_indirect (type 0))
          (func (export "table") i32.const 1 table.get 0 drop))
        """.trimIndent(),
    )

    @Test
    fun differentialExecutionPreservesExplicitNanBitsAsIntegerData() = runBlocking {
        val engine = KwasmDifferentialEngine(NightlyFuzzConfiguration())
        for ((export, type, value) in listOf(
            Triple("bits64", "i64", "1981583836043018240"),
            Triple("bits32", "i32", "-4194013"),
        )) {
            val result = engine.execute(bitAndTableModule, DifferentialInvocation(export, resultTypes = listOf(type)))
            assertEquals(DifferentialResult.Returned(listOf("$type:$value")), result)
        }
    }

    @Test
    fun tableBoundsAgreeAcrossAdaptersAndRemainDistinctFromNullSlots() = runBlocking {
        val engine = KwasmDifferentialEngine(NightlyFuzzConfiguration())
        val bounds = DifferentialResult.Trapped("out_of_bounds_table")
        val empty = DifferentialResult.Trapped("uninitialized_element")
        for (export in listOf("outside", "table")) {
            assertEquals(bounds, engine.execute(bitAndTableModule, DifferentialInvocation(export)))
        }
        assertEquals(empty, engine.execute(bitAndTableModule, DifferentialInvocation("empty")))
        assertEquals(
            bounds,
            WasmtimeOutputParser.parseInvocation(
                failedWasmtime("wasm trap: undefined element: out of bounds table access"), emptyList(),
            ),
        )
        assertEquals(
            bounds,
            Wasm3OutputParser.parseInvocation(failedWasm3("[trap] undefined element"), emptyList()),
        )
        assertEquals(
            empty,
            Wasm3OutputParser.parseInvocation(failedWasm3("[trap] null table element"), emptyList()),
        )
    }

    @Test
    fun distinguishInstantiationTrapsFromTrapsInsideTheInvokedFunction() = runBlocking {
        val engine = KwasmDifferentialEngine(NightlyFuzzConfiguration())
        for ((snippet, diagnostic, kind) in listOf(
            Triple("(memory 0) (data (i32.const 0) \"x\")", "out of bounds memory access", "out_of_bounds_memory"),
            Triple("(table 0 funcref) (elem (i32.const 0) func 0)", "out of bounds table access", "out_of_bounds_table"),
            Triple("(func unreachable) (start 0)", "wasm `unreachable` instruction executed", "unreachable"),
        )) {
            val module = WatComposer.compose("(module $snippet (func (export \"run\")))")
            val expected = DifferentialResult.Trapped("instantiation:$kind")
            assertEquals(expected, engine.execute(module, DifferentialInvocation("run")))
            assertEquals(
                expected,
                WasmtimeOutputParser.parseInvocation(
                    failedWasmtime("0: failed to instantiate \"guest.wasm\"\n1: wasm trap: $diagnostic"),
                    emptyList(),
                ),
            )
            assertEquals(
                DifferentialResult.Trapped(kind),
                WasmtimeOutputParser.parseInvocation(
                    failedWasmtime("0: failed to invoke `integer overflow`\n1: wasm trap: $diagnostic"),
                    emptyList(),
                ),
            )
        }
        assertEquals(
            DifferentialResult.Trapped("instantiation:out_of_bounds_memory"),
            Wasm3OutputParser.parseInvocation(
                failedWasm3("Error: [Fatal] repl_load: data segment out of bounds\nError: data segment out of bounds"),
                emptyList(),
            ),
        )
    }

    @Test
    fun wasm3VoidResultIsAnEmptyReturnOnlyForAVoidSignature() {
        val output = CapturedProcessOutput(
            command = listOf("wasm3"),
            exitCode = 0,
            timedOut = false,
            stdout = "",
            stderr = "Result: <Empty Stack>\n",
        )
        assertEquals(DifferentialResult.Returned(emptyList()), Wasm3OutputParser.parseInvocation(output, emptyList()))
        assertFailsWith<FuzzInfrastructureException> {
            Wasm3OutputParser.parseInvocation(output, listOf("i32"))
        }
    }

    @Test
    fun scalarInvocationSelectionIsSortedBoundedAndTyped() {
        val module = Module.decode(
            WatComposer.compose(
                """
                (module
                  (func (export "z") (param i32) (result f32)
                    f32.const 1)
                  (func (export "a") (result i64)
                    i64.const 2)
                  (memory (export "memory") 1))
                """.trimIndent(),
            ),
        )
        val selected = selectScalarInvocations(module, maximum = 1, caseIndex = 0)
        assertEquals(1, selected.size)
        assertEquals("a", selected.single().export)
        assertEquals(listOf("i64"), selected.single().resultTypes)
    }

    @Test
    fun realSnapshotPropertyAndHostileMutationSmoke() = runBlocking {
        val temporary = Files.createTempDirectory("kwasm-snapshot-fuzz-test-")
        try {
            val configuration = NightlyFuzzConfiguration(
                rawIterations = 0,
                snapshotSeed = 123u,
                snapshotMutationIterations = 32,
                snapshotPropertyIterations = 3,
                artifactDirectory = temporary,
                processTimeoutMillis = 5_000,
            )
            val report = SnapshotRobustnessDriver(
                configuration,
                FuzzEvidenceStore(temporary),
            ).run()

            assertEquals(3, report.propertyChecks)
            assertEquals(32, report.mutationIterations)
            assertEquals(
                32,
                report.inspectRejections + report.restoreRejections + report.acceptedMutations,
            )
        } finally {
            temporary.toFile().deleteRecursively()
        }
    }

    private fun fixtureCommand(vararg arguments: String): List<String> =
        buildList {
            add(Path.of(System.getProperty("java.home"), "bin", "java").toString())
            add("-cp")
            add(System.getProperty("java.class.path"))
            add(ProcessFixture::class.qualifiedName!!)
            addAll(arguments)
        }

    private fun failedWasmtime(stderr: String): CapturedProcessOutput =
        CapturedProcessOutput(
            command = listOf("wasmtime"),
            exitCode = 1,
            timedOut = false,
            stdout = "",
            stderr = stderr,
        )

    private fun failedWasm3(stderr: String): CapturedProcessOutput =
        CapturedProcessOutput(
            command = listOf("wasm3"),
            exitCode = 1,
            timedOut = false,
            stdout = "",
            stderr = stderr,
        )
}

internal object ProcessFixture {
    @JvmStatic
    fun main(arguments: Array<String>) {
        when (arguments.singleOrNull()) {
            "large" -> print("x".repeat(4_096))
            "sleep" -> Thread.sleep(10_000)
            else -> {
                check(arguments.size == 2 && arguments[0] == "emit")
                print("fixture-out")
                System.err.print("fixture-err")
                kotlin.system.exitProcess(arguments[1].toInt())
            }
        }
    }
}
