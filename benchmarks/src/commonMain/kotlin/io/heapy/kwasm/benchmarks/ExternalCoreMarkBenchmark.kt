package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.Instance
import io.heapy.kwasm.Linker
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import kotlinx.benchmark.Benchmark
import kotlinx.benchmark.Scope
import kotlinx.benchmark.Setup
import kotlinx.benchmark.State
import kotlinx.benchmark.TearDown
import kotlinx.coroutines.runBlocking

/**
 * Opt-in seam for the checksum-pinned CoreMark Wasm asset recorded in
 * `benchmarks/upstreams.lock.json`.
 *
 * This benchmark is excluded from the default profile because kwasm does not
 * vendor a third-party binary. The harness disables the fixture's adaptive
 * calibration and runs the same fixed work as the paired Chasm row.
 */
@State(Scope.Benchmark)
public open class ExternalCoreMarkBenchmark {
    private lateinit var instance: Instance
    private lateinit var metered: Instance
    private lateinit var exportName: String

    @Setup
    public fun prepare() {
        val path = checkNotNull(PlatformBinary.environment("KWASM_COREMARK_WASM")) {
            "KWASM_COREMARK_WASM must name the checksum-pinned CoreMark .wasm asset"
        }
        exportName = PlatformBinary.environment("KWASM_COREMARK_EXPORT") ?: "run"
        val module = Module.decode(PlatformBinary.read(path))
        instance = module.instantiateCoreMark(Store(), exportName)
        val config = StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE)
        metered = module.instantiateCoreMark(Store(config), exportName)
    }

    @TearDown
    public fun cleanup() {
        instance.store.cancel()
        metered.store.cancel()
    }

    @Benchmark
    public open fun coreMarkWasm(): Float = runGuest(instance)

    @Benchmark
    public open fun coreMarkUnitFuel(): Float = runGuest(metered)

    private fun runGuest(instance: Instance): Float = runBlocking {
        val result = instance.invoke(exportName).single() as Value.F32
        CoreMarkFixture.requireValidScore(result.v)
    }
}

/** Set up the same workload for differential execution and timed runs. */
internal fun Module.instantiateCoreMark(store: Store, exportName: String): Instance {
    val clock = CoreMarkFixture.Clock()
    val instance = when {
        imports.isEmpty() -> Instance.instantiate(store, this)
        imports.size == 1 &&
            imports.single().module == "env" &&
            imports.single().field == "clock_ms" ->
            Linker()
                .defineFunction(
                    module = "env",
                    name = "clock_ms",
                    type = FuncType(emptyList(), listOf(ValType.I64)),
                ) {
                    listOf(Value.I64(clock.readMilliseconds()))
                }
                .instantiate(this, store)
        else -> error(
            "the reviewed CoreMark module may import only env.clock_ms; " +
                "found ${imports.map { "${it.module}.${it.field}" }}",
        )
    }
    check(instance.exportedFunction(exportName) != null) {
        "CoreMark module has no function export '$exportName'"
    }
    val memory = checkNotNull(instance.exportedMemory("memory")) {
        "CoreMark module has no memory export 'memory'"
    }
    CoreMarkFixture.configureIterations(
        readInt = { memory.loadI32(it.toLong()) },
        writeInt = { address, value -> memory.storeI32(address.toLong(), value) },
    )
    return instance
}
