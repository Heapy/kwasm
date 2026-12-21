package io.heapy.kwasm.benchmarks.wasi

import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.benchmarks.PlatformBinary
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.SnapshotHooks
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.*
import kotlin.time.measureTime

internal interface Workload {
    suspend fun run()
    suspend fun snapshot(): Int
    suspend fun close() {}
}

internal val portable = StoreConfig(canonicalizeNaNs = true)
internal val arguments = listOf("sum.wasm", "10", "-3", "35")

private class Preview1(private val module: Module) : Workload {
    override suspend fun run() {
        val output = BufferWasiOutput()
        val host = WasiPreview1(WasiConfig(arguments = arguments, standardOutput = output))
        val store = Store()
        try {
            val instance = host.instantiate(store, module)
            instance.runStart()
            instance.invoke("_start")
            check(output.text() == "sum = 42\n")
        } finally {
            host.close()
            store.cancel()
        }
    }

    override suspend fun snapshot(): Int {
        val config = WasiConfig(arguments = arguments)
        val hooks = Streams(config)
        val host = WasiPreview1(config)
        val target = WasiPreview1(config)
        val original = Store(portable)
        val restored = Store(portable)
        try {
            val instance = host.instantiate(original, module)
            instance.runStart()
            val bytes = withTimeout(60_000) {
                original.requestPause()
                val running = async { instance.invoke("_start") }
                try {
                    original.awaitSnapshotCapturable()
                    KwasmSnapshot.capture(instance, hooks)
                } finally {
                    running.cancelAndJoin()
                }
            }
            val copy = target.instantiate(restored, module)
            KwasmSnapshot.restore(bytes, copy, hooks)
            check(KwasmSnapshot.capture(copy, hooks).contentEquals(bytes))
            copy.resume()
            check((config.standardOutput as BufferWasiOutput).text() == "sum = 42\n")
            return bytes.size
        } finally {
            host.close()
            target.close()
            original.cancel()
            restored.cancel()
        }
    }
}

/** Only an empty stdin and the two pre-entry output buffers can be reattached. */
private class Streams(private val config: WasiConfig) : SnapshotHooks, WasiSnapshotResourceHooks {
    override fun externalizeInput(fd: Int, input: WasiInput) = byteArrayOf(0).takeIf { fd == 0 }
    override fun rehydrateInput(fd: Int, key: ByteArray) =
        config.standardInput.takeIf { fd == 0 && key.contentEquals(byteArrayOf(0)) }
    override fun externalizeOutput(fd: Int, output: WasiOutput) = byteArrayOf(fd.toByte()).takeIf { fd in 1..2 }
    override fun rehydrateOutput(fd: Int, key: ByteArray): WasiOutput? =
        if (fd in 1..2 && key.contentEquals(byteArrayOf(fd.toByte()))) {
            if (fd == 1) config.standardOutput else config.standardError
        } else null

    override fun externalizeExternRef(handle: Int): ByteArray? = null
    override fun rehydrateExternRef(key: ByteArray): Int? = null
    override fun externalizeDirectory(fd: Int, directory: WasiDirectory): ByteArray? = null
    override fun rehydrateDirectory(fd: Int, key: ByteArray): WasiDirectory? = null
    override fun externalizeFile(fd: Int, file: WasiFileHandle): ByteArray? = null
    override fun rehydrateFile(fd: Int, key: ByteArray): WasiFileHandle? = null
}

public fun main(args: Array<String>): Unit = runBlocking {
    val (kind, path, mode) = args
    val wasm = PlatformBinary.read(path)
    val work = if (kind == "p1") Preview1(Module.decode(wasm)) else componentWorkload(kind, wasm)
    try {
        when (mode) {
            "cold" -> {
                work.run()
                println("OK")
            }
            "warm" -> {
                val iterations = args[3].toInt()
                val samples = args[4].toInt()
                repeat(4 * iterations) { work.run() }
                repeat(samples) {
                    val duration = measureTime { repeat(iterations) { work.run() } }
                    println("SAMPLE ${duration.inWholeNanoseconds} $iterations")
                }
            }
            "snapshot" -> println("SNAPSHOT ${work.snapshot()}")
            else -> error("unknown benchmark mode $mode")
        }
    } finally {
        work.close()
    }
}
