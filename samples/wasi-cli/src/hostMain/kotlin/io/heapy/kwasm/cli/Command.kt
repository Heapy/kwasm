@file:OptIn(io.heapy.kwasm.ExperimentalKwasmApi::class)

package io.heapy.kwasm.cli

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.WasiOutput
import io.heapy.kwasm.wasi.WasiPreview1
import io.heapy.kwasm.wasi.WasiProcessExit
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

private const val USAGE = "usage: kwasm [--stats]${ENTRY_OPTION} command.wasm [arguments...]"

internal fun launch(args: Array<String>, output: WasiOutput, errors: WasiOutput): Int = runBlocking {
    val stats = args.firstOrNull() == "--stats"
    val options = if (stats) args.drop(1) else args.toList()
    val entry = options.firstOrNull()?.takeIf { it.startsWith("--entry=") }?.substringAfter('=')
    val command = if (entry == null) options else options.drop(1)
    if (command.firstOrNull() == "--help") {
        output.write("$USAGE\n".encodeToByteArray())
        return@runBlocking 0
    }
    if (command.isEmpty()) {
        errors.write("$USAGE\n".encodeToByteArray())
        return@runBlocking 2
    }
    try {
        runCommand(command, output, errors, stats, entry)
    } catch (failure: Exception) {
        errors.write("kwasm: ${failure.message ?: failure}\n".encodeToByteArray())
        1
    }
}

private suspend fun runCommand(
    command: List<String>, output: WasiOutput, errors: WasiOutput, stats: Boolean, entry: String?,
): Int {
    val limits = ModuleValidationLimits()
    val file = Path(command.first())
    val metadata = requireNotNull(SystemFileSystem.metadataOrNull(file)) { "cannot open $file" }
    require(metadata.isRegularFile) { "$file is not a regular file" }
    require(metadata.size <= limits.maxModuleSizeBytes) { "module exceeds ${limits.maxModuleSizeBytes} bytes" }
    val bytes = SystemFileSystem.source(file).buffered().use { it.readByteArray(metadata.size.toInt()) }
    val config = WasiConfig(arguments = command, standardOutput = output, standardError = errors)
    val executionLimits = ExecutionLimits(
        maxGcHeapBytes = 64L * 1024 * 1024,
        maxMemoryBytes = 64L * 1024 * 1024,
        maxTableElements = 1_000_000,
    )
    val store = Store(StoreConfig(limits = executionLimits))
    return try {
        Command(store, bytes, config, limits, entry).run()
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

internal class Command(
    val store: Store,
    val bytes: ByteArray,
    val config: WasiConfig,
    val limits: ModuleValidationLimits,
    val entry: String?,
) {
    suspend fun preview1(): Int {
        require(entry == null) { "--entry selects a component export" }
        val module = Module.decode(bytes, limits)
        val wasi = WasiPreview1(config)
        return try {
            val instance = wasi.instantiate(store, module)
            instance.runStart()
            instance.invoke("_start")
            0
        } finally {
            wasi.close()
        }
    }
}
