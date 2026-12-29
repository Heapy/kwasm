package io.heapy.kwasm.study

import io.heapy.kwasm.binary.ByteReader
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.WasmDecodeException
import io.heapy.kwasm.compiler.CompilationSite

private data class Priority(val index: Int, val compile: UInt, val optimize: UInt?)

/** Only the study generator consumes this optional section. An unusable list has no effect. */
internal fun Module.priorities(): List<CompilationSite>? {
    val section = customSections.singleOrNull { it.name == "metadata.code.compilation_priority" } ?: return null
    val input = ByteReader(section.bytes)
    val seen = mutableSetOf<Int>()
    val entries = mutableListOf<Priority>()
    try {
        repeat(input.readSize("functions", functions.size)) {
            val index = input.readSize("function", importedFunctionCount + functions.lastIndex)
            if (index < importedFunctionCount || !seen.add(index)) return null
            if (input.readU32() != 1u || input.readU32() != 0u) return null
            val hint = input.readReader(input.readSize("priority", input.remaining))
            val compile = hint.readU32()
            val optimize = if (hint.isEof()) null else hint.readU32()
            if (optimize != 127u) entries.add(Priority(index, compile, optimize))
        }
    } catch (_: WasmDecodeException) {
        return null
    }
    if (!input.isEof() || seen.isEmpty()) return null
    // Treat missing functions as cold. Compilation order breaks ties between hotness buckets.
    entries.sortWith(compareBy({ it.optimize ?: UInt.MAX_VALUE }, { it.compile }, { it.index }))
    return entries.map { CompilationSite(it.index) }
}
