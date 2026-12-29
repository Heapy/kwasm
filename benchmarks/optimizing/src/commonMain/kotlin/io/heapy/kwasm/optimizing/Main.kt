package io.heapy.kwasm.optimizing

import io.heapy.kwasm.*
import io.heapy.kwasm.benchmarks.prepareChasmGuest
import io.heapy.kwasm.benchmarks.study.runRegisterStudy
import io.heapy.kwasm.benchmarks.study.studyBytes
import io.heapy.kwasm.benchmarks.study.withStudyGuest
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.compiler.*
import kotlin.time.TimeSource
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.coroutines.*

private fun row(vararg fields: Any?) = println(fields.joinToString("\t") {
    it?.toString()?.replace('\t', ' ')?.replace('\n', ' ')?.replace('\r', ' ') ?: "-"
})

private fun List<Int>.address(): String = joinToString(".").ifEmpty { "-" }
private fun RegionId.address(): String = "$function/" + path.address()

private fun report(module: Module, profile: RegionProfile) {
    val names = module.nameSection?.functionNames.orEmpty()
    val issues = mutableListOf<CompilationIssue>()
    val compiler = KwasmCompiler(module, KotlinGenerator()) { issues.add(it) }
    row("PROFILE", profile.moduleSha256, profile.overflowEvents, profile.overflowPaid)
    for (stats in profile.regions.sortedByDescending { it.paid }) {
        val id = stats.region
        val address = id.address()
        row("REGION", address, stats.tier, stats.entries, stats.completed, stats.paid, stats.noPlan, stats.refused,
            stats.exits.values.sum(), stats.lengths.entries.joinToString(",") { "${it.key}=${it.value}" }, names[id.function])
        for ((point, count) in stats.exits) {
            row("EXIT", address, point.body.address(), point.pc, point.opcode, count)
        }
        if (stats.tier == RegionTier.Source) {
            issues.clear()
            compiler.compileRegion(id.function, id.path)
            issues.singleOrNull()?.let { issue ->
                row("REFUSAL", address, issue.stage, issue.reason, issue.at.path.address(),
                    issue.at.pc, issue.at.opcode, issue.at.operation)
            }
        }
    }
    for (site in profile.calls.sortedByDescending { it.targets.values.sum() }) {
        val point = site.point
        if (site.checks > 0) row("GUARD", point.body.address(), point.pc, point.opcode, site.checks,
            site.misses.entries.joinToString(",") { "${it.key}=${it.value}" })
        for ((target, count) in site.targets) row("CALL", point.body.address(), point.pc, point.opcode,
            target.function, target.sameInstance, count, site.overflow, target.function?.let { names[it] })
    }
}

private suspend fun sample(
    store: Store, module: Module, milliseconds: Int, run: suspend () -> Long,
) = coroutineScope {
    val expected = run()
    val sampler = store.enableRegionSampling(module)
    val tick = launch(Dispatchers.Default) {
        while (isActive) {
            delay(1)
            sampler.request()
        }
    }
    var runs = 0
    val start = TimeSource.Monotonic.markNow()
    try {
        do {
            check(run() == expected)
            runs++
        } while (start.elapsedNow().inWholeMilliseconds < milliseconds)
    } finally {
        tick.cancelAndJoin()
    }
    val samples = store.regionSamples()!!
    val names = module.nameSection?.functionNames.orEmpty()
    row("SAMPLES", samples.total, samples.overflow, runs, expected)
    for ((id, count) in samples.inclusive.entries.sortedByDescending { it.value }) {
        row("CPU", id.address(), samples.self[id] ?: 0L, count, names[id.function])
    }
}

private fun chasm(args: Array<String>) {
    val name = args[1]
    val bytes = studyBytes(name)
    val warmups = args[2].toInt()
    val samples = args[3].toInt()
    val count = args[4].toInt()
    require(args[5] == "fixed" && count > 0)
    val placements = if (args.getOrNull(6) == "trace") mutableListOf<List<Int>>() else null
    val (run, setup) = measureTimedValue {
        when (name) {
            "coremark", "fib", "plugin" -> prepareChasmGuest(name, bytes)
            else -> prepareChasmWasi(name, bytes, placements)
        }
    }
    val (expected, first) = measureTimedValue { run() }
    println("CHASM name=$name bytes=${bytes.size} result=$expected " +
        "setupNs=${setup.inWholeNanoseconds} coldNs=${first.inWholeNanoseconds}")
    if (placements != null) println("PLACEMENTS $placements")
    repeat(warmups + samples) { index ->
        val elapsed = measureTime { repeat(count) { check(run() == expected) } }
        if (index >= warmups) println("SAMPLE count=$count elapsedNs=${elapsed.inWholeNanoseconds}")
    }
}

/** source, tier and sample are independent processes. The vm path never enables the observers. */
public fun main(args: Array<String>) {
    val mode = args[0]
    if (mode.startsWith("train-")) return policyStudy(args)
    if (mode == "stack") return checkRecursiveCalls()
    if (mode == "chasm") return chasm(args)
    if (mode == "extensions") return runRegisterStudy(
        args.drop(1).toTypedArray(), features = ModuleFeatures(compactImports = true, customPageSizes = true),
    )
    if (mode == "extensions-all") return runRegisterStudy(
        args.drop(1).toTypedArray(), features = ModuleFeatures(
            wideArithmetic = true, compactImports = true, customPageSizes = true, stackSwitching = true,
            customDescriptors = true, threads = true, relaxedDeadCodeValidation = true, halfPrecision = true,
            roundingVariants = true, multibyteArrayAccess = true, acquireReleaseAtomics = true,
        ),
    )
    if (mode == "no-checkpoints") {
        val probe = args.drop(1).toTypedArray()
        require(probe[4] == "fixed")
        probe[4] = mode
        return runRegisterStudy(probe)
    }
    if (mode == "image" || mode == "child") return transfer(args)
    if (mode == "alloc") return allocations(args)
    val diagnostic = mode == "source" || mode == "sample" || mode == "tier" || mode.startsWith("tier-")
    val install = installation(if (diagnostic) mode.substringAfter("tier-", "vm") else mode, diagnostic)
    if (!diagnostic) return runRegisterStudy(args.drop(1).toTypedArray(), install = install)
    val name = args[1]
    val module = Module.decode(studyBytes(name))
    val config = StoreConfig(
        fuelEnabled = mode != "sample", initialFuel = Long.MAX_VALUE,
        instructionCosts = if (mode == "source") InstructionCostTable { 1L } else null,
    )
    row("MODULE", name, module.encodedSha256().toHexString(), mode)
    runBlocking {
        val placements = if (name == "scroll" && mode != "sample") mutableListOf<String>() else null
        val observe: ((List<Value>) -> Unit)? = placements?.let { output ->
            { args -> output += args.joinToString(",") { (it as Value.I32).v.toString() } }
        }
        withStudyGuest(name, module, config, install, observe) { store, run ->
            if (mode == "sample") {
                sample(store, module, args.getOrNull(2)?.toInt() ?: 5000, run)
            } else {
                var warm: Long? = null
                repeat(args.getOrNull(2)?.toInt() ?: 0) { warm = run() }
                placements?.clear()
                store.enableRegionProfiling(module, maxSites = 65_536, maxTargets = 32)
                val before = store.fuel
                val result = run()
                if (warm != null) check(warm == result)
                val spent = before - store.fuel
                val stats = store.regionProfile()!!
                val assigned = stats.regions.sumOf { it.paid } + stats.overflowPaid
                row("RESULT", spent, assigned, result)
                if (mode == "source") check(assigned == spent) { "unbalanced source work $assigned of $spent" }
                else check(assigned <= spent) { "overlap $assigned of $spent" }
                store.compiledStats()?.procedures?.let {
                    row("PROCEDURE", it.entries, it.exits, it.paid, it.slots)
                }
                store.compiledStats()?.managed?.let {
                    row("MANAGED", it.operations, it.readMisses, it.checks, it.targetMisses, it.inlined, it.retained)
                    check(it.retained == 0)
                }
                placements?.let {
                    check(it.size == 119)
                    for ((i, args) in it.withIndex()) row("PLACE", i, args)
                }
                val plans = store.codeCacheStats()
                row("CACHE", plans.plannedBodies, plans.overflowBodies, plans.registerCodeBytes, plans.registerSiteBytes)
                report(module, stats)
            }
        }
    }
}
