package io.heapy.kwasm.benchmarks.wasi

import io.heapy.kwasm.snapshot.SnapshotHooks
import io.heapy.kwasm.wasi.*

/** Only an empty stdin and the two pre-entry output buffers can be reattached. */
internal class Streams(private val config: WasiConfig) : SnapshotHooks, WasiSnapshotResourceHooks {
    override fun externalizeInput(fd: Int, input: WasiInput) =
        byteArrayOf(0).takeIf { fd == 0 && input === config.standardInput }
    override fun rehydrateInput(fd: Int, key: ByteArray) =
        config.standardInput.takeIf { fd == 0 && key.contentEquals(byteArrayOf(0)) }
    override fun externalizeOutput(fd: Int, output: WasiOutput) = byteArrayOf(fd.toByte()).takeIf {
        fd == 1 && output === config.standardOutput || fd == 2 && output === config.standardError
    }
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
