package io.heapy.kwasm.binary

/** One immutable descriptor per numeric opcode, shared by decoding, validation and execution. */
internal fun numericOperator(opcode: Int): Instr.Numeric? = when {
    opcode in 0x45..0xC4 -> scalarOperators[opcode - 0x45]
    opcode in 0xFC..0x07FC && opcode and 0xFF == 0xFC -> saturatingConversions[opcode ushr 8]
    opcode in 0x80_FC..0xbb_FC && opcode and 0xFF == 0xFC -> roundingOperators[(opcode ushr 8) - 0x80]
    else -> null
}

private val scalarOperators = Array(0xC4 - 0x45 + 1) { index ->
    val opcode = index + 0x45
    fun unary(input: ValType, result: ValType = input, mayTrap: Boolean = false) =
        Instr.Numeric(opcode, input, 1, result, mayTrap)

    // Scalar binary operators consume two values of the same type.
    fun binary(input: ValType, result: ValType = input, mayTrap: Boolean = false) =
        Instr.Numeric(opcode, input, 2, result, mayTrap)

    when (opcode) {
        0x45 -> unary(ValType.I32)
        in 0x46..0x4F -> binary(ValType.I32)
        0x50 -> unary(ValType.I64, ValType.I32)
        in 0x51..0x5A -> binary(ValType.I64, ValType.I32)
        in 0x5B..0x60 -> binary(ValType.F32, ValType.I32)
        in 0x61..0x66 -> binary(ValType.F64, ValType.I32)
        in 0x67..0x69 -> unary(ValType.I32)
        in 0x6D..0x70 -> binary(ValType.I32, mayTrap = true)
        in 0x6A..0x6C, in 0x71..0x78 -> binary(ValType.I32)
        in 0x79..0x7B -> unary(ValType.I64)
        in 0x7F..0x82 -> binary(ValType.I64, mayTrap = true)
        in 0x7C..0x7E, in 0x83..0x8A -> binary(ValType.I64)
        in 0x8B..0x91 -> unary(ValType.F32)
        in 0x92..0x98 -> binary(ValType.F32)
        in 0x99..0x9F -> unary(ValType.F64)
        in 0xA0..0xA6 -> binary(ValType.F64)
        0xA7 -> unary(ValType.I64, ValType.I32)
        in 0xA8..0xA9 -> unary(ValType.F32, ValType.I32, mayTrap = true)
        in 0xAA..0xAB -> unary(ValType.F64, ValType.I32, mayTrap = true)
        in 0xAC..0xAD -> unary(ValType.I32, ValType.I64)
        in 0xAE..0xAF -> unary(ValType.F32, ValType.I64, mayTrap = true)
        in 0xB0..0xB1 -> unary(ValType.F64, ValType.I64, mayTrap = true)
        in 0xB2..0xB3 -> unary(ValType.I32, ValType.F32)
        in 0xB4..0xB5 -> unary(ValType.I64, ValType.F32)
        0xB6 -> unary(ValType.F64, ValType.F32)
        in 0xB7..0xB8 -> unary(ValType.I32, ValType.F64)
        in 0xB9..0xBA -> unary(ValType.I64, ValType.F64)
        0xBB -> unary(ValType.F32, ValType.F64)
        0xBC -> unary(ValType.F32, ValType.I32)
        0xBD -> unary(ValType.F64, ValType.I64)
        0xBE -> unary(ValType.I32, ValType.F32)
        0xBF -> unary(ValType.I64, ValType.F64)
        in 0xC0..0xC1 -> unary(ValType.I32)
        in 0xC2..0xC4 -> unary(ValType.I64)
        else -> error("missing scalar signature")
    }
}

/** Adjacent subopcodes pair signed and unsigned conversions. */
private val saturatingConversions = Array(8) { sub ->
    val input = if (sub and 2 == 0) ValType.F32 else ValType.F64
    val result = if (sub < 4) ValType.I32 else ValType.I64
    Instr.Numeric((sub shl 8) or 0xFC, input, 1, result, mayTrap = false)
}

// ceil, floor and trunc use the same twenty signatures as their nearest-even variants.
private val roundingOperators = Array(60) { index ->
    val base = when (val operation = index % 20) {
        in 0..4 -> 0x91 + operation
        in 5..9 -> 0x9f + operation - 5
        else -> 0xb2 + operation - 10
    }
    val op = scalarOperators[base - 0x45]
    Instr.Numeric(((index + 0x80) shl 8) or 0xFC, op.input, op.arity, op.result, mayTrap = false)
}
