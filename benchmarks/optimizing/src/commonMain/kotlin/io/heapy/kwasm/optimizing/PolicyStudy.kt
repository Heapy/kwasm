package io.heapy.kwasm.optimizing

import io.heapy.kwasm.*
import io.heapy.kwasm.benchmarks.study.studyBytes
import io.heapy.kwasm.benchmarks.study.withStudyGuest
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.*
import io.heapy.kwasm.optimizing.generated.fixedSites
import io.heapy.kwasm.optimizing.generated.trainingPool
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.coroutines.runBlocking

internal class TrialSite(
    val site: CompilationSite, val bytes: Int, val closed: Boolean, val kind: String, val load: () -> CompiledModule,
)

internal class FixedSites(val sites: List<CompilationSite>, val load: () -> CompiledModule)

internal expect fun bytecode(module: Module, sites: List<CompilationSite>): CompiledModule

private fun List<TrialSite>.assemble(mask: Int): CompiledModule {
    require(mask in 1 until (1 shl size))
    val code = filterIndexed { index, _ -> mask and (1 shl index) != 0 }.map { it.load() }
    val id = code.first().id
    check(code.all { it.id == id })
    return CompiledModule(id, code.map { it.regions.single() })
}

internal fun selection(policy: String, diagnostic: Boolean): (Module, Store) -> Unit {
    var cache: CompiledModule? = null
    fun load(module: Module): CompiledModule {
        cache?.let { return it }
        val digest = module.encodedSha256().toHexString()
        return when (policy) {
            "fixed-aot" -> fixedSites(digest).load()
            "fixed-class" -> bytecode(module, fixedSites(digest).sites)
            else -> trainingPool(digest).assemble(policy.removePrefix("take-").toInt())
        }.also { cache = it }
    }
    fun bind(module: Module, store: Store, code: CompiledModule) {
        check(store.installCompiledModule(module, code, code.id.spec))
    }
    return { module, store ->
        if (diagnostic) {
            val reused = cache != null
            val (code, lookup) = measureTimedValue { load(module) }
            val time = measureTime { bind(module, store, code) }
            println("INSTALL\t$policy\t$reused\t${lookup.inWholeNanoseconds}\t${time.inWholeNanoseconds}\t0")
        } else bind(module, store, load(module))
    }
}

private suspend fun observe(name: String, module: Module, sites: List<TrialSite>) {
    var expected: Long? = null
    var fuel: Long? = null
    suspend fun record(stepped: Boolean): RegionProfile {
        val config = StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE,
            listener = if (stepped) StepInterpreter else null)
        val install = if (stepped) null else selection("take-${(1 shl sites.size) - 1}", false)
        return withStudyGuest(name, module, config, install) { store, run ->
            val warm = run()
            if (stepped) expected = warm
            store.enableRegionProfiling(module, maxSites = 65_536, maxTargets = 32)
            val before = store.fuel
            check(run() == expected && warm == expected)
            val spent = before - store.fuel
            if (stepped) {
                fuel = spent
                print(store.exportCompilationProfile(module))
            } else check(spent == fuel)
            store.regionProfile()!!.also {
                val assigned = it.regions.sumOf { r -> r.paid }
                check(if (stepped) assigned == spent else assigned <= spent)
            }
        }
    }
    val profile = CompilationProfile.fromRegions(record(true), record(false))
    val encoded = profile.encode()
    check(CompilationProfile.parse(encoded, module).encode() == encoded)
    println("INPUT $name $expected $fuel")
    for ((index, item) in sites.withIndex()) {
        val (fn, path) = item.site
        println("SITE $index $fn/${path.joinToString(".")} ${item.bytes} ${item.closed} ${item.kind}")
    }
    print(encoded)
}

/** The training clock is kept out of the replay and the coverage runs. */
private suspend fun calibrate(
    name: String, module: Module, sites: List<TrialSite>, reverse: Boolean, repetitions: Int, operations: Int,
) {
    val config = StoreConfig()
    val order = if (reverse) sites.indices.reversed().toList() else sites.indices.toList()
    val masks = (order.map { 1 shl it } + ((1 shl sites.size) - 1)).distinct()
    withStudyGuest(name, module, config) { _, baseline ->
        val expected = baseline()
        repeat(5) { check(baseline() == expected) }
        suspend fun measure(run: suspend () -> Long): Long =
            measureTime { repeat(operations) { check(run() == expected) } }.inWholeNanoseconds
        for (mask in masks) {
            val (code, lookup) = measureTimedValue { sites.assemble(mask) }
            var bind = 0L
            val install: (Module, Store) -> Unit = { m, store ->
                bind = measureTime { check(store.installCompiledModule(m, code, code.id.spec)) }.inWholeNanoseconds
            }
            withStudyGuest(name, module, config, install) { store, candidate ->
                repeat(4) { check(candidate() == expected) }
                val entries = store.compiledStats()!!.entries
                repeat(repetitions) { n ->
                    val baseFirst = (n % 2 == 0) != reverse
                    val a = measure(if (baseFirst) baseline else candidate)
                    val b = measure(if (baseFirst) candidate else baseline)
                    println("PAIR $mask $operations ${if (baseFirst) a else b} ${if (baseFirst) b else a}")
                }
                val hits = store.compiledStats()!!.entries - entries
                println("COST $mask ${lookup.inWholeNanoseconds} $bind $hits $expected")
            }
        }
    }
}

private fun choose(digest: String, sites: List<TrialSite>, budget: Int) {
    val (dispatch, shared) = readln().split(' ')
    val costs = sites.map { site ->
        val numbers = readln().split(' ')
        require(numbers.size == 8)
        val (work, entry, direct, typed, branch) = numbers.map { it.toDouble() }
        val rates = RegionRates(work, entry, direct, typed, branch, numbers[5].toDouble())
        RegionCandidate(site.site, site.bytes, site.closed, rates, numbers[6].toLong(), numbers[7].toLong())
    }
    val frequency = CompilationProfile.parse(readln().replace('|', '\n'))
    val profile = CompilationProfile.parse(generateSequence(::readlnOrNull).joinToString("\n"))
    for ((strategy, policy) in listOf(
        "frequency" to SelectionPolicy.Frequency, "closed" to SelectionPolicy.Closed,
        "entries" to SelectionPolicy.Frequency, "cold" to SelectionPolicy.Savings, "savings" to SelectionPolicy.Savings,
    )) {
        val index = if (strategy == "entries") profile else frequency
        val choice = profile.selectRegions(digest, costs, policy, budget, if (strategy == "cold") 1 else 32,
            frequency = index, dispatchNs = dispatch.toDouble(), sharedPrepareNs = shared.toLong())
        val mask = sites.indices.filter { sites[it].site in choice.sites }.sumOf { 1 shl it }
        println("PICK $strategy $mask ${choice.bytes} ${choice.savedPerCallNs} ${choice.startupNs}")
    }
}

internal fun policyStudy(args: Array<String>): Unit = runBlocking {
    val name = args[1]
    val module = Module.decode(studyBytes(name))
    val (sites, shared) = measureTimedValue { trainingPool(module.encodedSha256().toHexString()) }
    require(sites.isNotEmpty())
    when (args[0]) {
        "train-trace" -> observe(name, module, sites)
        "train-time" -> {
            println("SHARED ${shared.inWholeNanoseconds}")
            calibrate(name, module, sites, args[2].toBooleanStrict(), args[3].toInt(), args[4].toInt())
        }
        "train-pick" -> choose(module.encodedSha256().toHexString(), sites, args[2].toInt())
        else -> error("unknown training command")
    }
}
