package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlinx.benchmark.Benchmark
import kotlinx.benchmark.Scope
import kotlinx.benchmark.Setup
import kotlinx.benchmark.State
import kotlinx.benchmark.TearDown
import kotlinx.coroutines.runBlocking

@State(Scope.Benchmark)
public open class I32ExpressionPlanBenchmark {
    private lateinit var instance: Instance

    @Setup
    public fun prepare() {
        instance = Instance(Store(), Module.decode(moduleBytes), ResolvedImports())
        runBlocking {
            check(invokeI32("depth2") == EXPECTED_RESULT)
            check(invokeI32("depth3") == EXPECTED_RESULT)
            check(extractFields() == 95_641_848)
        }
    }

    @TearDown
    public fun cleanup() {
        instance.store.cancel()
    }

    @Benchmark
    public open fun fields(): Int = runBlocking { extractFields() }

    private suspend fun extractFields(): Int =
        BenchmarkFixtures.invokeI32(instance, "fields", 250_000, 0x13579BDF)

    @Benchmark
    public open fun depth2(): Int = runBlocking {
        invokeI32("depth2")
    }

    @Benchmark
    public open fun depth3(): Int = runBlocking {
        invokeI32("depth3")
    }

    private suspend fun invokeI32(export: String): Int {
        val results = instance.invoke(export, emptyList())
        check(results.size == 1) { "$export returned ${results.size} values" }
        return (results.single() as Value.I32).v
    }

    private companion object {
        const val EXPECTED_RESULT: Int = -1_822_811_169

        val moduleBytes: ByteArray by lazy {
            WatComposer.compose(
                """
                (module
                  (func (export "depth2") (result i32)
                    (local i32 i32)
                    i32.const 0
                    local.set 0
                    i32.const 324508639
                    local.set 1
                    (block
                      (loop
                        local.get 0
                        i32.const 65536
                        i32.ge_u
                        br_if 1
                        local.get 1
                        local.get 0
                        i32.add
                        i32.const 3
                        i32.add
                        local.set 1
                        local.get 0
                        i32.const 1
                        i32.add
                        local.set 0
                        br 0))
                    local.get 1)

                  (func (export "depth3") (result i32)
                    (local i32 i32)
                    i32.const 0
                    local.set 0
                    i32.const 324508639
                    local.set 1
                    (block
                      (loop
                        local.get 0
                        i32.const 65536
                        i32.ge_u
                        br_if 1
                        local.get 1
                        local.get 0
                        i32.const 3
                        i32.add
                        i32.add
                        local.set 1
                        local.get 0
                        i32.const 1
                        i32.add
                        local.set 0
                        br 0))
                    local.get 1)

                  (func (export "fields") (param i32 i32) (result i32) (local i32)
                    (loop
                      local.get 1 i32.const 1664525 i32.mul i32.const 1013904223 i32.add local.set 1
                      local.get 1 i32.const 24 i32.shr_u i32.const 255 i32.and
                      local.get 1 i32.const 16 i32.shr_u i32.const 255 i32.and
                      i32.add
                      local.get 1 i32.const 8 i32.shr_u i32.const 255 i32.and
                      i32.add
                      local.get 2 i32.add local.set 2
                      local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0)
                    local.get 2))
                """.trimIndent(),
            )
        }
    }
}
