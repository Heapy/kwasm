package io.heapy.kwasm.compiler

import io.heapy.kwasm.Instance
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.WasmInstantiationException
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.ScalarFlow
import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue
import io.heapy.kwasm.ir.scalarFlow
import io.heapy.kwasm.snapshot.KwasmSnapshot

private const val MAX_STATIC_MEMORY_BYTES = 64 * 1024

@InternalKwasmApi
public class StaticCompilation internal constructor(
    public val uncovered: List<String>,
    public val sources: Map<String, String> = emptyMap(),
)

/**
 * Prove every instruction in a closed guest before constructing its initial state.
 * The generated host is synchronous. Every invocation is a bounded, trap-free leaf.
 */
@InternalKwasmApi
public fun Module.compileStatic(codeBudgetBytes: Int = Int.MAX_VALUE): StaticCompilation {
    require(codeBudgetBytes >= 0)
    val missing = mutableListOf<String>()
    for ((i, _) in imports.withIndex()) missing += "import $i (host binding)"
    if (startFunction != null) missing += "start function $startFunction"
    if (tables.isNotEmpty() || elementSegments.isNotEmpty()) missing += "tables or element segments"
    if (tags.isNotEmpty()) missing += "exception tags"
    if (functions.size > 128 || exports.size > 128 || globals.size > 128) missing += "static registry size"
    for ((i, global) in globals.withIndex()) {
        if (global.type.type != ValType.I32 && global.type.type != ValType.I64) missing += "global $i (non-integer)"
    }
    for ((i, export) in exports.withIndex()) {
        if (export.desc !is ExportDesc.Function || export.name.length > 1024) missing += "export $i (static interface)"
    }
    val memory = memories.singleOrNull()?.type
    val length = when {
        memories.isEmpty() -> 0L
        memory == null || memory.limits.indexType != IndexType.I32 || memory.limits.shared ||
            memory.limits.min > MAX_STATIC_MEMORY_BYTES.toULong() / memory.pageSize -> {
            missing += "memory (expected one unshared wasm32 memory of at most 64 KiB)"
            0L
        }
        else -> (memory.limits.min * memory.pageSize).toLong()
    }
    val plans = mutableListOf<StaticLeaf>()
    for (i in functions.indices) {
        val index = i + importedFunctionCount
        val flow = scalarFlow(index)
        val problem = when {
            flow == null -> "UnsupportedBody"
            GeneratorTypes.Integers.unsupported(flow) != null -> "UnsupportedType"
            flow.signature.params.size > 32 || flow.signature.results.size > 1 || flow.cost > 256 -> "static method size"
            flow.blocks.size != 1 || flow.blocks.single().instructions.lastOrNull()?.op != SsaOp.Return -> "control flow"
            else -> null
        }
        if (problem != null) {
            missing += "function $index ($problem)"
            continue
        }
        val constants = mutableMapOf<SsaValue, Long>()
        val addresses = mutableMapOf<SsaInstruction, Int>()
        for (row in checkNotNull(flow).blocks.single().instructions) {
            if (row.op == SsaOp.Load || row.op == SsaOp.Store) {
                val base = row.inputs.first()
                val bits = if (base.name == 0) base.literal else constants[base]
                val address = bits?.toUInt()?.toLong()?.plus(row.immediate)
                if (address == null || address < 0 || address > length - row.accessWidth) {
                    missing += "function $index pc ${row.position.pc} (unproven memory access)"
                } else addresses[row] = address.toInt()
            } else if (row.recovery != null) {
                missing += "function $index pc ${row.position.pc} (${row.op} can exit)"
            } else constant(row, constants)?.let { constants[row.outputs.single()] = it }
        }
        plans += StaticLeaf(flow, addresses)
    }
    if (missing.isNotEmpty()) return StaticCompilation(missing)

    val store = Store(StoreConfig(canonicalizeNaNs = true))
    val bases = IntArray(memories.size)
    val offsets = IntArray(globals.size)
    val image = try {
        KwasmSnapshot.captureIntegerImage(Instance.instantiate(store, this), bases, offsets)
    } catch (failure: WasmInstantiationException) {
        return StaticCompilation(listOf("initialization (${failure.message})"))
    } finally {
        store.cancel()
    }
    // Keep the generated initializer within a single JVM method, including passive data.
    if (image.size > 1024 * 1024) return StaticCompilation(listOf("initial image exceeds 1 MiB"))
    var remaining = codeBudgetBytes
    val methods = plans.map { leaf ->
        val method = leaf.method(bases.firstOrNull() ?: 0, offsets)
        if (method.length > remaining) missing += "function ${leaf.flow.functionIndex} (Budget)"
        else remaining -= method.length
        method
    }
    if (missing.isNotEmpty()) return StaticCompilation(missing)
    val source = staticSource(image, methods)
    return StaticCompilation(emptyList(), mapOf("KwasmAot.kt" to source))
}

private class StaticLeaf(val flow: ScalarFlow, val addresses: Map<SsaInstruction, Int>) {
    fun method(memory: Int, globals: IntArray): String = buildString {
        val body = flow.blocks.single()
        val params = flow.signature.params.mapIndexed { i, t -> "p$i: ${t.kotlin}" }.joinToString()
        val type = flow.signature.results.singleOrNull()?.kotlin ?: "Unit"
        appendLine("    public fun function${flow.functionIndex}($params): $type {")
        val names = mutableMapOf<SsaValue, String>()
        fun ref(value: SsaValue) = if (value.name == 0) value.ref else names.getValue(value)
        for (p in body.parameters) {
            names[p] = if (p.slot < flow.signature.params.size) "p${p.slot}" else literal(0, p.type)
        }
        for ((i, row) in body.instructions.withIndex()) {
            val value = row.inputs.lastOrNull()
            val rhs = when (row.op) {
                SsaOp.GlobalRead -> {
                    val offset = globals[row.immediate.toInt()]
                    if (row.outputs.single().type.wide) "load64($offset)" else "load32($offset)"
                }
                SsaOp.GlobalWrite, SsaOp.Store -> {
                    val address = if (row.op == SsaOp.Store) memory + addresses.getValue(row)
                    else globals[row.immediate.toInt()]
                    val operand = checkNotNull(value)
                    val width = if (row.op == SsaOp.Store) row.accessWidth else if (operand.type.wide) 8 else 4
                    val valueBits = ref(operand) + if (operand.type.wide) "" else ".toLong()"
                    appendLine("        write($address, $width, $valueBits)")
                    continue
                }
                SsaOp.Load -> row.load((memory + addresses.getValue(row)).toString(), receiver = "")
                SsaOp.Return -> {
                    if (value != null) appendLine("        return ${ref(value)}")
                    continue
                }
                else -> row.expression(names)
            }
            appendLine("        val t$i = $rhs")
            names[row.outputs.single()] = "t$i"
        }
        appendLine("    }")
    }
}

private val ValType.kotlin: String get() = if (wide) "Long" else "Int"

private fun Module.staticSource(image: ByteArray, methods: List<String>): String = buildString {
    appendLine("// Generated by kwasm-compiler $KOTLIN_GENERATOR_VERSION. One instance owns one idle image.")
    appendLine("@file:Suppress(\"UNUSED_PARAMETER\", \"UNUSED_VARIABLE\", \"INTEGER_OVERFLOW\")")
    appendLine("package io.heapy.kwasm.generated")
    appendLine("public class KwasmAot {")
    appendLine("    public companion object {")
    appendLine("        public const val moduleSha256: String = \"${encodedSha256().toHexString()}\"")
    appendLine("    }")
    appendLine("    private val image = ByteArray(${image.size}).also {")
    // Split constant-pool strings, omitting zero-filled memory.
    for (start in image.indices step 4096) {
        val chunk = image.copyOfRange(start, minOf(start + 4096, image.size))
        val first = chunk.indexOfFirst { it != 0.toByte() }
        if (first < 0) continue
        val hex = chunk.toHexString(first, 1 + chunk.indexOfLast { it != 0.toByte() })
        appendLine("        \"$hex\".hexToByteArray().copyInto(it, ${start + first})")
    }
    appendLine("    }")
    appendLine("    public fun snapshot(): ByteArray = image.copyOf()")
    appendLine("    private fun load8(p: Int) = image[p].toInt() and 255")
    appendLine("    private fun load16(p: Int) = load8(p) or (load8(p + 1) shl 8)")
    appendLine("    private fun load32(p: Int) = load16(p) or (load16(p + 2) shl 16)")
    appendLine("    private fun load64(p: Int) = load32(p).toUInt().toLong() or (load32(p + 4).toLong() shl 32)")
    appendLine("    private fun write(p: Int, width: Int, bits: Long) {")
    appendLine("        repeat(width) { image[p + it] = (bits ushr (8 * it)).toByte() }")
    appendLine("    }")
    for (method in methods) appendLine(method)
    appendLine("    public fun invoke(name: String, vararg args: Long): LongArray = when (name.encodeToByteArray().toHexString()) {")
    for (export in exports) {
        val index = (export.desc as ExportDesc.Function).index
        val type = functionType(index)
        val params = type.params.mapIndexed { i, t -> "args[$i]" + if (t.wide) "" else ".toInt()" }.joinToString()
        appendLine("        \"${export.name.encodeToByteArray().toHexString()}\" -> {")
        appendLine("            require(args.size == ${type.params.size})")
        val call = "function$index($params)"
        if (type.results.isEmpty()) {
            appendLine("            $call")
            appendLine("            longArrayOf()")
        } else {
            val result = call + if (type.results.single().wide) "" else ".toLong()"
            appendLine("            longArrayOf($result)")
        }
        appendLine("        }")
    }
    appendLine("        else -> error(\"unknown static export\")")
    appendLine("    }")
    appendLine("}")
}
