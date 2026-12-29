@file:OptIn(io.heapy.kwasm.ExperimentalKwasmApi::class)

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.WasiOutput
import io.heapy.kwasm.wasi.WasiPreview1
import io.heapy.kwasm.wasi.WasiProcessExit
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking

// JVM counterpart of the Native command-line sample for measuring fresh processes.
fun main(args: Array<String>): Unit = runBlocking {
    val path = Path.of(args.first())
    val limits = ModuleValidationLimits()
    require(Files.isRegularFile(path) && Files.size(path) <= limits.maxModuleSizeBytes)
    val module = Module.decode(Files.readAllBytes(path), limits)
    val wasi = WasiPreview1(WasiConfig(
        arguments = args.toList(),
        standardOutput = output(System.out),
        standardError = output(System.err),
    ))
    val store = Store(StoreConfig(limits = ExecutionLimits(
        maxGcHeapBytes = 64L * 1024 * 1024, maxMemoryBytes = 64L * 1024 * 1024, maxTableElements = 1_000_000,
    )))
    try {
        val guest = wasi.instantiate(store, module)
        guest.runStart()
        guest.invoke("_start")
    } catch (exit: WasiProcessExit) {
        check(exit.exitCode == 0u)
    } finally {
        store.cancel()
        wasi.close()
    }
}

private fun output(stream: PrintStream) = WasiOutput { bytes ->
    stream.write(bytes)
    bytes.size
}
