package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.Instance
import io.heapy.kwasm.wat.WatComposer
import kotlinx.benchmark.Benchmark
import kotlinx.benchmark.Scope
import kotlinx.benchmark.Setup
import kotlinx.benchmark.State
import kotlinx.benchmark.TearDown
import kotlinx.coroutines.runBlocking

/** Vary only the transfer from a four-argument forwarding function to its leaf. */
@State(Scope.Benchmark)
public open class GuestCallBenchmark {
    private lateinit var guest: Instance

    @Setup
    public fun prepare() {
        val transfers = listOf(
            "direct" to "call 0",
            "indirect" to "i32.const 0 call_indirect (type 0)",
            "reference" to "ref.func 0 call_ref 0",
            "tailDirect" to "return_call 0",
            "tailIndirect" to "i32.const 0 return_call_indirect (type 0)",
            "tailReference" to "ref.func 0 return_call_ref 0",
        )
        val source = buildString {
            appendLine("""
                (module
                  (type (func (param i32 i64 f32 f64) (result i32)))
                  (table 1 funcref)
                  (elem (i32.const 0) func 0)
                  (func (type 0)
                    local.get 0
                    local.get 1 i32.wrap_i64 i32.add
                    local.get 2 i32.trunc_f32_s i32.add
                    local.get 3 i32.trunc_f64_s i32.add)
            """.trimIndent())
            for ((_, op) in transfers) {
                appendLine("(func (type 0) local.get 0 local.get 1 local.get 2 local.get 3 $op)")
            }
            transfers.forEachIndexed { index, (name, _) ->
                appendLine("""
                    (func (export "$name") (result i32) (local i32 i32)
                      i32.const 4096 local.set 0
                      loop
                        local.get 1
                        local.get 0 i64.const 11 f32.const 13 f64.const 17
                        call ${index + 1}
                        i32.add local.set 1
                        local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0
                      end
                      local.get 1)
                """.trimIndent())
            }
            append(')')
        }
        guest = BenchmarkFixtures.instance(WatComposer.compose(source))
        for ((name, _) in transfers) check(run(name) == 8_558_592) { name }
    }

    private fun run(name: String): Int = runBlocking { BenchmarkFixtures.invokeI32(guest, name) }

    @Benchmark public open fun direct(): Int = run("direct")
    @Benchmark public open fun indirect(): Int = run("indirect")
    @Benchmark public open fun reference(): Int = run("reference")
    @Benchmark public open fun tailDirect(): Int = run("tailDirect")
    @Benchmark public open fun tailIndirect(): Int = run("tailIndirect")
    @Benchmark public open fun tailReference(): Int = run("tailReference")

    @TearDown public fun cleanup() { guest.store.cancel() }
}
