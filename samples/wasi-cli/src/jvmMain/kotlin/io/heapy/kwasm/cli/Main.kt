@file:OptIn(io.heapy.kwasm.ExperimentalKwasmApi::class)

package io.heapy.kwasm.cli

import io.heapy.kwasm.wasi.WasiOutput
import java.io.PrintStream
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    exitProcess(launch(args, output(System.out), output(System.err)))
}

private fun output(stream: PrintStream) = WasiOutput { bytes ->
    stream.write(bytes)
    check(!stream.checkError()) { "output stream failed" }
    bytes.size
}
