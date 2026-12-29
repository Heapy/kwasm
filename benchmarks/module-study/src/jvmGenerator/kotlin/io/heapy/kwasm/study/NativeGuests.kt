package io.heapy.kwasm.study

import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.*
import java.io.File
import kotlin.time.measureTimedValue

internal class NativeGuests(private val target: String, private val policies: Set<String>) {
    private val sources = mutableMapOf<String, String>()
    private val kernels = mutableMapOf<String, String>()
    private val symbols = mutableListOf<String>()
    private val registrations = mutableListOf<String>()

    fun add(index: Int, name: String, module: Module, budget: Int, canonicalizeNaNs: Boolean) {
        for (policy in policies) {
            val backend = when (policy) {
                "c" -> NativeBackend.C
                "llvm" -> NativeBackend.LLVM
                else -> continue
            }
            val registry = "Native${backend.name}$index"
            val (description, elapsed) = measureTimedValue {
                val generator = NativeGenerator(backend, target, canonicalizeNaNs)
                val compiler = KwasmCompiler(module, generator)
                val compiled = compiler.compileModule(codeBudgetBytes = budget, sites = module.loopSites())
                val emitted = compiled.emitted
                val suffix = if (backend == NativeBackend.C) "c" else "ll"
                sources += compiled.nativeSources("io.heapy.kwasm.study", registry, symbols.size)
                // Keep one table slot per binding, even when two inputs alias the same module.
                for (kernel in emitted) {
                    kernels["${kernel.symbol}.$suffix"] = kernel.source
                    symbols += kernel.symbol
                }
                "${emitted.size}/${compiled.regions.size} bytes=${emitted.sumOf { it.source.length.toLong() }} " +
                    "sha256=${compiler.id.moduleSha256} ${compiled.refusals}"
            }
            println("GENERATED guest=$name policy=$policy ns=${elapsed.inWholeNanoseconds} regions=$description")
            registrations += "    \"$policy/$name\" -> $registry.install(s, m)"
        }
    }

    fun write(registry: File, output: File) {
        val dynamic = "clang" in policies || "patch" in policies
        sources["NativeRegistry.kt"] = buildString {
            appendLine("package io.heapy.kwasm.study")
            appendLine("import io.heapy.kwasm.Store")
            appendLine("import io.heapy.kwasm.binary.Module")
            appendLine("internal actual fun finishPlatform(report: Boolean) = " + if (dynamic) "finishNativeJit(report)" else "Unit")
            appendLine("internal fun installNative(policy: String, name: String, m: Module, s: Store): Boolean {")
            if (dynamic) {
                appendLine("    if (policy == \"patch\" || policy == \"clang\") return installNativeJit(policy, m, s, \"$target\")")
            }
            appendLine("    return when (policy + \"/\" + name) {")
            for (line in registrations) appendLine("    $line")
            appendLine("        else -> false")
            appendLine("    }")
            appendLine("}")
        }
        kernels["registry.c"] = buildString {
            appendLine("#include \"bridge.h\"")
            for (symbol in symbols) appendLine("extern kw_entry $symbol;")
            appendLine("void *kw_static(int index) {")
            if (symbols.isNotEmpty()) {
                appendLine("    static struct kw_image table[] = {")
                for (symbol in symbols) appendLine("        {.entry = $symbol},")
                appendLine("    };")
                appendLine("    if ((unsigned)index < ${symbols.size}u) return &table[index];")
            }
            appendLine("    return 0;")
            appendLine("}")
        }
        writeSources(registry, sources)
        writeSources(output, kernels)
    }
}
