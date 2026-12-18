package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.Instance
import io.heapy.kwasm.wat.WatComposer
import kotlinx.benchmark.Benchmark
import kotlinx.benchmark.Scope
import kotlinx.benchmark.Setup
import kotlinx.benchmark.State
import kotlinx.benchmark.TearDown
import kotlinx.coroutines.runBlocking

/** Each iteration contributes the same i32 through either a return or a tagged catch. */
@State(Scope.Benchmark)
public open class GuestExceptionBenchmark {
    private lateinit var guest: Instance

    @Setup
    public fun prepare() {
        val transfers = listOf("normal" to "call 0", "local" to "throw 0", "callee" to "call 1")
        val source = buildString {
            appendLine("""
                (module
                  (tag (param i32))
                  (func (param i32) (result i32) local.get 0)
                  (func (param i32) (result i32) local.get 0 throw 0)
            """.trimIndent())
            for ((name, op) in transfers) {
                appendLine("""
                    (func (export "$name") (result i32) (local i32 i32)
                      i32.const 1024 local.set 0
                      loop
                        local.get 1
                        block (result i32)
                          try_table (result i32) (catch 0 0)
                            local.get 0 $op
                          end
                        end
                        i32.add local.set 1
                        local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0
                      end
                      local.get 1)
                """.trimIndent())
            }
            append(')')
        }
        guest = BenchmarkFixtures.instance(WatComposer.compose(source))
        for ((name, _) in transfers) check(run(name) == 524_800) { name }
    }

    private fun run(name: String): Int = runBlocking { BenchmarkFixtures.invokeI32(guest, name) }

    @Benchmark public open fun normalReturn(): Int = run("normal")
    @Benchmark public open fun localThrow(): Int = run("local")
    @Benchmark public open fun calleeThrow(): Int = run("callee")

    @TearDown public fun cleanup() { guest.store.cancel() }
}
