package io.heapy.kwasm.cli

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import platform.posix.getenv
import kotlin.test.Test

class CommandSnapshotTest {
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun resumeJvmCommandOnNative() {
        val root = getenv("KWASM_COMMAND_TEST_DIR")?.toKString() ?: "."
        fun read(name: String): ByteArray =
            SystemFileSystem.source(Path(root, name)).buffered().use { it.readByteArray() }

        transferCommand(read(GUEST), read(CHECKPOINT))
    }
}
