package io.heapy.kwasm.benchmarks.threads

import io.heapy.kwasm.*
import io.heapy.kwasm.benchmarks.PlatformBinary
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ValType
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal val memoryType = MemoryType(Limits(4u, 4u, shared = true))
internal val spawnType = FuncType(listOf(ValType.I32), listOf(ValType.I32))
private const val START_BUDGET = 524288L
internal const val ENTRY = "wasi_thread_start"

internal class Trial(
    val count: Int,
    val iterations: Int,
    val quantum: Int,
    val expected: Int,
    val mode: String,
) {
    val pause = mode == "stop"
    val config = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = Long.MAX_VALUE,
        listener = if (mode == "step") StepInterpreter else null,
    )

    fun arguments() = listOf(Value.I32(count), Value.I32(iterations))

    fun checkResult(result: List<Value>?, workers: Int) {
        check(workers == count && result == listOf(Value.I32(expected))) {
            "workers=$workers result=$result expected=$expected"
        }
    }

    fun store(worker: Boolean = false): Store {
        val selected = if (pause && worker) config.copy(
            initialFuel = START_BUDGET, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
        ) else config
        return Store(selected).also { if (mode == "trace") it.enableProfiling() }
    }
}

internal data class Result(
    val work: Long, val stop: Long = 0, val register: Long = 0, val exits: Long = 0,
)

internal fun Store.result(stop: Long = 0): Result {
    val profile = executionProfile()
    return Result(Long.MAX_VALUE - fuel, stop, profile?.registerEntries ?: 0, profile?.interpreterExits ?: 0)
}

/** A child is an instance with a fresh stack and globals. Its module start must finish first. */
private class Worker(val instance: Instance, val args: List<Value>, val init: Int?)

private suspend fun Trial.cooperative(module: Module): Result = coroutineScope {
    val store = store(worker = true)
    try {
        val memory = MemoryInstance(memoryType)
        lateinit var group: GuestThreads
        val children = mutableListOf<Worker>()
        lateinit var imports: ResolvedImports
        val spawn = HostImport(spawnType) { args ->
            val tid = Value.I32(children.size + 1)
            check(tid.v <= count)
            val child = Instance(store, module, imports)
            children += Worker(child, listOf(tid, args.single()), module.startFunction?.let { group.start(child, it) })
            listOf(tid)
        }
        imports = ResolvedImports(functions = listOf(spawn), memories = listOf(memory))
        val parent = Instance(store, module, imports)
        parent.runStart()
        group = GuestThreads(store, quantum = quantum)
        val root = group.start(parent, "run", arguments())
        // The guest spawns all its children before joining any of them.
        val startup = if (pause) withTimeout(10_000) { group.run() } else group.run()
        check(startup == ThreadProgress.Deadlocked && children.size == count)
        if (pause) check(store.fuel > 0) { "start ran out of fuel" }
        val childIds = children.map { worker ->
            if (worker.init != null) check(group.takeResult(worker.init)?.isEmpty() == true)
            group.start(worker.instance, ENTRY, worker.args)
        }
        val timer = if (pause) async(Dispatchers.Default) {
            stop(listOf(store))
        } else null
        check(group.run() == ThreadProgress.Complete)
        for (id in childIds) check(group.takeResult(id)?.isEmpty() == true)
        checkResult(group.takeResult(root), children.size)
        store.result(timer?.await() ?: 0L)
    } finally {
        store.cancel()
    }
}

/** Measure request through the last acknowledgement in a separate run. */
internal suspend fun stop(stores: List<Store>, checkParked: () -> Unit = {}): Long {
    // Start the probe only when every executor has done real guest work.
    withTimeout(10_000) {
        for (store in stores) store.status.first { it == StoreStatus.WaitingForFuel }
        for (store in stores) store.addFuel(Long.MAX_VALUE - START_BUDGET)
        for (store in stores) store.status.first { it != StoreStatus.WaitingForFuel }
    }
    check(stores.all { it.status.value == StoreStatus.Running }) { "premature finish: ${stores.map { it.status.value }}" }
    val started = TimeSource.Monotonic.markNow()
    val handles = stores.map { it.requestPause() }
    try {
        withTimeout(10_000) {
            for (handle in handles) handle.awaitPaused()
            for (store in stores) store.awaitSnapshotCapturable()
        }
        val elapsed = started.elapsedNow().inWholeNanoseconds
        checkParked()
        return elapsed
    } finally {
        for (handle in handles) handle.resume()
    }
}

internal expect suspend fun allocations(body: suspend () -> Unit): Long?

public fun main(args: Array<String>): Unit = runBlocking {
    val bytes = PlatformBinary.read(args[0])
    val backend = args[1]
    val warmups = args[2].toInt()
    val samples = args[3].toInt()
    val mode = args[4]
    val request = Trial(args[5].toInt(), args[6].toInt(), args[7].toInt(), args[8].toInt(), mode)
    val (module, decode) = measureTimedValue { Module.decode(bytes, features = ModuleFeatures(threads = true)) }
    suspend fun run(): Result = when (backend) {
        "cooperative" -> request.cooperative(module)
        "parallel" -> request.parallel(module)
        else -> error(backend)
    }
    val (first, clock) = measureTimedValue { run() }
    val warm = LongArray(warmups) { measureTimedValue { run() }.duration.inWholeNanoseconds }
    val paid = LongArray(samples)
    val values = LongArray(samples) { i ->
        when (mode) {
            "alloc" -> {
                val blank = allocations {}
                val bytesUsed = allocations { paid[i] = run().work }
                if (blank == null || bytesUsed == null) -1 else bytesUsed - blank
            }
            "time", "step", "trace", "stop" -> {
                val (trial, elapsed) = measureTimedValue { run() }
                paid[i] = trial.work
                if (request.pause) trial.stop else elapsed.inWholeNanoseconds
            }
            else -> error(mode)
        }
    }
    check(paid.all { it > 0 } && (mode != "trace" || first.register > 0))
    println("backend=$backend mode=$mode check=${request.expected} count=${request.count} " +
        "iterations=${request.iterations} quantum=${request.quantum} decode=${decode.inWholeNanoseconds} " +
        "first=${clock.inWholeNanoseconds} register=${first.register} exits=${first.exits} paid=${first.work} " +
        "warm=${warm.joinToString(",")} values=${values.joinToString(",")} work=${paid.joinToString(",")}")
}
