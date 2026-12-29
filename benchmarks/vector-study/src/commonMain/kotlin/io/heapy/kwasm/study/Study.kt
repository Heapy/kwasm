package io.heapy.kwasm.study

import io.heapy.kwasm.Instance
import io.heapy.kwasm.Store
import io.heapy.kwasm.Value
import io.heapy.kwasm.benchmarks.study.AUDIO_BYTES
import io.heapy.kwasm.benchmarks.study.audioModule
import io.heapy.kwasm.benchmarks.study.audioResult
import io.heapy.kwasm.benchmarks.study.sample
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorSignalPoll
import io.heapy.kwasm.wat.WatComposer
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.coroutines.runBlocking

private fun Instance.initialize() {
    val memory = memories.single()
    for (p in 0 until AUDIO_BYTES step 4) {
        memory.storeI32(p.toLong(), sample(p, 0))
        memory.storeI32(p.toLong() + AUDIO_BYTES, sample(p, 1))
    }
}

private fun Instance.verify(operation: String) {
    val memory = memories.single()
    for (p in 0 until AUDIO_BYTES step 4) {
        check(memory.loadI32(2L * AUDIO_BYTES + p) == audioResult(p, operation))
    }
}

private suspend fun Instance.mix(expected: Int) {
    check((invoke("mix").single() as Value.I32).v == expected)
}

/** Keep counters and allocation diagnostics off the timed path. */
private suspend fun probe(module: Module, name: String, operation: String, compiler: CachedBackend<*, *>?) {
    val expected = audioResult(AUDIO_BYTES - 4, operation)
    val store = Store()
    store.enableProfiling(traceVectorMemory = true)
    val pins = Pins()
    compiler?.pins = pins
    compiler?.install(store)
    val guest = Instance.instantiate(store, module)
    try {
        guest.initialize()
        guest.mix(expected)
        guest.verify(operation)
        compiler?.pins = null
        val stats = checkNotNull(store.executionProfile())
        check(stats.functions == 1L && stats.backedges == AUDIO_BYTES / 16L - 1)
        val accesses = when (operation) {
            "copy" -> 2
            "fill" -> 1
            else -> 3
        }
        check(stats.vectorBytes == accesses.toLong() * AUDIO_BYTES)
        check(stats.registerEntries == 1L && stats.interpreterExits == 0L)
        val details = "probe=$name operation=$operation hash=${module.encodedSha256().toHexString()} " +
            "invocations=${stats.operations + stats.loops} entries=${stats.registerEntries} " +
            "exits=${stats.interpreterExits} checks=${stats.rangeChecks} pins=${pins.guest} flags=${pins.flag} foreign=${pins.foreignCalls} " +
            "backedges=${stats.backedges} processed=${stats.vectorBytes} iterations=${stats.iterations}"
        if (compiler == null) {
            println(details)
            return
        }
        check(compiler.compiled == 1)
        val memory = guest.memories.single().borrowBytes()
        val leaf = compiler.single
        val poll = object : VectorSignalPoll {
            override val pending = false
            override val interrupt = (compiler as? LoopBackend)?.interrupt()
            override fun advance() = true
        }
        fun run(count: Int) {
            if (compiler is Backend) {
                val single = leaf as VectorKernel
                for (i in 0 until count) single.run(memory, i * 16 and (AUDIO_BYTES - 1))
            } else {
                val loop = leaf as VectorLoopKernel
                var remaining = count
                while (remaining > 0) {
                    val n = minOf(remaining, AUDIO_BYTES / 16)
                    check(loop.run(memory, 0, n * 16, poll) == n * 16)
                    remaining -= n
                }
            }
        }
        run(500_000)
        lateinit var control: ByteArray
        val calibration = allocatedBytes { control = ByteArray(65_536) }
        check(calibration >= control.size) { "allocation counter missed a 64 KiB array" }
        val counts = listOf(0, 100_000, 1_000_000)
        val bytes = counts.map { count -> List(3) { allocatedBytes { run(count) } }.min() }
        guest.verify(operation)
        println("$details calibration=$calibration calls=${counts.joinToString(",")} bytes=${bytes.joinToString(",")}")
    } finally {
        store.cancel()
    }
}

private suspend fun runTrial(
    module: Module, name: String, operation: String, compiler: CachedBackend<*, *>?,
    count: Int, warmups: Int, samples: Int, decodeNs: Long, createNs: Long,
) {
    val expected = audioResult(AUDIO_BYTES - 4, operation)
    val store = Store()
    try {
        val install = measureTime {
            if (name == "profile") store.enableProfiling()
            compiler?.install(store)
        }
        val (guest, link) = measureTimedValue { Instance.instantiate(store, module) }
        guest.initialize()
        val cold = measureTime { guest.mix(expected) }
        guest.verify(operation)
        val times = LongArray(samples)
        for (i in -warmups until samples) {
            val ns = measureTime { repeat(count) { guest.mix(expected) } }.inWholeNanoseconds
            if (i >= 0) times[i] = ns
            guest.verify(operation)
        }
        val stats = store.codeCacheStats()
        val calls = 1L + (warmups + samples).toLong() * count
        check(store.registerEntries == calls && store.registerExits == 0L)
        if (name == "profile") {
            val counters = checkNotNull(store.executionProfile())
            check(counters.functions == calls && counters.backedges == calls * (AUDIO_BYTES / 16 - 1))
            check(counters.rangeChecks == 0L && counters.vectorBytes == 0L)
        }
        val other = Store()
        val reuse = try {
            if (name == "profile") other.enableProfiling()
            compiler?.install(other)
            val second = Instance.instantiate(other, module)
            second.initialize()
            val first = measureTime { second.mix(expected) }
            second.verify(operation)
            if (compiler != null) check(compiler.compiled == 1 && compiler.hits == 1)
            first
        } finally {
            other.cancel()
        }
        println("mode=$name operation=$operation hash=${module.encodedSha256().toHexString()} " +
            "count=$count decode=$decodeNs link=${link.inWholeNanoseconds} " +
            "install=${createNs + install.inWholeNanoseconds} " +
            "cold=${cold.inWholeNanoseconds} compile=${compiler?.nanos ?: 0} generated=${compiler?.bytes ?: 0} " +
            "reuse=${reuse.inWholeNanoseconds} hits=${compiler?.hits ?: 0} code=${stats.registerCodeBytes} maps=${stats.registerSiteBytes} " +
            "bindings=${stats.registerKernelBytes} scratch=${stats.registerScratchBytes} entries=${store.registerEntries} exits=${store.registerExits} " +
            "times=${times.joinToString(",")}")
    } finally {
        store.cancel()
    }
}

fun main(args: Array<String>): Unit = runBlocking {
    val modes = listOf("vm", "scalar", "profile") + platformBackends() + loopModes()
    if (args.firstOrNull() == "list") {
        println(modes.joinToString(" "))
        return@runBlocking
    }
    val name = args[0]
    require(name in modes)
    val diagnostic = args[1] == "probe"
    val operation = args.getOrNull(if (diagnostic) 2 else 4) ?: "add"
    val bytes = WatComposer.compose(audioModule(true, operation))
    val (module, decode) = measureTimedValue { Module.decode(bytes) }
    val (compiler, create) = measureTimedValue {
        when (name) {
            "vm", "profile" -> null
            in loopModes() -> loopBackend(name)
            else -> backend(name)
        }
    }
    try {
        if (diagnostic) probe(module, name, operation, compiler)
        else {
            val count = args[1].toInt()
            val warmups = args[2].toInt()
            val samples = args[3].toInt()
            require(count > 0 && warmups >= 0 && samples > 0)
            runTrial(module, name, operation, compiler, count, warmups, samples, decode.inWholeNanoseconds, create.inWholeNanoseconds)
        }
    } finally {
        compiler?.close()
    }
}
