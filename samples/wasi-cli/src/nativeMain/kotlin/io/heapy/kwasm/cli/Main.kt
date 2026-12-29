@file:OptIn(io.heapy.kwasm.ExperimentalKwasmApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.cli

import io.heapy.kwasm.wasi.WasiOutput
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.EINTR
import platform.posix.STDERR_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.errno
import platform.posix.write
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    exitProcess(launch(args, output(STDOUT_FILENO), output(STDERR_FILENO)))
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
