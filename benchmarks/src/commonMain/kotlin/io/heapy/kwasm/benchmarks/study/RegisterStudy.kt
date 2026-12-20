package io.heapy.kwasm.benchmarks.study

import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.ExternalValue
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.Linker
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.benchmarks.CoreMarkFixture
import io.heapy.kwasm.benchmarks.PlatformBinary
import io.heapy.kwasm.benchmarks.TypedNumericStackBenchmark
import io.heapy.kwasm.benchmarks.instantiateCoreMark
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.bindgen.runtime.KwasmBindgenHostImportRegistry
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wasi.BufferWasiOutput
import io.heapy.kwasm.wasi.FixedWasiClock
import io.heapy.kwasm.wasi.KotlinWasiRandom
import io.heapy.kwasm.wasi.WASI_SNAPSHOT_PREVIEW1
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.WasiPreview1
import io.heapy.kwasm.wat.WatComposer
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking

/** One guest and one store per process. The driver interleaves independently built variants. */
public fun main(args: Array<String>): Unit = runBlocking {
    val name = args[0]
    val warmups = args[1].toInt()
    val samples = args[2].toInt()
    val mode = args.getOrNull(4)
    val reference = mode == "reference"
    val operations = if (mode == "fixed") args[3].toInt().also { require(it > 0) } else 0
    val interval = args[3].toLong().milliseconds
    val bytes = when (name) {
        "coremark", "fuel" -> PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_COREMARK_WASM")))
        "kotlin" -> PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_KOTLIN_GUEST")))
        "compile", "layout", "scroll" -> PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_STUDY_GUEST")))
        "audio", "audio-simd" -> WatComposer.compose(audioModule(name == "audio-simd"))
        "mixed" -> WatComposer.compose(TypedNumericStackBenchmark.MIXED_NUMERIC_WAT)
        "suspend" -> WatComposer.compose(SUSPENDING_LOOP)
        "state" -> WatComposer.compose(STATEFUL_LOOP)
        else -> error("unknown register workload $name")
    }
    val (module, decode) = measureTimedValue {
        Module.decode(bytes)
    }
    val (guest, create) = measureTimedValue { StudyGuest(name, module, reference) }
    try {
        val link = create + measureTimedValue { guest.prepare() }.duration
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
                "live=${heap.liveBytes} allocated=${heap.allocatedBytes} " +
                "snapshot=${guest.snapshot.size} snapshotHex=${guest.snapshot.toHexString()}",
        )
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
    } finally {
        guest.close()
    }
}

private const val ROUNDS = 2_048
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

private class StudyGuest(private val name: String, private val module: Module, reference: Boolean) {
    private val stateful = name == "state"
    // Stop just before global.set, with the old value in the instance and the new one on the operand stack.
    private val initialFuel = if (stateful) 4L + COMPLETED * 12 + 6 else 10_003L
    private val refill = (if (stateful) 5L + 12L * ROUNDS else 2L + 15L * ROUNDS) - initialFuel
    private val config = when {
        name == "suspend" || stateful -> StoreConfig(
            canonicalizeNaNs = true, fuelEnabled = true, initialFuel = initialFuel,
            fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            listener = if (reference) object : ExecutionListener {} else null,
        )
        reference -> StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE, instructionCosts = InstructionCostTable { 1L })
        name == "fuel" -> StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE)
        else -> StoreConfig()
    }
    val store = Store(config)
    private lateinit var guest: Instance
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
            "kotlin", "compile", "layout", "scroll" -> linkKotlin()
            else -> Instance.instantiate(store, module)
        }
        if (name == "audio" || name == "audio-simd") {
            val memory = guest.memories.single()
            for (p in 0 until AUDIO_BYTES step 4) {
                memory.storeI32(p.toLong(), sample(p, 0))
                memory.storeI32(p.toLong() + AUDIO_BYTES, sample(p, 1))
            }
        }
    }

    /** Check every output sample outside the timed interval. */
    fun verifyOutput() {
        if (name != "audio" && name != "audio-simd") return
        val memory = guest.memories.single()
        for (p in 0 until AUDIO_BYTES step 4) {
            check(memory.loadI32(2L * AUDIO_BYTES + p) == sample(p, 0) + sample(p, 1)) { "mix at byte $p" }
        }
    }

    private suspend fun linkKotlin(): Instance {
        val host = WasiPreview1(WasiConfig(
            arguments = listOf("guest.wasm"), standardOutput = output, standardError = errors,
            clock = FixedWasiClock(), random = KotlinWasiRandom(Random(0)),
        ))
        wasi = host
        val linker = Linker()
        for (binding in module.imports.distinctBy { it.module to it.field }) {
            if (binding.module == WASI_SNAPSHOT_PREVIEW1) {
                linker.define(binding.module, binding.field, ExternalValue.Function(host.hostImport(binding.field)))
            }
        }
        if (name == "kotlin") KwasmBindgenHostImportRegistry(emptyList()).define(linker)
        else linker.defineFunction("ui", "place", FuncType(List(5) { ValType.I32 }, emptyList())) { arguments ->
            placed++
            for (value in arguments) geometry = 31 * geometry + (value as Value.I32).v
            emptyList()
        }
        val instance = linker.instantiate(module, store)
        host.attach(instance)
        instance.runStart()
        return instance
    }

    suspend fun run(): Long = when (name) {
        "coremark", "fuel" -> {
            val result = guest.invoke("run").single() as Value.F32
            CoreMarkFixture.requireValidScore(result.v).toRawBits().toLong()
        }
        "audio", "audio-simd" -> (guest.invoke("mix").single() as Value.I32).v.toLong()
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
        "compile" -> (guest.invoke("compile", listOf(Value.I32(8675309))).single() as Value.I32).v.toLong()
        "layout", "scroll" -> {
            placed = 0
            geometry = 0
            val fraction = if (name == "scroll") 192 else 0
            val result = guest.invoke("layout", listOf(Value.I32(1200), Value.I32(187), Value.I32(fraction))).single()
            check(result == Value.I32(119) && placed == 119)
            geometry.toLong()
        }
        else -> roundTrip()
    }

    /** Resume both copies with exactly the remaining fuel. Keep the original store warm. */
    private suspend fun roundTrip(): Long = coroutineScope {
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            guest.invoke("park", listOf(Value.I32(ROUNDS), Value.I32(42)))
        }
        store.awaitSnapshotCapturable()
        check(store.status.value == StoreStatus.WaitingForFuel && store.fuel == 0L)
        if (stateful) check(guest.state() == expectedState(COMPLETED))
        val bytes = KwasmSnapshot.capture(guest)
        if (snapshot.isEmpty()) snapshot = bytes
        val target = Store(config)
        try {
            val restored = KwasmSnapshot.restore(bytes, module, target)
            if (stateful) check(restored.state() == expectedState(COMPLETED))
            target.addFuel(refill)
            val result = restored.resume()
            store.addFuel(refill)
            check(pending.await() == result && target.fuel == 0L && store.fuel == 0L)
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

// Two 4,096-frame stereo streams. Halve the amplitude so addition cannot clip.
private const val AUDIO_BYTES = 32_768
private fun sample(position: Int, stream: Int): Int =
    ((position * 1_103_515_245 + 12_345 + 97 * stream).rotateLeft(5 + stream)) shr 1

private fun audioModule(vector: Boolean): String {
    val type = if (vector) "v128" else "i32"
    val add = if (vector) "i32x4.add" else "i32.add"
    val step = if (vector) 16 else 4
    return """
        (module (memory 2)
          (func (export "mix") (result i32) (local i32)
            (loop
              local.get 0
              local.get 0 $type.load
              local.get 0 $type.load offset=$AUDIO_BYTES
              $add
              $type.store offset=${2 * AUDIO_BYTES}
              local.get 0 i32.const $step i32.add local.tee 0
              i32.const $AUDIO_BYTES i32.lt_u br_if 0)
            i32.const ${3 * AUDIO_BYTES - 4} i32.load))
    """
}
