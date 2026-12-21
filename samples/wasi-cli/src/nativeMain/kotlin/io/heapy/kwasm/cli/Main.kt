@file:OptIn(io.heapy.kwasm.ExperimentalKwasmApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.cli

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.component.Component
import io.heapy.kwasm.component.ComponentLimits
import io.heapy.kwasm.component.WasmFormat
import io.heapy.kwasm.wasi.components.WasiComponents
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.WasiOutput
import io.heapy.kwasm.wasi.WasiPreview1
import io.heapy.kwasm.wasi.WasiProcessExit
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import platform.posix.EINTR
import platform.posix.STDERR_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.errno
import platform.posix.write
import kotlin.system.exitProcess

private const val USAGE = "usage: kwasm [--stats] [--entry=export] command.wasm [arguments...]"

fun main(args: Array<String>) {
    val stats = args.firstOrNull() == "--stats"
    val options = if (stats) args.drop(1) else args.toList()
    val entry = options.firstOrNull()?.takeIf { it.startsWith("--entry=") }?.substringAfter('=')
    val command = if (entry == null) options else options.drop(1)
    if (command.firstOrNull() == "--help") {
        println(USAGE)
        return
    }
    val status = runBlocking {
        val errors = output(STDERR_FILENO)
        if (command.isEmpty()) {
            errors.write("$USAGE\n".encodeToByteArray())
            return@runBlocking 2
        }
        try {
            runCommand(command, stats, errors, entry)
        } catch (failure: Exception) {
            errors.write("kwasm: ${failure.message ?: failure}\n".encodeToByteArray())
            1
        }
    }
    exitProcess(status)
}

private suspend fun runCommand(command: List<String>, stats: Boolean, errors: WasiOutput, entry: String?): Int {
    val limits = ModuleValidationLimits()
    val file = Path(command.first())
    val metadata = requireNotNull(SystemFileSystem.metadataOrNull(file)) { "cannot open $file" }
    require(metadata.isRegularFile) { "$file is not a regular file" }
    require(metadata.size <= limits.maxModuleSizeBytes) { "module exceeds ${limits.maxModuleSizeBytes} bytes" }
    val bytes = SystemFileSystem.source(file).buffered().use { it.readByteArray(metadata.size.toInt()) }
    val format = WasmFormat.detect(bytes)
    val config = WasiConfig(
        arguments = command,
        standardOutput = output(STDOUT_FILENO),
        standardError = errors,
    )
    val executionLimits = ExecutionLimits(
        maxGcHeapBytes = 64L * 1024 * 1024,
        maxMemoryPages = 1024,
        maxTableElements = 1_000_000,
    )
    val store = Store(StoreConfig(limits = executionLimits))
    return try {
        when (format) {
            WasmFormat.Core -> {
                require(entry == null) { "--entry selects a component export" }
                val module = Module.decode(bytes, limits)
                val wasi = WasiPreview1(config)
                try {
                    val instance = wasi.instantiate(store, module)
                    instance.runStart()
                    instance.invoke("_start")
                    0
                } finally {
                    wasi.close()
                }
            }
            WasmFormat.Component -> {
                val component = Component.decode(bytes, ComponentLimits(core = limits))
                WasiComponents(config).run(component, entry, store)
            }
        }
    } catch (exit: WasiProcessExit) {
        exit.exitCode.toInt()
    } finally {
        try {
            if (stats) {
                val report = "${store.gcHeapStats()}\n${store.gcTraceStats()}\n" +
                    "${store.storageStats()}\n${store.codeCacheStats()}\n"
                errors.write(report.encodeToByteArray())
            }
        } finally {
            store.cancel()
        }
    }
}

/** Preserve raw byte streams, including multibyte characters split across guest writes. */
private fun output(fd: Int) = WasiOutput { bytes ->
    bytes.usePinned { pinned ->
        var offset = 0
        while (offset < bytes.size) {
            val sent = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert())
            if (sent < 0 && errno == EINTR) continue
            check(sent > 0) { "write to descriptor $fd failed" }
            offset += sent.toInt()
        }
        offset
    }
}
