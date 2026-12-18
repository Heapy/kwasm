package io.heapy.kwasm.bindgen.runtime

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.ExternalValue
import io.heapy.kwasm.Instance
import io.heapy.kwasm.Linker
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.UncaughtWasmException
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.bindgen.WasmAbiArguments
import io.heapy.kwasm.bindgen.WasmAbiCodec
import io.heapy.kwasm.bindgen.WasmAbiValue
import io.heapy.kwasm.bindgen.WasmGuestRuntimeAbi
import io.heapy.kwasm.bindgen.WasmGuestRuntimeRequestCodec
import io.heapy.kwasm.bindgen.WasmImportBinding
import io.heapy.kwasm.wasi.BufferWasiOutput
import io.heapy.kwasm.wasi.FixedWasiClock
import io.heapy.kwasm.wasi.KotlinWasiRandom
import io.heapy.kwasm.wasi.WASI_SNAPSHOT_PREVIEW1
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.WasiPreview1
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime

/** Both host runtimes execute the same linked Kotlin/WASI program and check its ABI. */
internal object CompilerGuest {
    suspend fun execute(
        version: String,
        name: String,
        bytes: ByteArray,
        profileHeap: Boolean,
        codeSamples: Int,
    ) {
        // Module.decode performs both binary decoding and the pure validation
        // phase, so no unvalidated compiler output reaches instantiation.
        val module = Module.decode(
            bytes,
            ModuleValidationLimits(allowInertV128Types = true),
        )
        val legacyExceptionInstructions =
            module.countInstructions { it is Instr.LegacyTry }
        val standardizedExceptionInstructions =
            module.countInstructions { it is Instr.TryTable }
        when {
            version.endsWith(LEGACY_EH_SUFFIX) -> assertTrue(
                legacyExceptionInstructions > 0,
                "Kotlin $version output did not contain the required legacy EH encoding " +
                    "(legacy=$legacyExceptionInstructions, " +
                    "standardized=$standardizedExceptionInstructions)",
            )
            version.endsWith(NEW_EH_SUFFIX) -> assertTrue(
                standardizedExceptionInstructions > 0,
                "Kotlin $version output did not contain the standardized EH encoding " +
                    "(legacy=$legacyExceptionInstructions, " +
                    "standardized=$standardizedExceptionInstructions)",
            )
        }
        var bindgenCalls = 0
        val profile = if (profileHeap) GuestHeapProfile() else null
        val guest = link(module, version, name, StoreConfig(listener = profile)) { bindgenCalls++ }
        val instance = guest.instance
        try {
            guest.runSuite()
            assertEquals(
                listOf(Value.I32(42)),
                instance.invoke(HOST_ROUND_TRIP_EXPORT),
                "Kotlin $version guest begin/finish transport did not return the host result",
            )
            assertEquals(
                1,
                bindgenCalls,
                "Kotlin $version compatibility probe must cross the host boundary once",
            )

            checkGuestExports(instance, version)
            assertEquals(2, bindgenCalls)
            profile?.report(version, instance.store.gcHeapStats())
        } finally {
            instance.store.cancel()
        }
        if (codeSamples > 0) profileCode(module, version, name, codeSamples)
    }

    private suspend fun link(
        module: Module,
        version: String,
        name: String,
        config: StoreConfig = StoreConfig(),
        deterministic: Boolean = false,
        onBindgen: () -> Unit = {},
    ): LinkedGuest {
        val standardOutput = BufferWasiOutput()
        val standardError = BufferWasiOutput()
        val wasiConfig = WasiConfig(
            arguments = listOf(name),
            standardOutput = standardOutput,
            standardError = standardError,
        )
        val wasi = WasiPreview1(
            if (deterministic) wasiConfig.copy(clock = FixedWasiClock(), random = KotlinWasiRandom(Random(0)))
            else wasiConfig,
        )
        val bindgen = KwasmBindgenHostImportRegistry(
            listOf(
                WasmImportBinding(
                    boundary = "test:wasm-compiler",
                    function = "add",
                    isSuspend = false,
                ) { payload ->
                    val arguments = WasmAbiArguments(WasmAbiCodec.decode(payload))
                    arguments.requireSize(2)
                    onBindgen()
                    WasmAbiCodec.encode(
                        WasmAbiValue.Int32(
                            arguments.int32(0) + arguments.int32(1),
                        ),
                    )
                },
            ),
        )
        val linker = Linker()
        module.imports
            .filter { it.module == WASI_SNAPSHOT_PREVIEW1 }
            .distinctBy { it.field }
            .forEach { import ->
                check(import.desc is ImportDesc.Function) {
                    "Kotlin/Wasm imported non-function WASI value '${import.field}'"
                }
                linker.define(
                    import.module,
                    import.field,
                    ExternalValue.Function(wasi.hostImport(import.field)),
                )
            }
        bindgen.define(linker)

        val supportedModules = setOf(
            WASI_SNAPSHOT_PREVIEW1,
            WasmGuestRuntimeAbi.HOST_IMPORT_MODULE,
        )
        assertEquals(
            emptySet(),
            module.imports.mapTo(mutableSetOf()) { it.module } - supportedModules,
            "Kotlin $version output introduced an unsupported import module",
        )

        val instance = linker.instantiate(module, Store(config))
        wasi.attach(instance)
        instance.runStart()
        return LinkedGuest(instance, version, standardOutput, standardError)
    }

    private class LinkedGuest(
        val instance: Instance,
        val version: String,
        val standardOutput: BufferWasiOutput,
        val standardError: BufferWasiOutput,
    ) {
        suspend fun runSuite(): Long {
            standardOutput.clear()
            standardError.clear()
            val elapsed = measureTime { assertEquals(emptyList(), instance.invoke("startUnitTests")) }
            val testOutput = standardOutput.text() + standardError.text()
            assertTrue(
                testOutput.contains("WasmAbiCodecTest"),
                "Kotlin $version test runner did not report the known ABI suite:\n$testOutput",
            )
            assertTrue(
                testOutput.contains(COMPATIBILITY_CORPUS_SUITE),
                "Kotlin $version test runner did not execute the TCK-5 corpus:\n$testOutput",
            )
            assertTrue(
                testOutput.contains(HELLO_MARKER),
                "Kotlin $version did not execute the wasmWasi hello-world probe:\n$testOutput",
            )
            assertTrue(
                testOutput.contains("testFinished"),
                "Kotlin $version test runner produced no completed test event:\n$testOutput",
            )
            assertFalse(
                testOutput.contains("testFailed"),
                "Kotlin $version Wasm test suite reported a failure:\n$testOutput",
            )

            return elapsed.inWholeMicroseconds
        }
    }

    /** Time guest execution only. Check the full test output after each sample. */
    private suspend fun profileCode(module: Module, version: String, name: String, samples: Int) {
        val first = link(module, version, name)
        val second = link(module, version, name)
        try {
            first.runSuite()
            second.runSuite()
            println("KWASM_GUEST_PROGRAM compiler=$version sha256=${module.encodedSha256().toHexString()} " +
                "functions=${module.functions.size}")
            repeat(samples) { sample ->
                val fresh = link(module, version, name)
                val cold = try {
                    fresh.runSuite()
                } finally {
                    fresh.instance.store.cancel()
                }
                second.runSuite()
                val alternate = first.runSuite()
                val warm = first.runSuite()
                println("KWASM_GUEST_EXECUTION sample=$sample coldUs=$cold alternateUs=$alternate warmUs=$warm")
            }
            println("KWASM_GUEST_CODE ${first.instance.store.codeCacheStats()}")
        } finally {
            first.instance.store.cancel()
            second.instance.store.cancel()
        }
        val limits = ExecutionLimits(maxGcHeapBytes = 256L * 1024 * 1024)
        val limited = link(module, version, name, StoreConfig(limits = limits))
        try {
            val elapsed = limited.runSuite()
            val store = limited.instance.store
            println("KWASM_GUEST_LIMIT coldUs=$elapsed ${store.gcTraceStats()} ${store.gcHeapStats()}")
        } finally {
            limited.instance.store.cancel()
        }
        checkDispatchParity(module, version, name)
    }

    /** Compare execution modes on identical WASI inputs after all timing samples. */
    private suspend fun checkDispatchParity(module: Module, version: String, name: String) {
        val profile = GuestExecutionProfile(module)
        val metered = StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE)
        val scalar = metered.copy(instructionCosts = profile, listener = profile)
        val expected = link(module, version, name, scalar, deterministic = true)
        try {
            expected.runSuite()
            for (config in listOf(metered, StoreConfig())) {
                val actual = link(module, version, name, config, deterministic = true)
                try {
                    actual.runSuite()
                    val store = actual.instance.store
                    if (config.fuelEnabled) assertEquals(expected.instance.store.fuel, store.fuel)
                    assertContentEquals(expected.standardOutput.bytes(), actual.standardOutput.bytes())
                    assertContentEquals(expected.standardError.bytes(), actual.standardError.bytes())
                    assertEquals(expected.instance.store.gcHeapStats(), store.gcHeapStats())
                    assertEquals(expected.instance.tables.map { it.size }, actual.instance.tables.map { it.size })
                    expected.instance.memories.forEachIndexed { index, memory ->
                        val bytes = memory.borrowBytes()
                        val other = actual.instance.memories[index].borrowBytes()
                        assertEquals(bytes.size, other.size)
                        assertTrue(bytes.contentEquals(other), "linear memory $index differs after execution")
                    }
                } finally {
                    actual.instance.store.cancel()
                }
            }
            profile.report(scalar.initialFuel - expected.instance.store.fuel)
        } finally {
            expected.instance.store.cancel()
        }
    }

    private suspend fun checkGuestExports(instance: Instance, version: String) {
        suspend fun allocate(size: Int): Value.I32 = instance.invoke(
            WasmGuestRuntimeAbi.ALLOCATE_EXPORT,
            listOf(Value.I32(size)),
        ).single() as Value.I32

        suspend fun free(pointer: Value.I32, size: Int) {
            instance.invoke(WasmGuestRuntimeAbi.FREE_EXPORT, listOf(pointer, Value.I32(size)))
        }

        assertEquals(emptyList(), instance.invoke(INSTALL_TEST_ROUTES))
        val memory = instance.requireBindgenMemory()
        val contents = ByteArray(48) { 27 }
        val pointer = allocate(contents.size)
        contents.copyInto(memory.borrowBytes(), pointer.v)
        assertFailsWith<UncaughtWasmException> { free(pointer, contents.size - 1) }
        val other = allocate(5)
        assertTrue(other.v >= pointer.v + contents.size || other.v + 5 <= pointer.v)
        free(other, 5)

        // The guest-to-host transport must leave every live allocation intact.
        assertEquals(listOf(Value.I32(42)), instance.invoke(HOST_ROUND_TRIP_EXPORT))
        assertContentEquals(contents, memory.borrowBytes().copyOfRange(pointer.v, pointer.v + contents.size))
        free(pointer, contents.size)

        val request = WasmGuestRuntimeRequestCodec.encode("test:raw", "echo", byteArrayOf())
        val source = allocate(request.size)
        request.copyInto(memory.borrowBytes(), source.v)
        val reply = instance.invoke(
            WasmGuestRuntimeAbi.INVOKE_EXPORT,
            listOf(source, Value.I32(request.size)),
        ).single() as Value.I64
        assertEquals(0L, reply.v ushr 32)
        val empty = Value.I32(reply.v.toInt())
        assertTrue(empty.v < source.v || empty.v >= source.v + request.size)
        free(source, request.size)
        val next = allocate(1)
        assertTrue(next != empty)
        free(empty, 0)
        free(next, 1)

        val host = instance.asBindgenHostInvoker()
        val echo = byteArrayOf(21, 42)
        assertContentEquals(echo, host.invoke("test:raw", "echo", echo))
        assertContentEquals(
            WasmAbiCodec.encode(WasmAbiValue.Int32(42)),
            host.invokeSuspend(
                "test:wasm-compiler",
                "add",
                WasmAbiCodec.encode(WasmAbiValue.Int32(17), WasmAbiValue.Int32(25)),
            ),
        )
        for (input in listOf(byteArrayOf(11, 12), byteArrayOf(), byteArrayOf(19), byteArrayOf())) {
            assertContentEquals(
                input,
                host.invokeSuspend("test:raw", "echo", input),
                "Kotlin $version returning ${input.size} bytes from guest memory",
            )
        }
    }

    private const val INSTALL_TEST_ROUTES = "__kwasm_bindgen_install_test_routes_v1"
    private const val HOST_ROUND_TRIP_EXPORT: String =
        "__kwasm_bindgen_host_round_trip_v1"
    private const val LEGACY_EH_SUFFIX: String = "-legacy-eh"
    private const val NEW_EH_SUFFIX: String = "-new-eh"
    private const val COMPATIBILITY_CORPUS_SUITE: String =
        "KotlinWasmCompatibilityCorpusTest"
    private const val HELLO_MARKER: String =
        "KWASM_KOTLIN_WASM_WASI_HELLO"
}

private fun Module.countInstructions(predicate: (Instr) -> Boolean): Int =
    functions.sumOf { function ->
        function.body.sumOf { instruction -> instruction.countInstructions(predicate) }
    }

private fun Instr.countInstructions(predicate: (Instr) -> Boolean): Int {
    val nested =
        when (this) {
            is Instr.Block -> body.sumOf { it.countInstructions(predicate) }
            is Instr.Loop -> body.sumOf { it.countInstructions(predicate) }
            is Instr.If ->
                thenBody.sumOf { it.countInstructions(predicate) } +
                    elseBody.sumOf { it.countInstructions(predicate) }
            is Instr.TryTable -> body.sumOf { it.countInstructions(predicate) }
            is Instr.LegacyTry ->
                body.sumOf { it.countInstructions(predicate) } +
                    catches.sumOf { catcher ->
                        catcher.body.sumOf { it.countInstructions(predicate) }
                    } +
                    catchAll.orEmpty().sumOf { it.countInstructions(predicate) }
            else -> 0
        }
    return if (predicate(this)) nested + 1 else nested
}
