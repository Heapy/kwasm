package io.heapy.kwasm.optimizing

import io.heapy.kwasm.*
import io.heapy.kwasm.benchmarks.study.sampleAllocations
import io.heapy.kwasm.benchmarks.study.studyBytes
import io.heapy.kwasm.benchmarks.study.withStudyGuest
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.*
import io.heapy.kwasm.optimizing.generated.*
import io.heapy.kwasm.snapshot.KwasmSnapshot
import kotlin.time.measureTimedValue
import kotlinx.coroutines.*

private fun registers(
    module: Module, site: CompilationSite, mode: ManagedCalls, canonical: Boolean, report: ((Int) -> Unit)? = null,
): CompiledModule {
    val generator = ManagedRegisterGenerator(mode, canonical)
    val result = KwasmCompiler(module, generator).compileModule(sites = listOf(site))
    check(result.refusals.isEmpty()) { result.refusals }
    report?.invoke((result.regions.getValue(site) as Compilation.Emitted<*>).bytes)
    return CompiledModule(result.id, result.emitted)
}

internal fun installation(policy: String, diagnostic: Boolean): ((Module, Store) -> Unit)? {
    if (policy == "vm" || policy == "take-0") return null
    if (policy.startsWith("take-") || policy.startsWith("fixed-")) return selection(policy, diagnostic)
    if (policy.startsWith("park-")) return { module, store ->
        val code = if (policy == "park-reg") registers(module, checkNotNull(trainedLoop), ManagedCalls.Inline, true)
        else combined(policy)
        check(store.installCompiledModule(module, code, code.id.spec))
    }
    if (policy == "folded") return { _, store -> store.enableFoldedPlanPages() }
    if (policy == "indexed" || policy == "access") return { _, store ->
        store.enableIndexedAccess(stores = policy == "access")
    }
    if (policy == "terminal") return { _, store -> store.enableTerminalExits() }
    val parts = policy.split('+')
    if (parts.first().substringBefore('-') in setOf("edge", "typed", "layout", "outer", "recursive")) {
        require(parts.drop(1).all { it in setOf("all", "terminal") })
        var cached: CompiledModule? = null
        return { module, store ->
            if ("terminal" in parts) store.enableTerminalExits()
            val reused = cached != null
            var programBytes = 0
            fun artifact(): CompiledModule = cached ?: when (parts.first().substringBefore('-')) {
                "typed", "recursive" -> combined(parts.first())
                "outer" -> if (parts.first() == "outer-reg") {
                    registers(module, CompilationSite(checkNotNull(trainedLoop).function), ManagedCalls.Inline, false) {
                        programBytes = it
                    }
                } else combined(parts.first())
                "layout" -> layoutCalls(parts.first().removePrefix("layout-"), "all" in parts)
                else -> edgeCalls(parts.first().removePrefix("edge-"), "all" in parts)
            }.also { cached = it }
            fun bind(code: CompiledModule) {
                check(store.installCompiledModule(module, code, code.id.spec))
            }
            if (!diagnostic) bind(artifact()) else {
                val (code, lookup) = measureTimedValue { artifact() }
                val time = measureTimedValue { bind(code) }.duration
                println("INSTALL\t$policy\t$reused\t${lookup.inWholeNanoseconds}\t${time.inWholeNanoseconds}\t$programBytes")
            }
        }
    }
    val host = policy.substringBefore('-')
    require(host == "aot" || host == "reg") { "unknown policy $policy" }
    val mode = ManagedCalls.entries.single { it.name.lowercase() == policy.substringAfter('-') }
    val site = requireNotNull(trainedLoop) { "build with kwasm.optimizingInput and kwasm.optimizingTrace" }
    var cache: CompiledModule? = null
    return { module, store ->
        var programBytes = 0
        fun artifact(): CompiledModule {
            cache?.let { return it }
            val code = if (host == "aot") compiled(mode) else registers(module, site, mode, false) { programBytes = it }
            cache = code
            return code
        }
        fun bind(code: CompiledModule) {
            check(store.installCompiledModule(module, code, code.id.spec)) { "different module, ABI or execution policy" }
        }
        if (!diagnostic) bind(artifact()) else {
            val reused = cache != null
            val (code, generate) = measureTimedValue { artifact() }
            val duration = measureTimedValue { bind(code) }.duration
            println("INSTALL\t$policy\t$reused\t${generate.inWholeNanoseconds}\t${duration.inWholeNanoseconds}\t$programBytes")
        }
    }
}

/** Snapshot a paid loop label or an unpaid typed call. A fresh VM is the only allowed receiver. */
internal fun transfer(args: Array<String>): Unit = runBlocking {
    val child = args[0] == "child"
    val module = Module.decode(if (child) childBytes else imageBytes)
    val expected = if (child) listOf(Value.I32(77), Value.I64(21), Value.I32(4)) else listOf(Value.I32(1))
    val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 10_000)
    val store = Store(config)
    try {
        if (args[1] == "restore") {
            val guest = KwasmSnapshot.restore(args[2].hexToByteArray(), module, store)
            val result = guest.resume()
            check(store.compiledStats() == null && result == expected)
            println("RESUMED\t${store.fuel}")
            return@runBlocking
        }
        val code = when (args[1]) {
            "inline" -> ChildInline.artifact
            "shared" -> ChildShared.artifact
            "aot" -> ImageLoop.artifact
            "reg" -> registers(module, imageLoop, ManagedCalls.Inline, true)
            else -> error("unknown image producer")
        }
        check(store.installCompiledModule(module, code, code.id.spec))
        store.enableRegionProfiling(module)
        val guest = Instance.instantiate(store, module)
        lateinit var handle: PauseHandle
        var n = 0
        val hook: () -> Unit = { if (++n == 2) handle = store.requestPause() }
        when (args[2]) {
            "call" -> store.observeCompiledCalls(hook)
            "backedge" -> store.observeCompiledBackedges(hook)
            else -> error("unknown poll")
        }
        withTimeout(15_000) {
            val task = async(start = CoroutineStart.UNDISPATCHED) {
                if (child) guest.invoke("nested", listOf(Value.I32(4)))
                else guest.invoke("compare", listOf(0, 1, 97, 4).map { Value.I32(it) })
            }
            check(!task.isCompleted) { "missing compiled checkpoint" }
            store.awaitSnapshotCapturable()
            check(n == 2)
            handle.awaitPaused()
            val stats = checkNotNull(store.compiledStats())
            if (child) {
                val nested = checkNotNull(stats.procedures)
                check(nested.entries == 1L && nested.exits == 1L && nested.paid > 0)
            } else {
                val managed = checkNotNull(stats.managed)
                check(managed.inlined > 0 && managed.retained == 0)
            }
            val bytes = KwasmSnapshot.capture(guest)
            handle.resume()
            check(task.await() == expected)
            println("IMAGE\t${store.fuel}\t${bytes.toHexString()}")
        }
    } finally {
        store.cancel()
    }
}

/** A failed epoch check invalidates the observation. It never counts as zero. */
internal fun allocations(args: Array<String>): Unit = runBlocking {
    val policy = args[1]
    val name = args[2]
    val warmups = args[3].toInt()
    val samples = args[4].toInt()
    val calls = args[5].toInt()
    suspend fun measure(probes: Map<Int, suspend () -> Long>) {
        val results = probes.mapValues { it.value() }
        repeat(warmups) { for ((width, run) in probes) check(run() == results.getValue(width)) }
        val widths = probes.keys.toList()
        repeat(samples) { i ->
            for (width in if (i % 2 == 0) widths else widths.asReversed()) {
                val run = probes.getValue(width)
                val result = results.getValue(width)
                val control = sampleAllocations {}
                val measured = sampleAllocations { repeat(calls) { check(run() == result) } }
                println("ALLOC\t$width\t$calls\t$result\t$control\t$measured")
            }
        }
    }
    if (name == "managed" || name == "numeric") {
        val module = Module.decode(allocationBytes)
        val store = Store()
        try {
            val code = when (policy) {
                "reg-inline" -> registers(module, CompilationSite(1), ManagedCalls.Inline, false)
                "aot-inline" -> if (name == "managed") ReadProbe.artifact else NumericProbe.artifact
                "indexed" -> { store.enableIndexedAccess(); null }
                "vm" -> null
                else -> error("unknown allocation policy")
            }
            if (code != null) check(store.installCompiledModule(module, code, code.id.spec))
            val guest = Instance.instantiate(store, module)
            measure(listOf(1, 16, 8192).associateWith { width ->
                val input = listOf(Value.I32(width))
                suspend {
                    val value = guest.invoke(name, input).single() as Value.I32
                    check(value.v == width * 7)
                    value.v.toLong()
                }
            })
            val live = store.gcHeapStats().liveBytes
            check(live == 0L)
            println("HEAP\t$live")
            if (code != null) check(store.compiledStats()!!.backedges > 8190)
        } finally {
            store.cancel()
        }
    } else {
        val module = Module.decode(studyBytes(name))
        withStudyGuest(name, module, StoreConfig(), installation(policy, false)) { store, run ->
            measure(mapOf(0 to run))
            println("HEAP\t${store.gcHeapStats().liveBytes}")
        }
    }
}
