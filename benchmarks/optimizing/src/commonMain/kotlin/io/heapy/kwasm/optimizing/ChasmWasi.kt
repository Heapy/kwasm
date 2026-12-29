package io.heapy.kwasm.optimizing

import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.exports
import io.github.charlietap.chasm.embedding.instance
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.memory.readBytes
import io.github.charlietap.chasm.embedding.memory.readInt
import io.github.charlietap.chasm.embedding.memory.writeBytes
import io.github.charlietap.chasm.embedding.memory.writeInt
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.Memory
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.runtime.value.NumberValue
import io.heapy.kwasm.bindgen.WasmAbiCodec
import io.heapy.kwasm.bindgen.WasmAbiValue
import io.heapy.kwasm.bindgen.WasmGuestRuntimeAbi
import io.heapy.kwasm.bindgen.WasmGuestRuntimeLimits
import io.heapy.kwasm.bindgen.WasmGuestRuntimeRequestCodec
import kotlin.random.Random
import kotlinx.io.Buffer
import kotlinx.io.readByteArray

private const val WASI = "wasi_snapshot_preview1"

/** Only the calls exercised by the fixed workloads. Unimplemented imports fail the trial if invoked. */
internal fun prepareChasmWasi(
    name: String, bytes: ByteArray, placements: MutableList<List<Int>>? = null,
): () -> Long {
    val ui = name == "compile" || name == "scroll" || name == "layout"
    val bindgen = name == "kotlin" || name == "kotlin-echo"
    require(ui || name == "cli" || bindgen)
    val store = store()
    lateinit var memory: Memory
    val random = Random(0)
    val stdout = Buffer()
    val stderr = Buffer()
    val argv = (if (name == "cli") listOf("command.wasm", "13", "29") else listOf("guest.wasm"))
        .map { (it + '\u0000').encodeToByteArray() }
    var placed = 0
    var geometry = 0

    fun put(address: Int, bytes: ByteArray) {
        writeBytes(store, memory, address, bytes, 0, bytes.size).expect("write at $address")
    }

    fun putInt(address: Int, value: Int) {
        writeInt(store, memory, address, value).expect("write i32 at $address")
    }

    val bindings = imports(store) {
        function {
            moduleName = WASI
            entityName = "random_get"
            type {
                params { i32(); i32() }
                results { i32() }
            }
            reference { args, results ->
                put(args.readI32(0), random.nextBytes(args.readI32(1)))
                results.writeI32(0, 0)
            }
        }
        if (ui) {
            function {
                moduleName = "ui"
                entityName = "place"
                type { params { i32(); i32(); i32(); i32(); i32() } }
                reference { args, _ ->
                    placements?.add(List(5) { args.readI32(it) })
                    placed++
                    repeat(5) { geometry = 31 * geometry + args.readI32(it) }
                }
            }
        } else {
            function {
                moduleName = WASI
                entityName = "args_sizes_get"
                type {
                    params { i32(); i32() }
                    results { i32() }
                }
                reference { args, results ->
                    putInt(args.readI32(0), argv.size)
                    putInt(args.readI32(1), argv.sumOf { it.size })
                    results.writeI32(0, 0)
                }
            }
            function {
                moduleName = WASI
                entityName = "args_get"
                type {
                    params { i32(); i32() }
                    results { i32() }
                }
                reference { args, results ->
                    var address = args.readI32(1)
                    argv.forEachIndexed { index, arg ->
                        putInt(args.readI32(0) + index * 4, address)
                        put(address, arg)
                        address += arg.size
                    }
                    results.writeI32(0, 0)
                }
            }
            function {
                moduleName = WASI
                entityName = "fd_write"
                type {
                    params { i32(); i32(); i32(); i32() }
                    results { i32() }
                }
                reference { args, results ->
                    val out = when (args.readI32(0)) {
                        1 -> stdout
                        2 -> stderr
                        else -> error("unexpected file descriptor")
                    }
                    var written = 0
                    repeat(args.readI32(2)) { index ->
                        val vector = args.readI32(1) + index * 8
                        val address = readInt(store, memory, vector).expect("fd_write address")
                        val length = readInt(store, memory, vector + 4).expect("fd_write length")
                        if (length != 0) {
                            out.write(readBytes(store, memory, ByteArray(length), address, length, 0).expect("fd_write"))
                            written += length
                        }
                    }
                    putInt(args.readI32(3), written)
                    results.writeI32(0, 0)
                }
            }
            function {
                moduleName = WASI
                entityName = "poll_oneoff"
                type {
                    params { i32(); i32(); i32(); i32() }
                    results { i32() }
                }
                reference { _, _ -> error("unexpected poll_oneoff") }
            }
            if (bindgen) {
                function {
                    moduleName = WASI
                    entityName = "clock_time_get"
                    type {
                        params { i32(); i64(); i32() }
                        results { i32() }
                    }
                    reference { args, results ->
                        check(args.readI32(0) in 0..1)
                        put(args.readI32(2), ByteArray(8))
                        results.writeI32(0, 0)
                    }
                }
                function {
                    moduleName = "kwasm:bindgen/v1"
                    entityName = "begin"
                    type {
                        params { i32(); i32() }
                        results { i64() }
                    }
                    reference { _, _ -> error("unexpected bindgen begin") }
                }
                function {
                    moduleName = "kwasm:bindgen/v1"
                    entityName = "finish"
                    type {
                        params { i32(); i32(); i32() }
                        results { i32() }
                    }
                    reference { _, _ -> error("unexpected bindgen finish") }
                }
            }
        }
    }
    val module = module(bytes).expect("Chasm could not decode $name")
    val guest = instance(store, module, bindings).expect("Chasm could not link $name")
    memory = exports(guest).single { it.name == "memory" }.value as Memory

    fun call(export: String, vararg args: Int) =
        invoke(store, guest, export, args.map { NumberValue.I32(it) }).expect("Chasm $export failed")

    fun Buffer.takeText() = readByteArray().decodeToString(throwOnInvalidSequence = true)

    return when (name) {
        "compile" -> { -> (call("compile", 8675309).single() as NumberValue.I32).value.toLong() }
        "layout", "scroll" -> { ->
            placed = 0
            geometry = 0
            val result = call("layout", 1200, 187, if (name == "scroll") 192 else 0)
            check((result.single() as NumberValue.I32).value == 119 && placed == 119)
            geometry.toLong()
        }
        "kotlin-echo" -> {
            check(call("__kwasm_bindgen_install_test_routes_v1").isEmpty())
            val limits = WasmGuestRuntimeLimits()
            val inputs = listOf("", "alpha", "Привет, κόσμε 👋", "東京".repeat(128)).map {
                WasmAbiCodec.encode(WasmAbiValue.Utf8(it))
            }
            fun echo(input: ByteArray): ByteArray {
                val request = WasmGuestRuntimeRequestCodec.encode("test:wasm-compiler", "echo", input, limits)
                val allocated = call(WasmGuestRuntimeAbi.ALLOCATE_EXPORT, request.size)
                val pointer = (allocated.single() as NumberValue.I32).value
                try {
                    put(pointer, request)
                    val value = call(WasmGuestRuntimeAbi.INVOKE_EXPORT, pointer, request.size)
                    val packed = (value.single() as NumberValue.I64).value
                    val length = (packed ushr 32).toInt()
                    val address = packed.toInt()
                    check(length == input.size)
                    val src = pointer.toUInt().toLong()
                    val dst = address.toUInt().toLong()
                    check(src + request.size <= dst || dst + length <= src)
                    try {
                        return readBytes(store, memory, ByteArray(length), address, length, 0).expect("echo")
                    } finally {
                        check(call(WasmGuestRuntimeAbi.FREE_EXPORT, address, length).isEmpty())
                    }
                } finally {
                    check(call(WasmGuestRuntimeAbi.FREE_EXPORT, pointer, request.size).isEmpty())
                }
            }
            { ->
                var hash = 0L
                for (bytes in inputs) {
                    val result = echo(bytes)
                    check(bytes.contentEquals(result))
                    hash = hash * 31 + result.contentHashCode()
                }
                hash
            }
        }
        "cli" -> { ->
            check(call("_start").isEmpty())
            check(stdout.takeText() == "sum = 42\n" && stderr.takeText().isEmpty())
            42L
        }
        else -> { ->
            stdout.clear()
            stderr.clear()
            check(call("startUnitTests").isEmpty())
            val text = stdout.takeText() + stderr.takeText()
            check("KotlinWasmCompatibilityCorpusTest" in text && "KWASM_KOTLIN_WASM_WASI_HELLO" in text &&
                "testFinished" in text && "testFailed" !in text) { "Kotlin/WASI guest did not pass its suite" }
            text.hashCode().toLong()
        }
    }
}
