package io.heapy.kwasm.optimizing

import io.heapy.kwasm.ManagedCalls
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.*
import java.io.File

private fun CompilationSite.literal() = "CompilationSite($function, listOf(${path.joinToString()}))"

private fun Module.trialInputs(trace: File): List<List<String>> {
    val rows = trace.resolveSibling("tier.tsv").readLines().map { it.split('\t') }
    val digest = encodedSha256().toHexString()
    require(rows.single { it[0] == "PROFILE" } == listOf("PROFILE", digest, "0", "0"))
    require(rows.single { it[0] == "MODULE" }[3] == "tier")
    return rows.filter { it[0] == "REGION" && it[2] == "Register" && it[5].toLong() > 0 }
        .sortedByDescending { it[5].toLong() }
}

/** Select by exclusive work. Avoid competing roots and keep method objects lazy and independent. */
internal fun portfolios(inputs: Map<String, Pair<File, File>>): Map<String, String> {
    val files = mutableMapOf<String, String>()
    val table = StringBuilder()
    val fixed = StringBuilder()
    for ((label, pair) in inputs) {
        val (input, trace) = pair
        val prefix = label.replaceFirstChar(Char::uppercaseChar)
        val module = Module.decode(input.readBytes())
        val digest = module.encodedSha256().toHexString()
        val registers = module.trialInputs(trace).map { location(it[1]) }
        val loops = training(module, trace).filter { it[0] == "REGION" && it[5].toLong() > 0 }
            .sortedByDescending { it[5].toLong() }.map { location(it[1]) }.filter { it.path.isNotEmpty() }
        val ancestors = loops.flatMap { site -> (1 until site.path.size).map {
            site.copy(path = site.path.take(it))
        } }.toSet()
        val engine = KwasmCompiler(module, KotlinGenerator(references = ManagedCalls.Inline))
        val closed = KwasmCompiler(module, KotlinGenerator(
            references = ManagedCalls.Inline, modulePasses = ModulePasses.None.copy(loopsOnly = true),
        ))
        table.appendLine("    \"$digest\" -> listOf(")
        var count = 0
        for (site in loops) {
            if (site in ancestors) continue
            val result = engine.compileModule(sites = listOf(site))
            val code = result.regions.getValue(site) as? Compilation.Emitted ?: continue
            if (code.bytes > 32_768) continue
            val strict = closed.compileRegion(site.function, site.path) is Compilation.Emitted
            val name = "Pool$prefix$count"
            val kind = when {
                code.output.layout.managed != null -> "managed"
                registers.any { it.function == site.function && site.path.take(it.path.size) == it.path } -> "register"
                else -> "scalar"
            }
            files += result.kotlinSources(PACKAGE, name)
            table.appendLine("        TrialSite(${site.literal()}, ${code.bytes}, $strict, \"$kind\") { $name.artifact },")
            println("TRIAL module=$label id=$count site=$site bytes=${code.bytes} closed=$strict kind=$kind")
            if (++count == 12) break
        }
        table.appendLine("    )")
        if (label == "layout") continue

        val aot = KwasmCompiler(module, KotlinGenerator(passes = LoopPasses.None))
        val jvm = KwasmCompiler(module, JvmGenerator())
        val sites = registers.filter { site ->
            jvm.compileRegion(site.function, site.path) is Compilation.Emitted &&
                aot.compileRegion(site.function, site.path) is Compilation.Emitted
        }.take(3)
        check(sites.isNotEmpty())
        val result = aot.compileModule(sites = sites)
        val name = "Fixed$prefix"
        files += result.kotlinSources(PACKAGE, name)
        val bytecode = jvm.compileModule(sites = sites)
        check(bytecode.refusals.isEmpty() && bytecode.emitted.size == sites.size)
        val classBytes = bytecode.emitted.sumOf { it.bytes.size }
        println("FIXED module=$label id=$name sha256=$digest classes=${sites.size} bytes=$classBytes sites=$sites")
        fixed.appendLine("    \"$digest\" -> FixedSites(listOf(${sites.joinToString { it.literal() }})) { $name.artifact }")
    }
    files["Portfolio.kt"] = """
        package $PACKAGE

        import io.heapy.kwasm.compiler.CompilationSite
        import io.heapy.kwasm.optimizing.FixedSites
        import io.heapy.kwasm.optimizing.TrialSite

        internal fun trainingPool(digest: String): List<TrialSite> = when (digest) {
            $table
            else -> error("no training data for " + digest)
        }

        internal fun fixedSites(digest: String): FixedSites = when (digest) {
            $fixed
            else -> error("no fixed sites for " + digest)
        }
    """.trimIndent()
    return files
}
