package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.component.ComponentTrap
import io.heapy.kwasm.wasi.WasiProcessExit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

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
        pollableReady { (it as Pollable).ready() }
        poll { list ->
            if (list.size !in 1..config.limits.maxPollSubscriptions) throw ComponentTrap("invalid poll request")
            poll(list.map { it as Pollable })
        }
    }
    preview2Streams(b)
    preview2Files(b)
    preview2Sockets(b)
    preview2Http(b)
}

internal fun remaining(deadline: ULong, now: ULong): ULong = if (deadline > now) deadline - now else 0uL

/** A completed operation is ready even if the next I/O call will return an error. */
internal interface Pollable : ComponentResource {
    suspend fun signal(): Job? = null
    suspend fun ready(): Boolean = signal()?.isCompleted != false
    suspend fun block() { signal()?.join() }
}

/** Observe non-blocking handles on the Store owner, without starting one task per descriptor. */
internal interface Polled : Pollable {
    override suspend fun ready(): Boolean
    override suspend fun block() {
        while (!ready()) delay(1)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun Host.poll(items: List<Pollable>): List<Int> {
    val signals = items.map { it.signal() }
    val delays = items.map { (it as? Timer)?.delay() }
    val shortest = delays.filterNotNull().minOrNull()
    val polled = items.filterIsInstance<Polled>()
    suspend fun ready(i: Int): Boolean {
        val item = items[i]
        return if (item is Polled) item.ready() else signals[i]?.isCompleted != false
    }
    val immediate = items.indices.any { delays[it] == null && ready(it) }
    val elapsed = when {
        immediate || shortest == 0uL -> 0uL
        polled.isEmpty() && signals.all { it == null } -> checkNotNull(shortest).also { services.sleep(it) }
        else -> coroutineScope {
            val timer = shortest?.let { async { services.sleep(it) } }
            try {
                val pending = signals.filterNotNull().distinct()
                var wakeup: ULong?
                do {
                    wakeup = select {
                        timer?.onAwait { checkNotNull(shortest) }
                        for (signal in pending) signal.onJoin { 0uL }
                        if (polled.isNotEmpty()) onTimeout(1L) { null }
                    }
                } while (wakeup == null && polled.none { it.ready() })
                wakeup ?: 0uL
            } finally { timer?.cancel() }
        }
    }
    return items.indices.filter { i ->
        val item = items[i]
        if (item is Timer) {
            item.completed = checkNotNull(delays[i]) <= elapsed || item.ready()
            item.completed
        } else ready(i)
    }
}

private class Timer(val host: Host, private val duration: ULong) : Pollable {
    private val start = host.now(1)
    var completed = false
    fun delay(): ULong = if (completed) 0uL else remaining(duration, host.now(1) - start)
    override suspend fun ready() = delay() == 0uL
    override suspend fun block() {
        if (!ready()) host.services.sleep(delay())
        completed = true
    }
}
