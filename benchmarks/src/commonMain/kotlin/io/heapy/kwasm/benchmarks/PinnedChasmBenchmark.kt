package io.heapy.kwasm.benchmarks

import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.exports
import io.github.charlietap.chasm.embedding.instance
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.memory.readBytes as readChasmBytes
import io.github.charlietap.chasm.embedding.memory.readInt as readChasmInt
import io.github.charlietap.chasm.embedding.memory.writeBytes as writeChasmBytes
import io.github.charlietap.chasm.embedding.memory.writeInt as writeChasmInt
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Memory
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.host.writeI64
import io.github.charlietap.chasm.runtime.value.ExecutionValue
import io.github.charlietap.chasm.runtime.value.NumberValue
import kotlinx.benchmark.Benchmark
import kotlinx.benchmark.Scope
import kotlinx.benchmark.Setup
import kotlinx.benchmark.State

/**
 * Same-process comparison rows for the Chasm interpreter pinned by
 * `benchmarks/upstreams.lock.json`.
 *
 * The external comparison profile feeds Chasm the exact byte arrays and
 * arguments used by the kwasm rows. It is excluded from the ordinary
 * self-history profile.
 */
@State(Scope.Benchmark)
public open class PinnedChasmBenchmark {
    private lateinit var fib: ChasmGuest
    private lateinit var sha: ChasmGuest
    private lateinit var json: ChasmGuest
    private lateinit var coreMark: ChasmGuest

    @Setup
    public fun prepare() {
        fib = ChasmGuest(BenchmarkFixtures.fibModule)
        sha = ChasmGuest(BenchmarkFixtures.sha256LoopModule)
        json = ChasmGuest(BenchmarkFixtures.jsonModule)
        check(fib.invokeI32("fib", 20) == 6_765) {
            "Chasm fib fixture returned an unexpected result"
        }
        check(
            sha.invokeI32("sha256_loop", SHA_ROUNDS, SHA_SEED) ==
                EXPECTED_SHA256_RESULT,
        ) {
            "Chasm SHA-256 fixture returned an unexpected result"
        }
        check(
            json.invokeI32(
                "parse_json",
                BenchmarkFixtures.JSON_DOCUMENT.length,
            ) == EXPECTED_JSON_RESULT,
        ) {
            "Chasm JSON fixture returned an unexpected result"
        }
        val coreMarkPath = checkNotNull(PlatformBinary.environment("KWASM_COREMARK_WASM")) {
            "KWASM_COREMARK_WASM must name the checksum-pinned CoreMark fixture"
        }
        coreMark = ChasmGuest(
            bytes = PlatformBinary.read(coreMarkPath),
            clockImport = true,
        )
        coreMark.configureCoreMark()
    }

    @Benchmark
    public open fun fib35(): Int =
        fib.invokeI32("fib", 35)

    @Benchmark
    public open fun sha256(): Int =
        sha.invokeI32("sha256_loop", SHA_ROUNDS, SHA_SEED)

    @Benchmark
    public open fun json(): Int =
        json.invokeI32("parse_json", BenchmarkFixtures.JSON_DOCUMENT.length)

    @Benchmark
    public open fun coreMark(): Float =
        CoreMarkFixture.requireValidScore(coreMark.invokeF32("run"))

    private companion object {
        const val SHA_ROUNDS: Int = 16_384
        const val SHA_SEED: Int = 0x6A09_E667
        const val EXPECTED_SHA256_RESULT: Int = -466_365_695
        const val EXPECTED_JSON_RESULT: Int = -656_560_826
    }
}

private class ChasmGuest(
    bytes: ByteArray,
    clockImport: Boolean = false,
) {
    private val store: Store = store()
    private val instance: Instance

    init {
        val clock = CoreMarkFixture.Clock()
        val resolvedImports =
            if (clockImport) {
                imports(store) {
                    function {
                        moduleName = "env"
                        entityName = "clock_ms"
                        type {
                            results { i64() }
                        }
                        reference { _, results ->
                            results.writeI64(0, clock.readMilliseconds())
                        }
                    }
                }
            } else {
                emptyList()
            }
        val decoded = module(bytes).expect("Chasm could not decode benchmark module")
        instance = instance(store, decoded, resolvedImports)
            .expect("Chasm could not instantiate benchmark module")
    }

    fun invokeI32(
        export: String,
        vararg arguments: Int,
    ): Int {
        val result = invoke(
            export,
            arguments.map { NumberValue.I32(it) },
        ).single()
        return (result as NumberValue.I32).value
    }

    fun invokeF32(export: String): Float {
        val result = invoke(export).single()
        return (result as NumberValue.F32).value
    }

    fun configureCoreMark() {
        val memory = exports(instance)
            .singleOrNull { it.name == "memory" }
            ?.value as? Memory
            ?: error("Chasm CoreMark module has no memory export 'memory'")
        CoreMarkFixture.configureIterations(
            readInt = { address ->
                readChasmInt(store, memory, address)
                    .expect("Chasm could not read CoreMark iterations")
            },
            writeInt = { address, value ->
                writeChasmInt(store, memory, address, value)
                    .expect("Chasm could not write CoreMark iterations")
            },
        )
    }

    fun invoke(
        export: String,
        arguments: List<ExecutionValue> = emptyList(),
    ): List<ExecutionValue> =
        invoke(store, instance, export, arguments)
            .expect("Chasm benchmark invocation '$export' failed")
}

/** Fixed-work exports shared by the standalone process study and the benchmark fixtures. */
public fun prepareChasmGuest(name: String, bytes: ByteArray): () -> Long {
    if (name == "plugin") return prepareChasmPlugin(bytes)
    require(name == "coremark" || name == "fib")
    val guest = ChasmGuest(bytes, clockImport = name == "coremark")
    if (name == "coremark") {
        guest.configureCoreMark()
        return { CoreMarkFixture.requireValidScore(guest.invokeF32("run")).toRawBits().toLong() }
    }
    return { guest.invokeI32("fib", 30).also { check(it == 832_040) }.toLong() }
}

private fun prepareChasmPlugin(bytes: ByteArray): () -> Long {
    val graph = PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_PLUGIN_GRAPH")))
    val expected = PlatformBinary.read(checkNotNull(PlatformBinary.environment("KWASM_PLUGIN_LABELS")))
    val store = store()
    var memory: Memory? = null
    var reading = false
    var reply: ByteArray? = null
    val bindings = imports(store) {
        function {
            moduleName = "wasi_snapshot_preview1"
            entityName = "random_get"
            type {
                params { i32(); i32() }
                results { i32() }
            }
            reference { args, results ->
                val bytesToFill = args.readI32(1)
                val random = kotlin.random.Random.nextBytes(bytesToFill)
                writeChasmBytes(store, checkNotNull(memory), args.readI32(0), random, 0, bytesToFill)
                    .expect("Chasm random_get failed")
                results.writeI32(0, 0)
            }
        }
        function {
            moduleName = "compiler"
            entityName = "graph"
            type { params { i32(); i32() } }
            reference { args, _ ->
                check(!reading && reply == null && args.readI32(1) == graph.size)
                writeChasmBytes(store, checkNotNull(memory), args.readI32(0), graph, 0, graph.size)
                    .expect("Chasm could not write the graph")
                reading = true
            }
        }
        function {
            moduleName = "compiler"
            entityName = "components"
            type { params { i32(); i32() } }
            reference { args, _ ->
                val length = args.readI32(1)
                check(reading && reply == null && length in 4..graph.size && length % 4 == 0)
                reply = readChasmBytes(store, checkNotNull(memory), ByteArray(length), args.readI32(0), length, 0)
                    .expect("Chasm could not read the component labels")
                reading = false
            }
        }
    }
    val module = module(bytes).expect("Chasm could not decode the analysis plugin")
    val guest = instance(store, module, bindings).expect("Chasm could not link the analysis plugin")
    memory = exports(guest).single { it.name == "memory" }.value as Memory
    return {
        check(!reading && reply == null)
        check(invoke(store, guest, "analyze", listOf(NumberValue.I32(graph.size)))
            .expect("Chasm plugin invocation failed").isEmpty())
        val labels = checkNotNull(reply)
        reply = null
        check(labels.contentEquals(expected)) { "unexpected component labels" }
        labels.contentHashCode().toLong()
    }
}
