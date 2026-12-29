package io.heapy.kwasm.optimizing

import io.heapy.kwasm.ManagedCalls
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.*
import io.heapy.kwasm.wat.WatComposer
import java.io.File
import kotlin.time.measureTimedValue

internal const val PACKAGE = "io.heapy.kwasm.optimizing.generated"

internal fun location(address: String) = CompilationSite(address.substringBefore('/').toInt(),
    address.substringAfter('/').takeUnless { it == "-" }?.split('.')?.map(String::toInt).orEmpty())

internal fun training(module: Module, log: File): List<List<String>> {
    val lines = log.useLines { it.map { line -> line.split('\t') }.toList() }
    val input = lines.single { it[0] == "MODULE" }
    val digest = module.encodedSha256().toHexString()
    require(input[2] == digest && input[3] == "source")
    require(lines.single { it[0] == "PROFILE" } == listOf("PROFILE", digest, "0", "0"))
    val regions = lines.filter { it[0] == "REGION" }
    val result = lines.single { it[0] == "RESULT" }
    require(result[1] == result[2] && result[1].toLong() == regions.sumOf { it[5].toLong() })
    return lines
}

/** Charge calls to their innermost active loop, including nested non-loop controls. */
internal fun loopCalls(lines: List<List<String>>, opcode: String): Map<Pair<CompilationSite, Int>, Long> {
    val loops = lines.filter { it[0] == "REGION" }.map { location(it[1]) }.filter { it.path.isNotEmpty() }.toSet()
    val counts = mutableMapOf<Pair<CompilationSite, Int>, Long>()
    for (line in lines) {
        if (line[0] != "CALL" || line[3] != opcode || line[5] != "true") continue
        val point = location(line[1])
        for (size in point.path.size downTo 1) {
            val owner = point.copy(path = point.path.take(size))
            if (owner in loops) {
                val key = owner to line[4].toInt()
                counts[key] = (counts[key] ?: 0L) + line[6].toLong()
                break
            }
        }
    }
    return counts
}

private fun select(module: Module, log: File): CompilationSite {
    val counts = loopCalls(training(module, log), "20").entries.groupBy { it.key.first }
        .mapValues { (_, calls) -> calls.sumOf { it.value } }
    val registers = KwasmCompiler(module, ManagedRegisterGenerator(ManagedCalls.Inline))
    val kotlin = KwasmCompiler(module, KotlinGenerator(references = ManagedCalls.Inline))
    for (site in counts.keys.sortedByDescending { counts[it] }) {
        val reg = registers.compileRegion(site.function, site.path)
        if (reg is Compilation.Emitted && kotlin.compileRegion(site.function, site.path) is Compilation.Emitted) {
            println("SELECTED site=$site calls=${counts[site]} registerBytes=${reg.bytes}")
            return site
        }
    }
    error("no common region with local typed calls")
}

internal fun main(args: Array<String>) {
    val folder = File(args[0]).apply { mkdirs() }
    val fixture = WatComposer.compose(File(args[1]).readText())
    val files = mutableMapOf<String, String>()
    val table = StringBuilder()
    fun emit(module: Module, site: CompilationSite, name: String, mode: ManagedCalls, checked: Boolean) {
        val generator = KotlinGenerator(canonicalizeNaNs = checked, references = mode)
        val (compilation, elapsed) = measureTimedValue {
            KwasmCompiler(module, generator).compileModule(sites = listOf(site))
        }
        check(compilation.refusals.isEmpty()) { "$site ${compilation.refusals}" }
        val sources = compilation.kotlinSources(PACKAGE, name)
        files += sources
        println("REGION name=$name mode=$mode function=${site.function} path=${site.path.joinToString(".")} " +
            "code=${compilation.emitted.single().source.length} source=${sources.values.sumOf { it.length }} " +
            "ns=${elapsed.inWholeNanoseconds}")
    }
    val fixtureModule = Module.decode(fixture)
    val loops = mutableListOf<CompilationSite>()
    fixtureModule.visitLoops { fn, path -> if (path != null) loops += CompilationSite(fn, path) }
    val probe = loops.first()
    emit(fixtureModule, probe, "ImageLoop", ManagedCalls.Inline, true)
    val allocation = WatComposer.compose(File(args[2]).readText())
    val allocationModule = Module.decode(allocation)
    emit(allocationModule, CompilationSite(1), "ReadProbe", ManagedCalls.Inline, false)
    emit(allocationModule, CompilationSite(2), "NumericProbe", ManagedCalls.Dispatch, false)
    val nested = WatComposer.compose("""
        (module
          (global (mut i32) (i32.const 0))
          (func (param i32 i64) (result i64)
            loop
              global.get 0 i32.const 1 i32.add global.set 0
              local.get 1 i64.const 3 i64.add local.set 1
              local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0
            end
            local.get 1)
          (func (export "nested") (param i32) (result i32 i64 i32)
            i32.const 77 local.get 0 i64.const 9 call 0 global.get 0))
    """.trimIndent())
    for (mode in listOf(ProcedureMode.Inline, ProcedureMode.Shared)) {
        val compiler = KwasmCompiler(Module.decode(nested), KotlinGenerator(canonicalizeNaNs = true, procedures = mode))
        val image = compiler.compileModule(sites = listOf(CompilationSite(1)))
        check(image.emitted.single().procedure != null)
        files += image.kotlinSources(PACKAGE, "Child$mode")
    }
    var trained = ""
    val inputs = args.drop(6).chunked(3).associate { it[0] to (File(it[1]) to File(it[2])) }
    files += directCalls(inputs["direct"], "Edge")
    files += directCalls(inputs["layout"], "Layout")
    files += portfolios(if (args[3].toBooleanStrict()) inputs else emptyMap())
    val typed = inputs["typed"]
    val combined = StringBuilder()
    if (args[5] != "-") {
        val module = Module.decode(File(args[5]).readBytes())
        val compiler = KwasmCompiler(module, KotlinGenerator(procedures = ProcedureMode.Shared))
        val image = compiler.compileModule()
        check(image.refusals.isEmpty() && image.emitted.single().procedure == null)
        files += image.kotlinSources(PACKAGE, "Recursive")
        combined.appendLine("    \"recursive\" -> Recursive.artifact")
    }
    if (typed != null) {
        val module = Module.decode(typed.first.readBytes())
        val site = select(module, typed.second)
        trained = "CompilationSite(${site.function}, listOf(${site.path.joinToString()}))"
        emit(module, site, "Resumable", ManagedCalls.Inline, true)
        combined.appendLine("    \"park-aot\" -> Resumable.artifact")
        fun linked(target: CompilationSite, link: ProcedureMode, enclosing: Boolean) {
            val compiler = KwasmCompiler(module, KotlinGenerator(references = ManagedCalls.Inline, procedures = link))
            val compilation = compiler.compileModule(sites = listOf(target))
            check(compilation.refusals.isEmpty()) { "$target ${compilation.refusals}" }
            val region = compilation.emitted.single()
            val nested = region.procedure ?: return
            if (!enclosing && link == ProcedureMode.Shared) {
                val checked = KotlinGenerator(canonicalizeNaNs = true, references = ManagedCalls.Inline, procedures = link)
                val code = KwasmCompiler(module, checked).compileModule(sites = listOf(site))
                check(code.emitted.single().procedure != null)
                files += code.kotlinSources(PACKAGE, "ResumableChild")
                combined.appendLine("    \"park-shared\" -> ResumableChild.artifact")
            }
            val name = if (enclosing) "Enclosing$link" else "Combined$link"
            val sources = compilation.kotlinSources(PACKAGE, name)
            files += sources
            println("COMBINED name=$name child=${nested.layout.function} source=${sources.values.sumOf { it.length }}")
            val policy = if (enclosing) "outer" else "typed"
            combined.appendLine("    \"$policy-${link.name.lowercase()}\" -> $name.artifact")
        }
        val links = listOf(ProcedureMode.Shared, ProcedureMode.Inline)
        for (link in links) linked(site, link, false)
        if (args[4].toBooleanStrict()) {
            // Compare precisely this loop and its parent. Never substitute another site on refusal.
            val body = CompilationSite(site.function)
            val compiler = KwasmCompiler(module, ManagedRegisterGenerator(ManagedCalls.Inline)) { println(it) }
            val reg = compiler.compileFunction(body.function)
            check(reg is Compilation.Emitted) { "$body $reg" }
            println("ENCLOSING site=$body registerBytes=${reg.bytes}")
            emit(module, body, "EnclosingDispatch", ManagedCalls.Inline, false)
            combined.appendLine("    \"outer-dispatch\" -> EnclosingDispatch.artifact")
            for (link in links) linked(body, link, true)
        }
        for (mode in ManagedCalls.entries) {
            val name = "Selected$mode"
            emit(module, site, name, mode, false)
            table.appendLine("    ManagedCalls.$mode -> $name.artifact")
        }
    }
    files["Training.kt"] = """
        package $PACKAGE

        import io.heapy.kwasm.*
        import io.heapy.kwasm.compiler.CompilationSite

        internal fun combined(name: String): CompiledModule = when (name) {
            $combined
            else -> error("no typed direct edge for " + name)
        }
        internal val allocationBytes get() = "${allocation.toHexString()}".hexToByteArray()
        internal val childBytes get() = "${nested.toHexString()}".hexToByteArray()
        internal val imageBytes get() = "${fixture.toHexString()}".hexToByteArray()
        internal val imageLoop = CompilationSite(${probe.function}, listOf(${probe.path.joinToString()}))
        internal val trainedLoop: CompilationSite? = ${trained.ifEmpty { "null" }}
        internal fun compiled(mode: ManagedCalls): CompiledModule = ${if (table.isEmpty()) "error(\"no training data\")" else "when (mode) {\n$table}"}
    """.trimIndent()
    folder.listFiles()?.filter { it.extension == "kt" && it.name !in files }?.forEach { check(it.delete()) }
    for ((name, source) in files) folder.resolve(name).writeText(source)
}
