package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.component.ComponentTrap
import io.heapy.kwasm.wasi.WasiProcessExit

internal fun Host.preview2(b: WasiBindings) {
    P2CliEnvironment(b).apply {
        getArguments { config.arguments }
        getEnvironment { environment() }
        initialCwd { option(services.workingDirectory) }
    }
    P2CliExit(b).apply {
        exit { status -> exit(status) }
        exitWithCode { throw WasiProcessExit(it.toUInt()) }
    }
    P2CliStdin(b).getStdin { Input(config.standardInput, transferLimit) }
    P2CliStdout(b).getStdout { Output(config.standardOutput, transferLimit) }
    P2CliStderr(b).getStderr { Output(config.standardError, transferLimit) }
    P2CliTerminalStdin(b).getTerminalStdin { terminal(WasiTerminal.Input) }
    P2CliTerminalStdout(b).getTerminalStdout { terminal(WasiTerminal.Output) }
    P2CliTerminalStderr(b).getTerminalStderr { terminal(WasiTerminal.Error) }
    P2ClocksMonotonicClock(b).apply {
        now { now(1).toLong() }
        resolution { resolution(1).toLong() }
        subscribeDuration { Timer(this@preview2, it.toULong()) }
        subscribeInstant { Timer(this@preview2, remaining(it.toULong(), now(1))) }
    }
    P2ClocksWallClock(b).apply {
        now { time(now(0)) }
        resolution { time(resolution(0)) }
    }
    P2RandomRandom(b).apply {
        getRandomBytes { bytes(it) }
        getRandomU64 { word() }
    }
    P2RandomInsecure(b).apply {
        getInsecureRandomBytes { bytes(it, services.insecureRandom) }
        getInsecureRandomU64 { word(services.insecureRandom) }
    }
    P2RandomInsecureSeed(b).insecureSeed { seed() }
    P2IoPoll(b).apply {
        pollableBlock { (it as Pollable).block() }
        pollableReady { (it as Pollable).delay() == 0uL }
        poll { list ->
            if (list.size !in 1..config.limits.maxPollSubscriptions) throw ComponentTrap("invalid poll request")
            val items = list.map { it as Pollable }
            val waits = items.map { it.delay() }
            val shortest = waits.min()
            if (shortest > 0uL) services.sleep(shortest)
            items.indices.filter { waits[it] <= shortest || items[it].delay() == 0uL }.also { ready ->
                for (i in ready) (items[i] as? Timer)?.completed = true
            }
        }
    }
    preview2Streams(b)
    preview2Files(b)
}

internal fun remaining(deadline: ULong, now: ULong): ULong = if (deadline > now) deadline - now else 0uL

internal interface Pollable : ComponentResource {
    fun delay(): ULong
    suspend fun block()
}

private class Timer(val host: Host, private val duration: ULong) : Pollable {
    private val start = host.now(1)
    var completed = false
    override fun delay(): ULong = if (completed) 0uL else remaining(duration, host.now(1) - start)
    override suspend fun block() {
        host.services.sleep(delay())
        completed = true
    }
}
