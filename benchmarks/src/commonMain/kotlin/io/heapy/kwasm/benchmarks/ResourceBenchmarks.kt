package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.asI32
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlinx.benchmark.Benchmark
import kotlinx.benchmark.Scope
import kotlinx.benchmark.Setup
import kotlinx.benchmark.State
import kotlinx.benchmark.TearDown
import kotlinx.coroutines.runBlocking

@State(Scope.Benchmark)
public open class LinearMemoryBenchmark {
    private val type = MemoryType(Limits(0u, 32u))
    private lateinit var guest: Instance

    @Setup
    public fun setup() {
        guest = BenchmarkFixtures.instance(WatComposer.compose("""
            (module
              (memory 17)
              (data (i32.const 0) "x")
              (func (export "move") (result i32)
                i32.const 1 i32.const 0 i32.const 1048576 memory.copy
                i32.const 1 i32.load8_u))
        """.trimIndent()))
        check(moveOverlappingMiB() == 'x'.code)
        check(growOnce() == 32 * MemoryType.DEFAULT_PAGE_SIZE && growOnePageAtATime() == growOnce())
    }

    @Benchmark public open fun moveOverlappingMiB(): Int =
        runBlocking { BenchmarkFixtures.invokeI32(guest, "move") }

    @Benchmark public open fun growOnce(): Int = grow(32)

    @Benchmark public open fun growOnePageAtATime(): Int = grow(1)

    private fun grow(delta: Int): Int {
        val memory = MemoryInstance(type)
        repeat(32 / delta) { i ->
            check(memory.grow(delta.toLong()) == i.toLong() * delta)
            memory.storeByte(memory.byteSize - 1, i)
        }
        return memory.byteSize.toInt()
    }

    @TearDown public fun cleanup() { guest.store.cancel() }
}

/** Hold the live graph constant while varying the number of immediate numeric imports. */
@State(Scope.Benchmark)
public open class HeapBoundaryBenchmark {
    private lateinit var empty: Instance
    private lateinit var limited: Instance
    private lateinit var unlimited: Instance

    @Setup
    public fun setup(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (type (struct (field anyref)))
              (import "host" "next" (func (param i32) (result i32)))
              (global (mut anyref) (ref.null any))
              (func (export "build") (param i32)
                (loop
                  (global.set 0 (struct.new 0 (global.get 0)))
                  (br_if 0 (local.tee 0 (i32.sub (local.get 0) (i32.const 1))))))
              (func (export "run") (param i32) (result i32) (local i32)
                (loop
                  (local.set 1 (call 0 (local.get 1)))
                  (br_if 0 (i32.lt_u (local.get 1) (local.get 0))))
                (local.get 1)))
        """.trimIndent()))
        val imports = ResolvedImports(functions = listOf(HostImport(module.functionType(0)) { args ->
            listOf(Value.I32(args.single().asI32() + 1))
        }))
        suspend fun create(size: Int, limit: Long): Instance {
            val store = Store(StoreConfig(limits = ExecutionLimits(maxGcHeapBytes = limit)))
            val guest = Instance(store, module, imports)
            if (size > 0) guest.invoke("build", listOf(Value.I32(size)))
            check(store.gcHeapStats().structs == size)
            check(BenchmarkFixtures.invokeI32(guest, "run", 32) == 32)
            return guest
        }
        empty = create(0, 256 * 1024L)
        limited = create(4096, 256 * 1024L)
        unlimited = create(4096, Long.MAX_VALUE)
    }

    private fun invoke(guest: Instance, calls: Int): Int =
        runBlocking { BenchmarkFixtures.invokeI32(guest, "run", calls) }

    @Benchmark public open fun emptyLimited32(): Int = invoke(empty, 32)
    @Benchmark public open fun graphUnlimited1(): Int = invoke(unlimited, 1)
    @Benchmark public open fun graphUnlimited32(): Int = invoke(unlimited, 32)
    @Benchmark public open fun graphLimited1(): Int = invoke(limited, 1)
    @Benchmark public open fun graphLimited32(): Int = invoke(limited, 32)

    @TearDown
    public fun cleanup() {
        empty.store.cancel()
        limited.store.cancel()
        unlimited.store.cancel()
    }
}
