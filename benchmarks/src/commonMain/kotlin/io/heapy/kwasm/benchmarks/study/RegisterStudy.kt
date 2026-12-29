package io.heapy.kwasm.benchmarks.study

import io.heapy.kwasm.CheckpointMode
import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.ExternalValue
import io.heapy.kwasm.HostFunction
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.Linker
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.benchmarks.BenchmarkFixtures
import io.heapy.kwasm.benchmarks.CoreMarkFixture
import io.heapy.kwasm.benchmarks.PlatformBinary
import io.heapy.kwasm.benchmarks.study.plugin.PluginBatch
import io.heapy.kwasm.benchmarks.TypedNumericStackBenchmark
import io.heapy.kwasm.benchmarks.instantiateCoreMark
import io.heapy.kwasm.benchmarks.wasi.Streams
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.bindgen.WasmAbiCodec
import io.heapy.kwasm.bindgen.WasmAbiValue
import io.heapy.kwasm.bindgen.runtime.KwasmBindgenHostImportRegistry
import io.heapy.kwasm.bindgen.runtime.asBindgenHostInvoker
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.kotlinVectorLoops
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wasi.BufferWasiOutput
import io.heapy.kwasm.wasi.FixedWasiClock
import io.heapy.kwasm.wasi.KotlinWasiRandom
import io.heapy.kwasm.wasi.WASI_SNAPSHOT_PREVIEW1
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.WasiPreview1
import io.heapy.kwasm.wasi.WasiProcessExit
import io.heapy.kwasm.wat.WatComposer
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking

public fun studyBytes(name: String): ByteArray = when (name) {
    "coremark", "fuel" -> PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_COREMARK_WASM")))
    "plugin" -> PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_PLUGIN_MODULE")))
    "cli" -> PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_CLI_GUEST")))
    "c-mixer" -> PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_MIXER_GUEST")))
    "kotlin", "kotlin-echo" -> PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_KOTLIN_GUEST")))
    "compile", "layout", "scroll" -> PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_STUDY_GUEST")))
    "audio", "audio-simd" -> WatComposer.compose(audioModule(name == "audio-simd"))
    "sub-simd", "mul-simd", "copy-simd", "fill-simd" ->
        WatComposer.compose(audioModule(true, name.substringBefore('-')))
    "fib" -> BenchmarkFixtures.fibModule
    "mixed" -> WatComposer.compose(TypedNumericStackBenchmark.MIXED_NUMERIC_WAT)
    "scalar" -> WatComposer.compose(SCALAR_LOOP)
    "procedures" -> WatComposer.compose(PROCEDURE_LOOP)
    "binding" -> WatComposer.compose(BINDING_LOOP)
    "suspend" -> WatComposer.compose(SUSPENDING_LOOP)
    "state" -> WatComposer.compose(STATEFUL_LOOP)
    else -> error("unknown register workload $name")
}

/** One guest and one store per process. The driver interleaves independently built variants. */
public fun main(args: Array<String>): Unit = runRegisterStudy(args)

/** The module build study supplies the same code to fresh stores and restored executions. */
public fun runRegisterStudy(
    args: Array<String>,
    managedAllocations: (suspend (suspend () -> Unit) -> Long)? = null,
    features: ModuleFeatures = ModuleFeatures(),
    install: ((Module, Store) -> Unit)? = null,
): Unit = runBlocking {
    val name = args[0]
    if (name == "loop-snapshot") return@runBlocking checkLoopSnapshot(args.getOrNull(1))
    val bytes = studyBytes(name)
    // Export the exact timed input for the standalone cached/uncached IR check.
    if (args[1] == "wasm") return@runBlocking println(bytes.toHexString())
    val warmups = args[1].toInt()
    val samples = args[2].toInt()
    val mode = args.getOrNull(4)
    if (name == "cli") require(warmups == 0 && samples == 0)
    val operations = when (mode) {
        "no-checkpoints" -> {
            require((name == "coremark" || name == "kotlin") && args.size == 5 && install == null)
            args[3].toInt().also { require(it > 0) }
        }
        "fixed", "loops", "profile" -> args[3].toInt().also { require(it > 0) }
        else -> 0
    }
    val interval = args[3].toLong().milliseconds
    val (module, decode) = measureTimedValue {
        Module.decode(bytes, features = features)
    }
    val checkpoint = if (mode == "park" || mode == "continue") {
        require(name == "kotlin")
        StoreConfig(
            canonicalizeNaNs = true, fuelEnabled = true, initialFuel = args[3].toLong(),
            fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
        )
    } else null
    val (guest, create) = measureTimedValue { StudyGuest(name, module, mode, install, checkpoint) }
    try {
        if (checkpoint != null) {
            val link = measureTime { guest.prepare() }
            println("LINK hash=${module.encodedSha256().toHexString()} setupNs=${(decode + create + link).inWholeNanoseconds}")
            guest.checkpoint(mode == "park", args.getOrNull(5))
            return@runBlocking
        }
        if (mode == "capture") {
            guest.prepare()
            guest.captureAtEntry(args.getOrNull(5))
            return@runBlocking
        }
        if (mode == "replay") {
            val image = PlatformBinary.read(args[5])
            val first = guest.replayAtEntry(image, "COLD")
            val fresh = StudyGuest(name, module, mode, install)
            try {
                check(first == fresh.replayAtEntry(image, "REUSED"))
            } finally {
                fresh.close()
            }
            return@runBlocking
        }
        if (mode == "resume") {
            val image = PlatformBinary.read(args[5])
            val first = guest.resume(image)
            if (args.getOrNull(6) == "phases") {
                val (fresh, newStore) = measureTimedValue { StudyGuest(name, module, mode, install) }
                try {
                    val second = fresh.resume(image)
                    check(first.result == second.result)
                    val value = when (val result = first.result) {
                        is Value.I32 -> result.v.toLong()
                        is Value.I64 -> result.v
                        else -> error("unexpected result")
                    }
                    println("RESTORE result=$value bytes=${image.size} entries=${first.entries} again=${second.entries} " +
                        "coldSetupNs=${(decode + create).inWholeNanoseconds} coldRestoreNs=${first.restoreNs} " +
                        "coldResumeNs=${first.resumeNs} reusedSetupNs=${newStore.inWholeNanoseconds} " +
                        "reusedRestoreNs=${second.restoreNs} reusedResumeNs=${second.resumeNs}")
                } finally {
                    fresh.close()
                }
            } else println("RESUMED bytes=${image.size} result=${first.result} entries=${first.entries}")
            return@runBlocking
        }
        var loopNs = 0L
        if (mode == "coverage") {
            guest.store.enableProfiling()
            guest.store.installVectorLoops({ spec ->
                val kernel = checkNotNull(kotlinVectorLoops.compile(spec))
                VectorLoopKernel { memory, start, end, poll ->
                    val before = TimeSource.Monotonic.markNow()
                    val next = kernel.run(memory, start, end, poll)
                    loopNs += before.elapsedNow().inWholeNanoseconds
                    next
                }
            })
        } else if (mode == "counts") guest.store.enableProfiling()
        val link = create + measureTimedValue { guest.prepare() }.duration
        val initial = if (mode == "coverage" || mode == "counts") guest.store.executionProfile() else null
        val start = if (mode == "breakdown") guest.counts() else null
        loopNs = 0
        val (expected, first) = measureTimedValue { guest.run() }
        guest.verifyOutput()
        val stats = guest.store.codeCacheStats()
        val heap = guest.store.gcHeapStats()
        println(
            "STUDY name=$name bytes=${bytes.size} hash=${module.encodedSha256().toHexString()} result=$expected " +
                "decodeNs=${decode.inWholeNanoseconds} linkNs=${link.inWholeNanoseconds} coldNs=${first.inWholeNanoseconds} " +
                "ir=${stats.irBytes} fusion=${stats.fusionBytes} plans=${stats.registerPrograms} " +
                "code=${stats.registerCodeBytes} sites=${stats.registerSiteBytes} scratch=${stats.registerScratchBytes} " +
                "fused=${stats.registerSuperinstructions} acc=${stats.registerAccumulatorTransfers} " +
                "entries=${guest.store.registerEntries} exits=${guest.store.registerExits} " +
                "compiledEntries=${guest.store.compiledStats()?.entries ?: 0} " +
                "live=${heap.liveBytes} allocated=${heap.allocatedBytes} " +
                "snapshot=${guest.snapshot.size} snapshotHex=${guest.snapshot.toHexString()}",
        )
        if (start != null) {
            guest.printCounts(start)
            return@runBlocking
        }
        if (mode == "lifetime") {
            var elapsed = decode + link + first
            var previous = 1
            for (calls in args[5].split(',').map(String::toInt)) {
                require(calls >= previous)
                if (calls > previous) elapsed += measureTime {
                    repeat(calls - previous) { check(guest.run() == expected) }
                }
                println("TOTAL calls=$calls elapsedNs=${elapsed.inWholeNanoseconds}")
                previous = calls
            }
            guest.verifyOutput()
            return@runBlocking
        }
        if (mode == "alloc") {
            require(name == "scalar" || name == "procedures")
            val measure = checkNotNull(managedAllocations)
            val calls = args[3].toInt().also { require(it > 0) }
            val widths = listOf(4, 64, 32768)
            val results = widths.associateWith { guest.run(it) }
            repeat(warmups) { for ((width, result) in results) check(guest.run(width) == result) }
            repeat(samples) { n ->
                val empty = measure {}
                for (width in if (n % 2 == 0) widths else widths.asReversed()) {
                    val result = results.getValue(width)
                    val allocated = measure { repeat(calls) { check(guest.run(width) == result) } }
                    println("ALLOC iterations=${width / 4} calls=$calls allocated=$allocated control=$empty")
                }
            }
            guest.verifyOutput()
            return@runBlocking
        }
        if (mode == "train") {
            println("PROFILE-BEGIN")
            print(guest.store.exportCompilationProfile(module))
            return@runBlocking
        }
        if (initial != null) {
            val profile = checkNotNull(guest.store.executionProfile())
            val entries = profile.functions - initial.functions
            val edges = profile.backedges - initial.backedges
            if (mode == "counts") {
                check(profile.registerEntries == 0L)
                println("COUNTS functions=$entries backedges=$edges")
                return@runBlocking
            }
            val coldLoopNs = loopNs
            val count = if (name == "cli") 0 else args[3].toInt()
            repeat(warmups * count) { check(guest.run() == expected) }
            val before = loopNs
            val warm = measureTime { repeat(count) { check(guest.run() == expected) } }
            val after = checkNotNull(guest.store.executionProfile())
            guest.verifyOutput()
            println(
                "COVERAGE functions=$entries backedges=$edges " +
                    "loops=${profile.loops - initial.loops} iterations=${profile.iterations - initial.iterations} " +
                    "kernelNs=$coldLoopNs totalNs=${first.inWholeNanoseconds} warmKernelNs=${loopNs - before} " +
                    "warmNs=${warm.inWholeNanoseconds} totalLoops=${after.loops - initial.loops} " +
                    "totalIterations=${after.iterations - initial.iterations} totalBackedges=${after.backedges - initial.backedges}",
            )
            return@runBlocking
        }
        repeat(warmups + samples) { index ->
            val start = TimeSource.Monotonic.markNow()
            var count = 0
            do {
                check(guest.run() == expected) { "unstable $name result" }
                count++
            } while (if (operations == 0) start.elapsedNow() < interval else count < operations)
            val elapsed = start.elapsedNow().inWholeNanoseconds
            if (index >= warmups) println("SAMPLE count=$count elapsedNs=$elapsed")
        }
        guest.verifyOutput()
        if (args.getOrNull(5) == "phases") guest.measurePhases(expected, operations)
        if (mode == "profile") {
            val profile = checkNotNull(guest.store.executionProfile())
            check(profile.functions > 0 && profile.loops == 0L)
            println("PROFILE functions=${profile.functions} backedges=${profile.backedges} exits=${profile.interpreterExits}")
        }
    } finally {
        guest.close()
    }
}

private const val ROUNDS = 2_048
// A changing address, two overlapping reads and an invariant product. Output never feeds the next call.
private const val SCALAR_LOOP = """
    (module (memory 1)
      (func (export "filter") (param i32 i32 i32) (result i32) (local i32)
        (loop
          local.get 0 i32.load
          local.get 0 i32.load16_u offset=1 i32.add
          local.get 2 i32.const 1234567 i32.mul i32.xor local.set 3
          local.get 0 local.get 3 i32.store offset=32768
          local.get 0 i32.const 4 i32.add local.tee 0 local.get 1 i32.lt_u br_if 0)
        local.get 3))
"""
// A separately checked counterfactual for each interprocedural pass and the table binding guard.
private const val PROCEDURE_LOOP = """
    (module
      (type (func (param i32) (result i32)))
      (memory 1)
      (table 1 funcref)
      (elem (i32.const 0) func 0)
      (global i32 (i32.const 5))
      (func (type 0)
        local.get 0 i32.load8_u local.get 0 i32.load16_u offset=1 i32.add)
      (func (param i32 i32) (result i32)
        local.get 0 local.get 1 i32.const 9 i32.mul i32.add)
      (func (export "filter") (param i32 i32 i32) (result i32)
        (loop
          local.get 0 i32.load
          local.get 0 i32.const 0 call_indirect (type 0) i32.xor
          global.get 0 i32.const 2 i32.add call 1 local.set 2
          local.get 0 local.get 2 i32.store offset=32768
          local.get 0 i32.const 4 i32.add local.tee 0 local.get 1 i32.lt_u br_if 0)
        local.get 2)
      (func (param i32) (result i32) local.get 0 call 0 i32.const 2 i32.mul)
      (func (param i32) (result i32) local.get 0 call 3 i32.const 77 i32.add))
"""

private const val BINDING_LOOP = """
    (module
      (import "env" "setting" (func (result i32)))
      (func (export "read") (param i32 i32) (result i32)
        (loop
          local.get 1 call 0 i32.xor local.get 0 i32.rotl local.set 1
          local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0)
        local.get 1))
"""

private const val SUSPENDING_LOOP = """
    (module (func (export "park") (param i32 i32) (result i32)
      (loop
        local.get 1 local.get 0 i32.add local.get 0 i32.rotl
        local.get 1 i32.xor i32.const 16777619 i32.mul local.set 1
        local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0)
      local.get 1))
"""

private const val SCALE = 4_294_967_297L
private const val COMPLETED = 833
private const val STATEFUL_LOOP = """
    (module
      (global (mut i64) (i64.const 0))
      (func (export "park") (param i32 i32) (result i64)
        local.get 1 i64.extend_i32_u global.set 0
        (loop
          global.get 0 local.get 0 i64.extend_i32_u i64.const $SCALE i64.mul i64.add global.set 0
          local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0)
        global.get 0))
"""

// Sum the first n terms of the descending sequence independently of the guest loop.
private fun expectedState(n: Int): Long = 42L + n.toLong() * (2 * ROUNDS - n + 1) / 2 * SCALE

/** Phase clocks are active only in a separate diagnostic process. */
private class PhaseTimes {
    private var start = TimeSource.Monotonic.markNow()
    var firstImport = 0L
    var park = 0L
    var restore = 0L
    var resume = 0L

    fun begin() { start = TimeSource.Monotonic.markNow() }
    fun elapsed(): Long = start.elapsedNow().inWholeNanoseconds
}

/** The same unchanged workload with caller-owned diagnostics and setup outside measurements. */
public suspend fun <T> withStudyGuest(
    name: String, module: Module, config: StoreConfig, install: ((Module, Store) -> Unit)? = null,
    observePlacement: ((List<Value>) -> Unit)? = null,
    block: suspend (Store, suspend () -> Long) -> T,
): T {
    val guest = StudyGuest(name, module, null, install, config, observePlacement)
    try {
        guest.prepare()
        return block(guest.store) { guest.run() }.also { guest.verifyOutput() }
    } finally {
        guest.close()
    }
}

private class StudyGuest(
    private val name: String,
    private val module: Module,
    private val mode: String?,
    private val install: ((Module, Store) -> Unit)?,
    custom: StoreConfig? = null,
    private val observePlacement: ((List<Value>) -> Unit)? = null,
) {
    private var phases: PhaseTimes? = null
    private val reference = mode == "reference" || mode == "counts"
    private val stateful = name == "state"
    private val stream = name == "audio" || name == "c-mixer" || name.endsWith("-simd")
    private var streamBase = 0L
    // Stop just before global.set, with the old value in the instance and the new one on the operand stack.
    private val initialFuel = if (stateful) 4L + COMPLETED * 12 + 6 else 10_003L
    private val refill = (if (stateful) 5L + 12L * ROUNDS else 2L + 15L * ROUNDS) - initialFuel
    private val config = custom ?: when {
        name == "suspend" || stateful -> StoreConfig(
            canonicalizeNaNs = true, fuelEnabled = true, initialFuel = initialFuel,
            fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            listener = if (reference) object : ExecutionListener {} else null,
        )
        mode == "no-checkpoints" -> StoreConfig(checkpointMode = CheckpointMode.CompiledOutEquivalent)
        mode == "capture" || mode == "replay" -> StoreConfig(canonicalizeNaNs = true)
        reference -> StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE, instructionCosts = InstructionCostTable { 1L })
        name == "fuel" || mode == "breakdown" -> StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE)
        else -> StoreConfig()
    }
    private fun newStore() = Store(config).also {
        when (mode) {
            "loops" -> it.installVectorLoops()
            "profile", "breakdown", "train" -> it.enableProfiling()
        }
        install?.invoke(module, it)
    }

    val store = newStore()
    private var restoredCounts: Counts? = null

    data class Counts(val fuel: Long, val compiled: Long, val kernels: Long, val entries: Long, val exits: Long)

    fun counts(source: Store = store): Counts {
        val profile = checkNotNull(source.executionProfile())
        val stats = source.compiledStats()
        return Counts(source.fuel, stats?.instructions ?: 0, profile.kernelInstructions,
            (stats?.entries ?: 0) + profile.loops, stats?.exits ?: 0)
    }

    fun printCounts(start: Counts) {
        val end = counts()
        val resumed = restoredCounts ?: Counts(0, 0, 0, 0, 0)
        val spent = if (snapshot.isEmpty()) start.fuel - end.fuel else initialFuel + 2 * refill
        val compiled = end.compiled - start.compiled + resumed.compiled
        val kernels = end.kernels - start.kernels + resumed.kernels
        check(compiled + kernels in 0..spent)
        println("BREAKDOWN source=$spent compiled=$compiled kernels=$kernels " +
            "entries=${end.entries - start.entries + resumed.entries} exits=${end.exits - start.exits + resumed.exits}")
    }
    private lateinit var guest: Instance
    private var plugin: PluginBatch? = null
    private var expectedLabels: ByteArray? = null
    private var wasi: WasiPreview1? = null
    private val output = BufferWasiOutput()
    private val errors = BufferWasiOutput()
    private var placed = 0
    private var geometry = 0
    var snapshot = ByteArray(0)
        private set

    suspend fun prepare() {
        guest = when (name) {
            "coremark", "fuel" -> module.instantiateCoreMark(store, "run")
            "binding" -> Instance.instantiate(store, module, ResolvedImports(
                functions = listOf(HostImport.constantI32(0x5badbeef)),
            ))
            "plugin" -> {
                plugin = PluginBatch(PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_PLUGIN_GRAPH"))))
                expectedLabels = PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_PLUGIN_LABELS")))
                linkKotlin()
            }
            "kotlin", "kotlin-echo", "cli", "compile", "layout", "scroll" -> linkKotlin()
            else -> Instance.instantiate(store, module)
        }
        if (name == "kotlin-echo") {
            check(guest.invoke("__kwasm_bindgen_install_test_routes_v1").isEmpty())
            val host = guest.asBindgenHostInvoker()
            val inputs = listOf("", "alpha", "Привет, κόσμε 👋", "東京".repeat(128)).map {
                WasmAbiCodec.encode(WasmAbiValue.Utf8(it))
            }
            echo = {
                var hash = 0L
                for (bytes in inputs) {
                    val result = host.invokeSuspend("test:wasm-compiler", "echo", bytes)
                    check(bytes.contentEquals(result))
                    hash = hash * 31 + result.contentHashCode()
                }
                hash
            }
        }
        if (name == "scalar" || name == "procedures") for (i in 0 until 32768 step 4) guest.memories[0].storeI32(i.toLong(), sample(i, 0))
        if (stream) {
            val memory = guest.memories.single()
            if (name == "c-mixer") streamBase = (guest.invoke("buffer").single() as Value.I32).v.toUInt().toLong()
            for (p in 0 until AUDIO_BYTES step 4) {
                memory.storeI32(streamBase + p, sample(p, 0))
                memory.storeI32(streamBase + p + AUDIO_BYTES, sample(p, 1))
            }
        }
    }

    suspend fun measurePhases(expected: Long, count: Int) {
        if (name == "compile" || name == "kotlin" || name == "plugin" || name == "scalar" || name == "procedures") {
            // Same decoded module and warm host, fresh code cache and guest state.
            val (fresh, create) = measureTimedValue { StudyGuest(name, module, mode, install) }
            try {
                val link = create + measureTime { fresh.prepare() }
                val first = measureTime { check(fresh.run() == expected) }
                val next = measureTime { check(fresh.run() == expected) }
                println("PHASES linkNs=${link.inWholeNanoseconds} firstNs=${first.inWholeNanoseconds} " +
                    "nextNs=${next.inWholeNanoseconds}")
            } finally {
                fresh.close()
            }
        } else {
            val times = PhaseTimes()
            phases = times
            repeat(count) { check(run() == expected) }
            println("PHASES firstImportNs=${times.firstImport} parkNs=${times.park} " +
                "restoreNs=${times.restore} resumeNs=${times.resume}")
        }
    }

    /** Check every output sample outside the timed interval. */
    fun verifyOutput() {
        if (name == "cli") check(output.text() == "sum = 42\n" && errors.text().isEmpty())
        if (name == "scalar" || name == "procedures") for (i in 0 until 32768 step 4) {
            val value = sample(i, 0)
            val half = (value ushr 8) and 65535
            val expected = if (name == "scalar") (value + half) xor (1234567 * 67)
            else (value xor ((value and 255) + half)) + 63
            check(guest.memories[0].loadI32(32768L + i) == expected)
        }
        if (!stream) return
        val memory = guest.memories.single()
        val operation = when (name) {
            "audio", "audio-simd", "c-mixer" -> "add"
            else -> name.substringBefore('-')
        }
        for (p in 0 until AUDIO_BYTES step 4) {
            val expected = audioResult(p, operation)
            check(memory.loadI32(streamBase + 2L * AUDIO_BYTES + p) == expected) { "$name at byte $p" }
        }
    }

    private suspend fun linkKotlin(): Instance {
        val host = WasiPreview1(WasiConfig(
            arguments = if (name == "cli") listOf("command.wasm", "13", "29") else listOf("guest.wasm"),
            standardOutput = output, standardError = errors,
            clock = FixedWasiClock(), random = KotlinWasiRandom(Random(0)),
        ))
        wasi = host
        if (name == "cli") return host.instantiate(store, module).also { it.runStart() }
        val linker = Linker()
        for (binding in module.imports.distinctBy { it.module to it.field }) {
            if (binding.module == WASI_SNAPSHOT_PREVIEW1) {
                linker.define(binding.module, binding.field, ExternalValue.Function(host.hostImport(binding.field)))
            }
        }
        if (name == "plugin") checkNotNull(plugin).define(linker)
        else if (name == "kotlin" || name == "kotlin-echo") KwasmBindgenHostImportRegistry(emptyList()).define(linker)
        else {
            val place = HostFunction { arguments ->
                if (placed == 0) phases?.let { it.firstImport += it.elapsed() }
                placed++
                for (value in arguments) geometry = 31 * geometry + (value as Value.I32).v
                emptyList()
            }
            val callback = if (observePlacement == null) place else HostFunction { arguments ->
                observePlacement.invoke(arguments)
                place.call(arguments)
            }
            linker.defineFunction("ui", "place", FuncType(List(5) { ValType.I32 }, emptyList()), callback)
        }
        val instance = linker.instantiate(module, store)
        host.attach(instance)
        instance.runStart()
        return instance
    }

    private lateinit var echo: suspend () -> Long

    suspend fun run(width: Int = 32768): Long = when (name) {
        "kotlin-echo" -> echo()
        "coremark", "fuel" -> {
            val result = guest.invoke("run").single() as Value.F32
            CoreMarkFixture.requireValidScore(result.v).toRawBits().toLong()
        }
        "audio", "c-mixer", "audio-simd", "sub-simd", "mul-simd", "copy-simd", "fill-simd" ->
            (guest.invoke("mix").single() as Value.I32).v.toLong()
        "binding" -> (guest.invoke("read", listOf(Value.I32(8192), Value.I32(7))).single() as Value.I32).v.toLong()
        "scalar", "procedures" -> (guest.invoke("filter", listOf(Value.I32(0), Value.I32(width), Value.I32(67))).single() as Value.I32).v.toLong()
        "fib" -> BenchmarkFixtures.invokeI32(guest, "fib", 30).also { check(it == 832_040) }.toLong()
        "cli" -> {
            try {
                guest.invoke("_start")
            } catch (exit: WasiProcessExit) {
                check(exit.exitCode == 0u)
            }
            42L
        }
        "mixed" -> {
            val rounds = TypedNumericStackBenchmark.ROUNDS
            val result = guest.invoke("mixed_numeric", listOf(Value.I32(rounds))).single() as Value.I64
            check(result.v == TypedNumericStackBenchmark.EXPECTED_CHECKSUM)
            result.v
        }
        "kotlin" -> {
            output.clear()
            errors.clear()
            check(guest.invoke("startUnitTests").isEmpty())
            val text = output.text() + errors.text()
            check("KotlinWasmCompatibilityCorpusTest" in text && "KWASM_KOTLIN_WASM_WASI_HELLO" in text &&
                "testFinished" in text && "testFailed" !in text) { "Kotlin/WASI guest did not pass its suite" }
            text.hashCode().toLong()
        }
        "plugin" -> {
            val labels = checkNotNull(plugin).run(guest)
            check(labels.contentEquals(expectedLabels)) { "unexpected component labels" }
            labels.contentHashCode().toLong()
        }
        "compile" -> {
            val seed = if (mode == "train") 314159 else 8675309
            (guest.invoke("compile", listOf(Value.I32(seed))).single() as Value.I32).v.toLong()
        }
        "layout", "scroll" -> {
            placed = 0
            geometry = 0
            val training = mode == "train"
            val fraction = if (name != "scroll") 0 else if (training) 112 else 192
            phases?.begin()
            val result = guest.invoke("layout", listOf(
                Value.I32(if (training) 1184 else 1200), Value.I32(if (training) 97 else 187), Value.I32(fraction),
            )).single()
            check(result == Value.I32(119) && placed == 119)
            geometry.toLong()
        }
        else -> roundTrip()
    }

    data class ResumeSample(val result: Value, val entries: Long, val restoreNs: Long, val resumeNs: Long)

    /** Pause a real Kotlin/WASI invocation. Output already emitted belongs to the host. */
    suspend fun checkpoint(produce: Boolean, path: String?) = coroutineScope {
        val refill = 16_000_000L
        val hooks = Streams(checkNotNull(wasi).config)
        val before = store.compiledStats()?.entries ?: 0L
        val reference = path?.let(PlatformBinary::read)
        if (produce) {
            val start = TimeSource.Monotonic.markNow()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { run() }
            check(!pending.isCompleted) { "fuel cut did not suspend this invocation" }
            store.awaitSnapshotCapturable()
            val pause = start.elapsedNow()
            check(store.status.value == StoreStatus.WaitingForFuel && store.fuel == 0L)
            val hits = (store.compiledStats()?.entries ?: 0L) - before
            val (image, capture) = measureTimedValue { KwasmSnapshot.capture(guest, hooks) }
            val prefix = output.bytes()
            val messages = errors.bytes()
            val (checksum, resume) = measureTimedValue {
                store.addFuel(refill)
                pending.await()
            }
            println("PARK pauseNs=${pause.inWholeNanoseconds} captureNs=${capture.inWholeNanoseconds} " +
                "sameStoreNs=${resume.inWholeNanoseconds} bytes=${image.size} entries=$hits result=$checksum fuel=${store.fuel}")
            println("PREFIX ${prefix.toHexString()}.${messages.toHexString()}")
            fun suffix(stream: BufferWasiOutput, sent: ByteArray): String {
                val all = stream.bytes()
                check(all.copyOfRange(0, sent.size).contentEquals(sent))
                return all.toHexString(sent.size, all.size)
            }
            println("SUFFIX ${suffix(output, prefix)}.${suffix(errors, messages)}")
            if (reference != null) {
                check(image.contentEquals(reference)) { "different Kotlin/WASI fuel image" }
            } else {
                for (p in image.indices step 8192) println(image.toHexString(p, minOf(p + 8192, image.size)))
            }
        } else {
            output.clear()
            errors.clear()
            val restore = measureTime { KwasmSnapshot.restore(checkNotNull(reference), guest, hooks) }
            check(store.fuel == 0L)
            val resume = measureTime {
                store.addFuel(refill)
                check(guest.resume().isEmpty())
            }
            val hits = (store.compiledStats()?.entries ?: 0L) - before
            println("CONTINUE restoreNs=${restore.inWholeNanoseconds} resumeNs=${resume.inWholeNanoseconds} " +
                "entries=$hits fuel=${store.fuel}")
            println("SUFFIX ${output.bytes().toHexString()}.${errors.bytes().toHexString()}")
        }
    }

    /** Pause after export argument transfer, before the first guest instruction or import effect. */
    suspend fun captureAtEntry(compareWith: String?) = coroutineScope {
        require(name != "suspend" && !stateful)
        val pause = store.requestPause()
        val execution = async(start = CoroutineStart.UNDISPATCHED) { run() }
        val image = try {
            check(!execution.isCompleted)
            pause.awaitPaused()
            KwasmSnapshot.capture(guest, wasi?.config?.let(::Streams))
        } finally {
            pause.resume()
        }
        val expected = execution.await()
        verifyOutput()
        println("IMAGE sha256=${module.encodedSha256().toHexString()} result=$expected bytes=${image.size}")
        if (compareWith != null) {
            check(image.contentEquals(PlatformBinary.read(compareWith))) { "different $name entry image" }
        } else {
            for (p in image.indices step 8192) println(image.toHexString(p, minOf(p + 8192, image.size)))
        }
    }

    /** Restore into a newly linked instance so WASI descriptors and UI bindings are attached. */
    suspend fun replayAtEntry(image: ByteArray, tag: String): Long {
        prepare()
        val before = store.compiledStats()?.entries ?: 0
        val hooks = wasi?.config?.let(::Streams)
        val restore = measureTime { KwasmSnapshot.restore(image, guest, hooks) }
        val (values, resume) = measureTimedValue {
            try {
                guest.resume()
            } catch (exit: WasiProcessExit) {
                if (name != "cli" || exit.exitCode != 0u) throw exit
                emptyList()
            }
        }
        val result = when (name) {
            "cli" -> 42L.also { check(values.isEmpty()) }
            "kotlin" -> {
                check(values.isEmpty())
                (output.text() + errors.text()).hashCode().toLong()
            }
            "layout", "scroll" -> {
                check(placed == 119 && values.single() == Value.I32(placed))
                geometry.toLong()
            }
            "coremark" -> CoreMarkFixture.requireValidScore((values.single() as Value.F32).v).toRawBits().toLong()
            else -> (values.single() as Value.I32).v.toLong()
        }
        verifyOutput()
        val entries = (store.compiledStats()?.entries ?: 0) - before
        println("$tag restoreNs=${restore.inWholeNanoseconds} resumeNs=${resume.inWholeNanoseconds} " +
            "entries=$entries result=$result")
        return result
    }

    suspend fun resume(image: ByteArray): ResumeSample {
        require(name == "suspend" || stateful)
        val (restored, restore) = measureTimedValue { KwasmSnapshot.restore(image, module, store) }
        if (stateful) check(restored.state() == expectedState(COMPLETED))
        // A host pause at the paid label retains the rest of the slice. Fuel exhaustion does not.
        if (store.fuel == 0L) store.addFuel(refill)
        val (result, resume) = measureTimedValue { restored.resume().single() }
        check(store.fuel == 0L)
        if (stateful) check(restored.state() == expectedState(ROUNDS) && result == Value.I64(restored.state()))
        return ResumeSample(result, store.compiledStats()?.entries ?: 0, restore.inWholeNanoseconds, resume.inWholeNanoseconds)
    }

    /** Resume both copies with exactly the remaining fuel. Keep the original store warm. */
    private suspend fun roundTrip(): Long = coroutineScope {
        phases?.begin()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            guest.invoke("park", listOf(Value.I32(ROUNDS), Value.I32(42)))
        }
        store.awaitSnapshotCapturable()
        phases?.let { it.park += it.elapsed() }
        check(store.status.value == StoreStatus.WaitingForFuel && store.fuel == 0L)
        if (stateful) check(guest.state() == expectedState(COMPLETED))
        val bytes = KwasmSnapshot.capture(guest)
        if (snapshot.isEmpty()) snapshot = bytes
        val target = newStore()
        try {
            phases?.begin()
            val restored = KwasmSnapshot.restore(bytes, module, target)
            phases?.let { it.restore += it.elapsed() }
            if (stateful) check(restored.state() == expectedState(COMPLETED))
            target.addFuel(refill)
            phases?.begin()
            val result = restored.resume()
            phases?.let { it.resume += it.elapsed() }
            store.addFuel(refill)
            check(pending.await() == result && target.fuel == 0L && store.fuel == 0L)
            if (mode == "breakdown") restoredCounts = counts(target)
            store.addFuel(initialFuel)
            if (stateful) {
                val value = (result.single() as Value.I64).v
                check(value == expectedState(ROUNDS) && restored.state() == value && guest.state() == value)
                value
            } else (result.single() as Value.I32).v.toLong()
        } finally {
            target.cancel()
        }
    }

    private fun Instance.state(): Long = (globals.single().value as Value.I64).v

    suspend fun close() {
        store.cancel()
        wasi?.close()
    }
}
