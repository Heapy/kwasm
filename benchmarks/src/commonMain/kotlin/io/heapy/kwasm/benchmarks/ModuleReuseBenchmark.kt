package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.Instance
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlinx.benchmark.Benchmark
import kotlinx.benchmark.Scope
import kotlinx.benchmark.Setup
import kotlinx.benchmark.State
import kotlinx.benchmark.TearDown
import kotlinx.coroutines.runBlocking

/** Separate export lookup, first execution, steady dispatch and sharing a decoded module. */
@State(Scope.Benchmark)
public open class ModuleReuseBenchmark {
    private lateinit var small: Module
    private lateinit var large: Module
    private lateinit var program: Module
    private lateinit var first: Instance
    private lateinit var second: Instance
    private var useSecond = false

    @Setup
    public fun prepare() {
        small = module(1)
        large = module(1_024)
        program = Module.decode(WatComposer.compose(buildString {
            appendLine("(module")
            repeat(4_096) { index -> appendLine("(func (result i32) i32.const $index)") }
            appendLine("""(func (export "sum") (result i32) i32.const 0""")
            repeat(4_096) { index -> appendLine("call $index i32.add") }
            append("))")
        }))
        first = Instance(program)
        second = Instance(program)
        check(sum(first) == 8_386_560 && sum(second) == 8_386_560)
    }

    @TearDown
    public fun cleanup() {
        first.store.cancel()
        second.store.cancel()
    }

    @Benchmark
    public open fun singleExport(): String = instantiate(small, "method_0")

    @Benchmark
    public open fun manyExports(): String = instantiate(large, "method_1023")

    @Benchmark
    public open fun firstExecution(): Int {
        val instance = Instance(program)
        return try {
            sum(instance)
        } finally {
            instance.store.cancel()
        }
    }

    @Benchmark
    public open fun repeatedExecution(): Int = sum(first)

    @Benchmark
    public open fun alternatingStores(): Int {
        useSecond = !useSecond
        return sum(if (useSecond) second else first)
    }

    private fun sum(instance: Instance): Int = runBlocking { BenchmarkFixtures.invokeI32(instance, "sum") }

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
