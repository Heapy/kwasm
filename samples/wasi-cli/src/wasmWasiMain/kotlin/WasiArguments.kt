@file:OptIn(kotlin.wasm.ExperimentalWasmInterop::class, kotlin.wasm.unsafe.UnsafeWasmMemoryApi::class)

import kotlin.wasm.WasmImport
import kotlin.wasm.unsafe.Pointer
import kotlin.wasm.unsafe.withScopedMemoryAllocator

@WasmImport("wasi_snapshot_preview1", "args_sizes_get")
private external fun argumentSizes(count: Int, bytes: Int): Int

@WasmImport("wasi_snapshot_preview1", "args_get")
private external fun readArguments(pointers: Int, bytes: Int): Int

// The Kotlin/WASI entry wrapper passes an empty array to main(args).
// Read the actual command line from Preview 1 and skip argv[0].
internal fun commandArguments(): List<String> = withScopedMemoryAllocator { memory ->
    val count = memory.allocate(4)
    val size = memory.allocate(4)
    check(argumentSizes(count.address.toInt(), size.address.toInt()) == 0)
    val argc = count.loadInt()
    if (argc <= 1) return@withScopedMemoryAllocator emptyList()
    val length = size.loadInt()
    check(argc <= Int.MAX_VALUE / 4 && length >= argc)
    val pointers = memory.allocate(argc * 4).address.toInt()
    val data = memory.allocate(length).address.toInt()
    check(readArguments(pointers, data) == 0)
    val buffer = ByteArray(length) { Pointer((data + it).toUInt()).loadByte() }
    (1 until argc).map { index ->
        val start = Pointer((pointers + index * 4).toUInt()).loadInt() - data
        check(start in buffer.indices)
        var end = start
        while (end < length && buffer[end] != 0.toByte()) end++
        check(end < length)
        buffer.decodeToString(start, end)
    }
}
