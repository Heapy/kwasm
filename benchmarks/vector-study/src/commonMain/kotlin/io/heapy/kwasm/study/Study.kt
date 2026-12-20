package io.heapy.kwasm.study

import io.heapy.kwasm.Instance
import io.heapy.kwasm.Store
import io.heapy.kwasm.Value
import io.heapy.kwasm.benchmarks.study.AUDIO_BYTES
import io.heapy.kwasm.benchmarks.study.audioModule
import io.heapy.kwasm.benchmarks.study.sample
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.VectorCompiler
import io.heapy.kwasm.ir.VectorKernel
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

private fun Instance.verify() {
    val memory = memories.single()
    for (p in 0 until AUDIO_BYTES step 4) {
        check(memory.loadI32(2L * AUDIO_BYTES + p) == sample(p, 0) + sample(p, 1))
    }
}

private suspend fun Instance.mix() {
    val p = AUDIO_BYTES - 4
    check((invoke("mix").single() as Value.I32).v == sample(p, 0) + sample(p, 1))
}

/** Keep counters and allocation diagnostics off the timed path. */
private suspend fun probe(module: Module, compiler: Backend) {
    val store = Store()
    var invocations = 0
    lateinit var leaf: VectorKernel
    store.installVectorCompiler(VectorCompiler { spec ->
        leaf = checkNotNull(compiler.compile(spec))
        VectorKernel { bytes, p ->
            invocations++
            leaf.run(bytes, p)
        }
    })
    val guest = Instance.instantiate(store, module)
    try {
        guest.initialize()
        guest.mix()
        check(invocations == AUDIO_BYTES / 16 && compiler.compiled == 1)
        check(store.registerEntries == 1L && store.registerExits == 0L)
        guest.verify()
        val memory = guest.memories.single().borrowBytes()
        fun run(count: Int) {
            for (i in 0 until count) leaf.run(memory, i * 16 and (AUDIO_BYTES - 1))
        }
        run(500_000)
        // Confirm that the counter sees a known escaping allocation before trusting a zero.
        lateinit var control: ByteArray
        val calibration = allocatedBytes { control = ByteArray(65_536) }
        check(calibration >= control.size) { "allocation counter missed a 64 KiB array" }
        val counts = listOf(0, 100_000, 1_000_000)
        val bytes = counts.map { count -> List(3) { allocatedBytes { run(count) } }.min() }
        guest.verify()
        println("probe=${compiler.name} invocations=$invocations entries=${store.registerEntries} " +
            "exits=${store.registerExits} calibration=$calibration calls=${counts.joinToString(",")} bytes=${bytes.joinToString(",")}")
    } finally {
        store.cancel()
    }
}

private suspend fun runTrial(
    module: Module, compiler: Backend?, count: Int, warmups: Int, samples: Int, decodeNs: Long,
) {
    val store = Store()
    if (compiler != null) store.installVectorCompiler(compiler)
    try {
        val (guest, link) = measureTimedValue { Instance.instantiate(store, module) }
        guest.initialize()
        val cold = measureTime { guest.mix() }
        guest.verify()
        val times = LongArray(samples)
        for (i in -warmups until samples) {
            val ns = measureTime { repeat(count) { guest.mix() } }.inWholeNanoseconds
            if (i >= 0) times[i] = ns
            guest.verify()
        }
        val stats = store.codeCacheStats()
        check(store.registerEntries == 1L + (warmups + samples).toLong() * count && store.registerExits == 0L)
        if (compiler != null) {
            val other = Store()
            try {
                other.installVectorCompiler(compiler)
                val second = Instance.instantiate(other, module)
                second.initialize()
                second.mix()
                second.verify()
                check(compiler.compiled == 1 && compiler.hits == 1)
            } finally {
                other.cancel()
            }
        }
        println("mode=${compiler?.name ?: "vm"} count=$count decode=$decodeNs link=${link.inWholeNanoseconds} " +
            "cold=${cold.inWholeNanoseconds} compile=${compiler?.nanos ?: 0} generated=${compiler?.bytes ?: 0} " +
            "hits=${compiler?.hits ?: 0} code=${stats.registerCodeBytes} maps=${stats.registerSiteBytes} " +
            "scratch=${stats.registerScratchBytes} entries=${store.registerEntries} exits=${store.registerExits} " +
            "times=${times.joinToString(",")}")
    } finally {
        store.cancel()
    }
}

fun main(args: Array<String>): Unit = runBlocking {
    val modes = listOf("vm", "scalar") + platformBackends()
    if (args.firstOrNull() == "list") {
        println(modes.joinToString(" "))
        return@runBlocking
    }
    val name = args[0]
    require(name in modes)
    val bytes = WatComposer.compose(audioModule(true))
    val (module, decode) = measureTimedValue { Module.decode(bytes) }
    val compiler = if (name == "vm") null else backend(name)
    try {
        if (args[1] == "probe") probe(module, checkNotNull(compiler))
        else {
            val count = args[1].toInt()
            val warmups = args[2].toInt()
            val samples = args[3].toInt()
            require(count > 0 && warmups >= 0 && samples > 0)
            runTrial(module, compiler, count, warmups, samples, decode.inWholeNanoseconds)
        }
    } finally {
        compiler?.close()
    }
}
