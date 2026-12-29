package io.heapy.kwasm.compiler

import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue

internal val ValType.wide: Boolean get() = this == ValType.I64
internal fun register(slot: Int, type: ValType): String = when {
    type is RefType -> "r$slot"
    type.wide -> "l$slot"
    else -> "i$slot"
}

internal fun literal(bits: Long, type: ValType): String = when {
    type.wide && bits == Long.MIN_VALUE -> "Long.MIN_VALUE"
    type.wide -> "(${bits}L)"
    bits.toInt() == Int.MIN_VALUE -> "Int.MIN_VALUE"
    else -> "(${bits.toInt()})"
}

internal val SsaValue.ref: String
    get() = if (name == 0) literal(literal, type) else register(slot, type)

private fun unsigned(value: String, wide: Boolean): String = value + if (wide) ".toULong()" else ".toUInt()"

internal fun comparison(code: Int, a: String, b: String): String {
    if (code == 0x0d) return "$a != 0"
    if (code == 0x45) return "$a == 0"
    if (code == 0x50) return "$a == 0L"
    val wide = code >= 0x51
    val op = if (wide) code - 0x0b else code
    val symbol = when (op) {
        0x46 -> "=="
        0x47 -> "!="
        0x48, 0x49 -> "<"
        0x4a, 0x4b -> ">"
        0x4c, 0x4d -> "<="
        0x4e, 0x4f -> ">="
        else -> error("invalid predicate $code")
    }
    return if (op > 0x47 && op % 2 == 1) "${unsigned(a, wide)} $symbol ${unsigned(b, wide)}" else "$a $symbol $b"
}

internal fun SsaInstruction.guard(): String {
    val (a, b) = inputs.map { it.ref }
    return when (opcode) {
        0x6d -> "$b == 0 || $a == Int.MIN_VALUE && $b == -1"
        0x6e, 0x6f, 0x70 -> "$b == 0"
        0x7f -> "$b == 0L || $a == Long.MIN_VALUE && $b == -1L"
        0x80, 0x81, 0x82 -> "$b == 0L"
        else -> error("invalid checked integer operation $opcode")
    }
}

internal fun SsaInstruction.expression(aliases: Map<SsaValue, String> = emptyMap()): String {
    fun input(i: Int) = inputs[i].let { aliases[it] ?: it.ref }
    val type = outputs.single().type
    return when (op) {
        SsaOp.Constant -> literal(immediate, type)
        SsaOp.Copy -> input(0)
        SsaOp.GlobalRead -> "f.global${if (type.wide) "I64" else "I32"}($immediate)"
        SsaOp.Select -> "if (${input(2)} != 0) ${input(0)} else ${input(1)}"
        SsaOp.Match -> {
            val mask = literal(1L shl immediate.toInt(), ValType.I32)
            val test = comparison(opcode, "(${input(0)} or $mask)", literal(immediate shr 32, ValType.I32))
            "if ($test) 1 else 0"
        }
        SsaOp.Numeric -> numeric(opcode, input(0), if (inputs.size > 1) input(1) else "")
        else -> error("invalid scalar expression $op")
    }
}

private fun numeric(code: Int, a: String, b: String): String {
    val wide = code in 0x79..0x8a
    val bits = if (wide) ".toLong()" else ""
    val shift = if (wide) "$b.toInt()" else b
    return when (code) {
        in 0x45..0x5a -> "if (${comparison(code, a, b)}) 1 else 0"
        0x67, 0x79 -> "$a.countLeadingZeroBits()$bits"
        0x68, 0x7a -> "$a.countTrailingZeroBits()$bits"
        0x69, 0x7b -> "$a.countOneBits()$bits"
        0x6a, 0x7c -> "$a + $b"
        0x6b, 0x7d -> "$a - $b"
        0x6c, 0x7e -> "$a * $b"
        0x6d, 0x7f -> "$a / $b"
        0x6e, 0x80, 0x70, 0x82 -> {
            val symbol = if (code == 0x6e || code == 0x80) "/" else "%"
            val result = "(${unsigned(a, wide)} $symbol ${unsigned(b, wide)})"
            if (wide) "$result.toLong()" else "$result.toInt()"
        }
        0x6f -> "if ($b == -1) 0 else $a % $b"
        0x81 -> "if ($b == -1L) 0L else $a % $b"
        0x71, 0x83 -> "$a and $b"
        0x72, 0x84 -> "$a or $b"
        0x73, 0x85 -> "$a xor $b"
        0x74, 0x86 -> "$a shl $shift"
        0x75, 0x87 -> "$a shr $shift"
        0x76, 0x88 -> "$a ushr $shift"
        0x77, 0x89 -> "$a.rotateLeft($shift)"
        0x78, 0x8a -> "$a.rotateRight($shift)"
        0xa7 -> "$a.toInt()"
        0xac -> "$a.toLong()"
        0xc4 -> "$a.toInt().toLong()"
        0xad -> "$a.toUInt().toLong()"
        0xc0 -> "$a.toByte().toInt()"
        0xc1 -> "$a.toShort().toInt()"
        0xc2 -> "$a.toByte().toLong()"
        0xc3 -> "$a.toShort().toLong()"
        else -> error("invalid scalar integer operation $code")
    }
}

internal fun SsaInstruction.load(address: String, receiver: String = "f."): String {
    val value = "${receiver}load${accessWidth * 8}($address)"
    return when (opcode) {
        0x28, 0x29, 0x2d, 0x2f -> value
        0x2c -> "$value.toByte().toInt()"
        0x2e -> "$value.toShort().toInt()"
        0x30 -> "$value.toByte().toLong()"
        0x32 -> "$value.toShort().toLong()"
        0x31, 0x33, 0x34 -> "$value.toLong()"
        0x35 -> "$value.toUInt().toLong()"
        else -> error("invalid integer load $opcode")
    }
}
