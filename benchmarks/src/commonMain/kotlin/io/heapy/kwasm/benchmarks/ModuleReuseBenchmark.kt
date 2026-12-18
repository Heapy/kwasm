package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.Instance
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlinx.benchmark.Benchmark
import kotlinx.benchmark.Scope
import kotlinx.benchmark.Setup
import kotlinx.benchmark.State

/** Repeated instantiation from one decoded plugin. Only the number of exported names changes. */
@State(Scope.Benchmark)
public open class ModuleReuseBenchmark {
    private lateinit var small: Module
    private lateinit var large: Module

    @Setup
    public fun prepare() {
        small = module(1)
        large = module(1_024)
    }

    @Benchmark
    public open fun singleExport(): String = instantiate(small, "method_0")

    @Benchmark
    public open fun manyExports(): String = instantiate(large, "method_1023")

    private fun instantiate(module: Module, name: String): String {
        val instance = Instance(module)
        return try {
            checkNotNull(instance.export(name)).name
        } finally {
            instance.store.cancel()
        }
    }

    private fun module(count: Int): Module {
        val wat = buildString {
            appendLine("(module (func (result i32) i32.const 77)")
            repeat(count) { index -> appendLine("""(export "method_$index" (func 0))""") }
            append(')')
        }
        return Module.decode(WatComposer.compose(wat))
    }
}
