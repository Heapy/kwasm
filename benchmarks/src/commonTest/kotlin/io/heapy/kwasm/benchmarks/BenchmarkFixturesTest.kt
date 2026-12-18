package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.CheckpointMode
import io.heapy.kwasm.Instance
import io.heapy.kwasm.binary.Module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class BenchmarkFixturesTest {
    @Test
    fun guestExceptionsPreserveTheTaggedValueWhenUnwinding() {
        val transfers = GuestExceptionBenchmark()
        transfers.prepare()
        try {
            val expected = (1..1024).sum()
            assertEquals(expected, transfers.normalReturn())
            assertEquals(expected, transfers.localThrow())
            assertEquals(expected, transfers.calleeThrow())
        } finally {
            transfers.cleanup()
        }
    }

    @Test
    fun guestCallsPreserveMixedArgumentsAcrossEveryCallForm() {
        val calls = GuestCallBenchmark()
        calls.prepare()
        try {
            val expected = (1..4096).sum() + 4096 * (11 + 13 + 17)
            assertEquals(expected, calls.direct())
            assertEquals(expected, calls.indirect())
            assertEquals(expected, calls.reference())
            assertEquals(expected, calls.tailDirect())
            assertEquals(expected, calls.tailIndirect())
            assertEquals(expected, calls.tailReference())
        } finally {
            calls.cleanup()
        }
    }

    @Test
    fun moduleReuseResolvesTheLastExportAndVisitsEveryBodyAcrossStores() {
        val reuse = ModuleReuseBenchmark()
        reuse.prepare()
        try {
            repeat(2) {
                assertEquals("method_0", reuse.singleExport())
                assertEquals("method_1023", reuse.manyExports())
                assertEquals(8_386_560, reuse.firstExecution())
                assertEquals(8_386_560, reuse.repeatedExecution())
                assertEquals(8_386_560, reuse.alternatingStores())
            }
        } finally {
            reuse.cleanup()
        }
    }

    @Test
    fun packedFieldsMatchTheHostCalculation() {
        val workloads = I32ExpressionPlanBenchmark()
        workloads.prepare()
        try {
            var input = 0x13579BDF
            var expected = 0
            repeat(250_000) {
                input = input * 1_664_525 + 1_013_904_223
                expected += (input ushr 24) + ((input ushr 16) and 255) + ((input ushr 8) and 255)
            }
            assertEquals(expected, workloads.fields())
        } finally {
            workloads.cleanup()
        }
    }

    @Test
    fun wasmGcWorkloadsExerciseGuestDataAndResumeSnapshots() {
        val workloads = WasmGcBenchmark()
        workloads.prepare()
        try {
            assertEquals(65_536, workloads.arrayNewI32())
            assertEquals(65_536, workloads.arrayNewI8())
            assertEquals(4_096 * 7, workloads.arrayReadI32())
            assertEquals(4_095, workloads.arrayWriteI32())
            assertEquals(7, workloads.arrayCopyI32())
            assertEquals(1_023, workloads.structNewMixed())
            check(workloads.snapshotCapture() >= 65_536 * 4)
            assertEquals(65_535, workloads.snapshotRestore())
            assertEquals(65_535, workloads.snapshotRoundTrip())
        } finally {
            workloads.cleanup()
        }
    }

    @Test
    fun coreMarkContractUsesFixedWorkAndDeterministicGuestTime() {
        var iterations = 0
        CoreMarkFixture.configureIterations(
            readInt = { address ->
                when (address) {
                    812 -> 2_840
                    2_840 -> iterations
                    else -> error("unexpected CoreMark address $address")
                }
            },
            writeInt = { address, value ->
                assertEquals(2_840, address)
                iterations = value
            },
        )

        assertEquals(CoreMarkFixture.FIXED_ITERATIONS, iterations)
        val clock = CoreMarkFixture.Clock()
        assertEquals(0L, clock.readMilliseconds())
        assertEquals(10_000L, clock.readMilliseconds())
        assertEquals(20_000L, clock.readMilliseconds())
        assertEquals(10f, CoreMarkFixture.requireValidScore(10f))
        assertFailsWith<IllegalStateException> {
            CoreMarkFixture.requireValidScore(0f)
        }
    }

    @Test
    fun coreMarkRuntimesExecuteTheSameFixedWorkWhenFixtureIsAvailable() {
        if (PlatformBinary.environment("KWASM_COREMARK_WASM").isNullOrBlank()) return

        val kwasm = ExternalCoreMarkBenchmark().apply { prepare() }
        try {
            val chasm = PinnedChasmBenchmark().apply { prepare() }
            assertEquals(10f, kwasm.coreMarkWasm())
            assertEquals(10f, chasm.coreMark())
        } finally {
            kwasm.cleanup()
        }
    }

    @Test
    fun fibFixtureExecutesTheRequiredGuestAlgorithm(): Unit = runBlocking {
        val instance = BenchmarkFixtures.instance(BenchmarkFixtures.fibModule)

        assertEquals(55, BenchmarkFixtures.invokeI32(instance, "fib", 10))
    }

    @Test
    fun shaFixtureMatchesTheHostReferenceLoop(): Unit = runBlocking {
        val rounds = 32
        val seed = 0x6A09_E667
        val instance = BenchmarkFixtures.instance(BenchmarkFixtures.sha256LoopModule)

        assertEquals(
            shaReference(rounds, seed),
            BenchmarkFixtures.invokeI32(instance, "sha256_loop", rounds, seed),
        )
    }

    @Test
    fun jsonFixtureScansTheExactEmbeddedDocument(): Unit = runBlocking {
        val instance = BenchmarkFixtures.instance(BenchmarkFixtures.jsonModule)

        assertEquals(
            jsonReference(BenchmarkFixtures.JSON_DOCUMENT),
            BenchmarkFixtures.invokeI32(
                instance,
                "parse_json",
                BenchmarkFixtures.JSON_DOCUMENT.length,
            ),
        )
    }

    @Test
    fun compiledOutEquivalentDoesNotChangeGuestResults(): Unit = runBlocking {
        val enabled = BenchmarkFixtures.instance(BenchmarkFixtures.sha256LoopModule)
        val compiledOut = BenchmarkFixtures.instance(
            BenchmarkFixtures.sha256LoopModule,
            CheckpointMode.CompiledOutEquivalent,
        )

        assertEquals(
            BenchmarkFixtures.invokeI32(enabled, "sha256_loop", 64, 7),
            BenchmarkFixtures.invokeI32(compiledOut, "sha256_loop", 64, 7),
        )
    }

    @Test
    fun startupFixtureHasTheExactRequiredEncodedSize() {
        val bytes = BenchmarkFixtures.exactSizeModule(5 * 1024 * 1024)
        val module = Module.decode(bytes)

        assertEquals(5 * 1024 * 1024, bytes.size)
        assertEquals(bytes.size, module.encodedSizeBytes)
        assertEquals(0, Instance(module).functionCount)
    }

    private fun shaReference(rounds: Int, seed: Int): Int {
        var state = seed
        repeat(rounds) { round ->
            val sigma0 = rotateRight(state, 2) xor
                rotateRight(state, 13) xor
                rotateRight(state, 22)
            val sigma1 = rotateRight(state, 6) xor
                rotateRight(state, 11) xor
                rotateRight(state, 25)
            state = sigma0 + sigma1 + round + 0x428A_2F98
        }
        return state
    }

    private fun rotateRight(value: Int, bits: Int): Int =
        (value ushr bits) or (value shl (32 - bits))

    private fun jsonReference(document: String): Int {
        var depth = 0
        var quotes = 0
        var checksum = 0
        document.forEach { character ->
            checksum = checksum * 31 xor character.code
            when (character) {
                '{', '[' -> depth += 1
                '}', ']' -> depth -= 1
                '"' -> quotes += 1
            }
        }
        return checksum xor depth xor quotes
    }
}
