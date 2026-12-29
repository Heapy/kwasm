package io.heapy.kwasm.binary

/** Natural alignment is a log2 byte width. Load signedness stays in the source opcode. */
internal enum class ScalarAccess(val type: ValType, val alignment: Int) {
    I32_BYTE(ValType.I32, 0),
    I32_HALF(ValType.I32, 1),
    I32_WORD(ValType.I32, 2),
    I64_BYTE(ValType.I64, 0),
    I64_HALF(ValType.I64, 1),
    I64_WORD(ValType.I64, 2),
    I64_DOUBLE(ValType.I64, 3),
    F32_HALF(ValType.F32, 1),
    F32(ValType.F32, 2),
    F64(ValType.F64, 3);

    val width: Int get() = 1 shl alignment
}

internal fun scalarAccess(opcode: Int): ScalarAccess? = when (opcode) {
    0x28, 0x36 -> ScalarAccess.I32_WORD
    0x29, 0x37 -> ScalarAccess.I64_DOUBLE
    0x30_FC, 0x31_FC -> ScalarAccess.F32_HALF
    0x2A, 0x38 -> ScalarAccess.F32
    0x2B, 0x39 -> ScalarAccess.F64
    0x2C, 0x2D, 0x3A -> ScalarAccess.I32_BYTE
    0x2E, 0x2F, 0x3B -> ScalarAccess.I32_HALF
    0x30, 0x31, 0x3C -> ScalarAccess.I64_BYTE
    0x32, 0x33, 0x3D -> ScalarAccess.I64_HALF
    0x34, 0x35, 0x3E -> ScalarAccess.I64_WORD
    else -> null
}
