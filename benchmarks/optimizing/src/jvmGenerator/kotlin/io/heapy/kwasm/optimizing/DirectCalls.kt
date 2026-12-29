package io.heapy.kwasm.optimizing

import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.*
import java.io.File
import kotlin.time.measureTimedValue

/** Two independent call edges, chosen by dynamic count after eligibility and code-size checks. */
internal fun directCalls(input: Pair<File, File>?, prefix: String): Map<String, String> {
    val files = mutableMapOf<String, String>()
    val table = StringBuilder()
    var primary = ""
    if (input != null) {
        val module = Module.decode(input.first.readBytes())
        val counts = loopCalls(training(module, input.second), "16")
        val compiler = KwasmCompiler(module, KotlinGenerator(procedures = ProcedureMode.Shared, terminalExits = true))
        val ranked = counts.entries.filter { (edge, _) ->
            val (site, fn) = edge
            val result = compiler.compileRegion(site.function, site.path)
            result is Compilation.Emitted && result.output.procedure?.layout?.function == fn
        }.groupBy { (edge, _) -> edge.first.function to edge.second }
            .values.sortedByDescending { calls -> calls.sumOf { it.value } }.take(2)
        require(ranked.isNotEmpty()) { "no eligible direct edge" }
        val sites = mutableListOf<CompilationSite>()
        for ((index, group) in ranked.withIndex()) {
            val child = group.first().key.second
            sites += group.map { it.key.first }
            sites += CompilationSite(child)
            if (index == 0) primary = sites.map { it.function }.distinct().joinToString()
            println("EDGE rank=$index child=$child count=${group.sumOf { it.value }} loops=${group.map { it.key.first }}")
        }
        val emitted = mutableMapOf<String, List<KotlinRegion>>()
        for ((label, mode, budget) in listOf(
            Triple("dispatch", ProcedureMode.Dispatch, 256),
            Triple("shared", ProcedureMode.Shared, 256),
            Triple("inline", ProcedureMode.Inline, 256),
            Triple("small", ProcedureMode.Inline, 64),
            Triple("fallback", ProcedureMode.InlineOrShared, 64),
        )) {
            val generator = KotlinGenerator(procedures = mode, inlineBudget = budget, terminalExits = true)
            val (result, elapsed) = measureTimedValue { KwasmCompiler(module, generator).compileModule(sites = sites) }
            check(result.refusals.isEmpty()) { result.refusals }
            // Avoid counting identical emitted methods twice in the linked study image.
            fun code(regions: List<KotlinRegion>) = regions.map { it.source to it.procedure?.source }
            val methods = result.emitted
            val same = emitted.entries.firstOrNull { code(it.value) == code(methods) }?.key
            val name = prefix + (same ?: label).replaceFirstChar(Char::uppercaseChar)
            val sources = result.kotlinSources(PACKAGE, name)
            if (same == null) {
                files += sources
                emitted[label] = methods
            }
            println("EDGES policy=$label alias=$name methods=${methods.size} ns=${elapsed.inWholeNanoseconds} " +
                "source=${sources.values.sumOf { it.length }} " +
                "helpers=${methods.mapNotNull { it.procedure?.layout?.function }}")
            table.appendLine("        \"$label\" -> $name.artifact")
        }
    }
    files["${prefix}Calls.kt"] = """
        package $PACKAGE

        import io.heapy.kwasm.CompiledModule

        internal fun ${prefix.lowercase()}Calls(label: String, all: Boolean): CompiledModule {
            val full: CompiledModule = when (label) {
                $table
                else -> error("no direct-call profile for " + label)
            }
            val selected = intArrayOf($primary)
            return if (all) full else CompiledModule(full.id, full.regions.filter { it.layout.function in selected })
        }
    """.trimIndent()
    return files
}
