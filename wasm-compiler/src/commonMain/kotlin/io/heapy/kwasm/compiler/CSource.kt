package io.heapy.kwasm.compiler

import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue

private val SsaValue.c: String get() = if (name == 0) "${literal.toUInt()}u" else "v$slot"

private fun SsaInstruction.cExpression(): String {
    if (op == SsaOp.Constant) return "${immediate.toUInt()}u"
    val a = inputs[0].c
    if (op == SsaOp.Copy) return a
    val b = inputs[1].c
    return when (opcode) {
        0x6a -> "$a + $b"
        0x6b -> "$a - $b"
        0x6c -> "$a * $b"
        0x71 -> "$a & $b"
        0x72 -> "$a | $b"
        0x73 -> "$a ^ $b"
        0x74 -> "$a << ($b & 31u)"
        0x75 -> "(int32_t)$a >> ($b & 31u)"
        0x76 -> "$a >> ($b & 31u)"
        0x77 -> "($a << ($b & 31u)) | ($a >> ((0u - $b) & 31u))"
        0x78 -> "($a >> ($b & 31u)) | ($a << ((0u - $b) & 31u))"
        else -> error("unsupported numeric operation")
    }
}

internal fun NativeBody.c(symbol: String): String = buildString {
    appendLine("#include <stdint.h>")
    appendLine("uint32_t $symbol(int64_t *s, uint8_t *m, uint32_t limit, const uint8_t *stop) {")
    for (i in 0 until slots) {
        val init = if (i < locals) " = (uint32_t)s[$i]" else ""
        appendLine("    uint32_t v$i$init;")
    }
    appendLine("    uint32_t done = 0;")
    appendLine("    do {")
    for ((i, op) in operations.withIndex()) {
        val dest = op.outputs.singleOrNull()?.c
        if (op.accessWidth == 0) {
            appendLine("        $dest = ${op.cExpression()};")
            continue
        }
        // Clang lowers constant-width memcpy to an unaligned access without a C aliasing assumption.
        val address = "m + ${op.inputs[0].c} + ${op.immediate}u"
        val signed = op.opcode == 0x2c || op.opcode == 0x2e
        val type = (if (signed) "int" else "uint") + op.accessWidth * 8 + "_t"
        if (op.op == SsaOp.Load) {
            appendLine("        $type a$i;")
            appendLine("        __builtin_memcpy(&a$i, $address, sizeof(a$i));")
            appendLine("        $dest = (uint32_t)a$i;")
        } else {
            appendLine("        $type a$i = ($type)${op.inputs[1].c};")
            appendLine("        __builtin_memcpy($address, &a$i, sizeof(a$i));")
        }
    }
    appendLine("    } while (++done < limit && !__atomic_load_n(stop, __ATOMIC_ACQUIRE));")
    for (i in 0 until locals) appendLine("    s[$i] = (int32_t)v$i;")
    for ((i, value) in checkNotNull(branch.recovery).withIndex()) {
        appendLine("    s[${locals + i}] = (int32_t)${value.c};")
    }
    appendLine("    return done;")
    appendLine("}")
}
