package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.asI32
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlinx.benchmark.Benchmark
import kotlinx.benchmark.Scope
import kotlinx.benchmark.Setup
import kotlinx.benchmark.State
import kotlinx.benchmark.TearDown
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** All loops run in the guest. Module decoding and creation of the parked source are untimed. */
@State(Scope.Benchmark)
public open class WasmGcBenchmark {
    private lateinit var guest: Instance
    private lateinit var parked: Instance
    private lateinit var invocation: Job
    private lateinit var imports: ResolvedImports
    private lateinit var encoded: ByteArray
    private val config = StoreConfig(canonicalizeNaNs = true)

    @Setup
    public fun prepare(): Unit = runBlocking {
        guest = BenchmarkFixtures.instance(WatComposer.compose(GUEST))
        val module = Module.decode(WatComposer.compose(SNAPSHOT_GUEST))
        val type = module.functionType(0)
        imports = ResolvedImports(functions = listOf(HostImport(type) { emptyList() }))
        parked = Instance(
            Store(config), module,
            ResolvedImports(functions = listOf(HostImport(type) { awaitCancellation() })),
        )
        invocation = parked.store.scope.launch { parked.invoke("save") }
        parked.store.awaitSnapshotCapturable()
        encoded = KwasmSnapshot.capture(parked)
        check(resume(encoded) == 65_535)
    }

    private fun call(name: String): Int = runBlocking { BenchmarkFixtures.invokeI32(guest, name) }

    @Benchmark public open fun arrayNewI32(): Int = call("new")
    @Benchmark public open fun arrayNewI8(): Int = call("bytes")
    @Benchmark public open fun arrayReadI32(): Int = call("read")
    @Benchmark public open fun arrayWriteI32(): Int = call("write")
    @Benchmark public open fun arrayCopyI32(): Int = call("copy")
    @Benchmark public open fun structNewMixed(): Int = call("struct")
    @Benchmark public open fun snapshotCapture(): Int = KwasmSnapshot.capture(parked).size
    @Benchmark public open fun snapshotRestore(): Int = runBlocking { resume(encoded) }
    @Benchmark public open fun snapshotRoundTrip(): Int = runBlocking { resume(KwasmSnapshot.capture(parked)) }

    private suspend fun resume(bytes: ByteArray): Int {
        val store = Store(config)
        return try {
            val restored = KwasmSnapshot.restore(bytes, parked.module, store, imports)
            restored.resume().single().asI32()
        } finally {
            store.cancel()
        }
    }

    @TearDown
    public fun cleanup(): Unit = runBlocking {
        invocation.cancelAndJoin()
        parked.store.cancel()
        guest.store.cancel()
    }

    private companion object {
        // The mixed shape follows the common five-reference, two-i32 Kotlin/Wasm fixture.
        const val GUEST = """
            (module
              (type (array (mut i32)))
              (type (array (mut i8)))
              (type (struct (field anyref) (field anyref) (field anyref)
                            (field i32) (field anyref) (field i32) (field anyref)))
              (global (ref 0) (array.new 0 (i32.const 7) (i32.const 65536)))
              (global (ref 0) (array.new_default 0 (i32.const 65536)))
              (func (export "new") (result i32)
                (array.len (array.new_default 0 (i32.const 65536))))
              (func (export "bytes") (result i32)
                (array.len (array.new_default 1 (i32.const 65536))))
              (func (export "read") (result i32) (local i32 i32)
                (loop
                  (local.set 1 (i32.add (local.get 1) (array.get 0 (global.get 0) (local.get 0))))
                  (local.set 0 (i32.add (local.get 0) (i32.const 1)))
                  (br_if 0 (i32.lt_u (local.get 0) (i32.const 4096))))
                (local.get 1))
              (func (export "write") (result i32) (local i32)
                (loop
                  (array.set 0 (global.get 1) (local.get 0) (local.get 0))
                  (local.set 0 (i32.add (local.get 0) (i32.const 1)))
                  (br_if 0 (i32.lt_u (local.get 0) (i32.const 4096))))
                (array.get 0 (global.get 1) (i32.const 4095)))
              (func (export "copy") (result i32)
                (array.copy 0 0 (global.get 1) (i32.const 0) (global.get 0) (i32.const 0) (i32.const 65536))
                (array.get 0 (global.get 1) (i32.const 65535)))
              (func (export "struct") (result i32) (local i32) (local (ref null 2))
                (loop
                  (local.set 1 (struct.new 2 (global.get 0) (ref.null any) (global.get 1)
                                (local.get 0) (ref.null any) (local.get 0) (ref.null any)))
                  (local.set 0 (i32.add (local.get 0) (i32.const 1)))
                  (br_if 0 (i32.lt_u (local.get 0) (i32.const 1024))))
                (struct.get 2 3 (local.get 1))))
        """
        const val SNAPSHOT_GUEST = """
            (module
              (type (array (mut i32)))
              (import "benchmark" "park" (func))
              (global (ref 0) (array.new_default 0 (i32.const 65536)))
              (func (export "save") (result i32) (local i32)
                (loop
                  (array.set 0 (global.get 0) (local.get 0) (local.get 0))
                  (local.set 0 (i32.add (local.get 0) (i32.const 1)))
                  (br_if 0 (i32.lt_u (local.get 0) (i32.const 65536))))
                (call 0)
                (array.get 0 (global.get 0) (i32.const 65535))))
        """
    }
}
