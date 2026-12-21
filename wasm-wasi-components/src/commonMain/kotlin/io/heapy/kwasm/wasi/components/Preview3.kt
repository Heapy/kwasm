package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentTrap
import io.heapy.kwasm.component.transferTo
import io.heapy.kwasm.wasi.WasiProcessExit
import io.heapy.kwasm.wasi.WasiRandom

internal fun Host.preview3(b: WasiBindings) {
    preview3Files(b)
    preview3Sockets(b)
    preview3Http(b)
    P3CliEnvironment(b).apply {
        getArguments { config.arguments }
        getEnvironment { environment() }
        getInitialCwd { option(services.workingDirectory) }
    }
    P3CliExit(b).apply {
        exit { status -> exit(status) }
        exitWithCode { throw WasiProcessExit(it.toUInt()) }
    }
    P3CliStdin(b).readViaStream { readBytes(config.standardInput, ::cliFailure) }
    P3CliStdout(b).writeViaStream { it.transferTo(stdout) ?: writeBytes(it, config.standardOutput, ::cliFailure) }
    P3CliStderr(b).writeViaStream { it.transferTo(stderr) ?: writeBytes(it, config.standardError, ::cliFailure) }
    P3CliTerminalStdin(b).getTerminalStdin { terminal(WasiTerminal.Input) }
    P3CliTerminalStdout(b).getTerminalStdout { terminal(WasiTerminal.Output) }
    P3CliTerminalStderr(b).getTerminalStderr { terminal(WasiTerminal.Error) }
    P3ClocksMonotonicClock(b).apply {
        now { now(1).toLong() }
        getResolution { resolution(1).toLong() }
        waitFor { services.sleep(it.toULong()) }
        waitUntil { services.sleep(remaining(it.toULong(), now(1))) }
    }
    val clock = b.interfaces.getValue("wasi:clocks/monotonic-clock@0.3.3")
    for (name in listOf("wait-for", "wait-until")) {
        val member = clock.getValue(name)
        clock[name] = WasiBindings.Member(member.signature, ResumableTimer(this, name == "wait-until", member.function))
    }
    P3ClocksSystemClock(b).apply {
        now { time(now(0)) }
        getResolution { resolution(0).toLong() }
    }
    P3RandomRandom(b).apply {
        getRandomBytes { randomChunk(it, config.random) }
        getRandomU64 { word() }
    }
    P3RandomInsecure(b).apply {
        getInsecureRandomBytes { randomChunk(it, services.insecureRandom) }
        getInsecureRandomU64 { word(services.insecureRandom) }
    }
    P3RandomInsecureSeed(b).getInsecureSeed { seed() }
}

// WASI 0.3 takes an unsigned upper bound. WASI 0.2 requires the exact byte count.
private suspend fun Host.randomChunk(maximum: Long, source: WasiRandom): ByteArray {
    if (maximum == 0L) return byteArrayOf()
    if (transferLimit == 0) throw ComponentTrap("random byte transfers disabled")
    return bytes(minOf(maximum.toULong(), transferLimit.toULong(), 65536uL).toLong(), source)
}
