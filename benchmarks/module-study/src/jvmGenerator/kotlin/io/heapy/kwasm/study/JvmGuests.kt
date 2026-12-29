package io.heapy.kwasm.study

import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.JvmGenerator
import io.heapy.kwasm.compiler.KwasmCompiler
import io.heapy.kwasm.compiler.jvmArtifact
import java.io.File
import kotlin.time.measureTimedValue

internal class JvmGuests {
    private val sources = mutableMapOf<String, String>()
    private val classes = mutableMapOf<String, ByteArray>()
    private val registrations = mutableListOf<String>()

    fun add(index: Int, name: String, module: Module, budget: Int, canonicalizeNaNs: Boolean) {
        val registry = "Bytecode$index"
        val (description, elapsed) = measureTimedValue {
            val generator = JvmGenerator(canonicalizeNaNs = canonicalizeNaNs)
            val result = KwasmCompiler(module, generator).compileModule(codeBudgetBytes = budget)
            val artifact = result.jvmArtifact("io.heapy.kwasm.study", registry)
            sources += artifact.sources
            classes += artifact.classes
            "${result.emitted.size}/${result.regions.size} bytes=${artifact.classes.values.sumOf { it.size }} " +
                "sha256=${result.id.moduleSha256} ${result.refusals}"
        }
        println("GENERATED guest=$name policy=class ns=${elapsed.inWholeNanoseconds} functions=$description")
        registrations += "    \"class/$name\" -> $registry.install(s, m)"
    }

    fun write(registry: File, output: File, jit: Boolean) {
        sources["JvmRegistry.kt"] = buildString {
            appendLine("package io.heapy.kwasm.study")
            appendLine("import io.heapy.kwasm.Store")
            appendLine("import io.heapy.kwasm.binary.Module")
            appendLine("internal actual fun finishPlatform(report: Boolean) = " + if (jit) "finishJit(report)" else "Unit")
            appendLine("internal actual fun installPlatform(policy: String, name: String, m: Module, s: Store): Boolean {")
            if (jit) {
                appendLine("    if (policy == \"jit\") return installJit(m, s)")
                appendLine("    if (policy == \"jit-closed\") return installJit(m, s, closed = true)")
            }
            appendLine("    return when (policy + \"/\" + name) {")
            for (line in registrations) appendLine("    $line")
            appendLine("        else -> false")
            appendLine("    }")
            appendLine("}")
        }
        writeSources(registry, sources)
        output.mkdirs()
        for (file in output.walkBottomUp()) {
            if (file.isFile && file.relativeTo(output).invariantSeparatorsPath !in classes) check(file.delete())
        }
        for ((key, bytes) in classes) {
            val file = output.resolve(key)
            file.parentFile.mkdirs()
            if (!file.exists() || !file.readBytes().contentEquals(bytes)) file.writeBytes(bytes)
        }
    }
}
