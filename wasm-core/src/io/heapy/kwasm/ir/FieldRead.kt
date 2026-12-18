package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.RefType

/** A whole function that projects one field from argument zero. Its peak is one operand. */
internal class FieldRead(val index: Int, val signed: Boolean, val cast: RefType?, val cost: Int)

internal fun ExecutableBody.fieldRead(source: List<Instr>): FieldRead? {
    if (size !in 2..5 || this[0].opcode != 0x20 || this[0].immediate != 0) return null
    val fieldPc = if (this[size - 1].opcode == 0x0F) size - 2 else size - 1
    val field = this[fieldPc]
    if (field.primaryOpcode != 0xFB || field.subOpcode !in 2..4) return null
    val cast = when (fieldPc) {
        1 -> null
        2, 3 -> {
            // A tee after the cast writes a local that dies on return.
            if (fieldPc == 3 && this[2].opcode != 0x22) return null
            (source[1] as? Instr.RefCast)?.targetType ?: return null
        }
        else -> return null
    }
    return FieldRead(field.immediate, field.subOpcode == 3, cast, size)
}
