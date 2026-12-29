package io.heapy.kwasm.compiler

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue

/** A typed, fixed stencil and its sole data relocation. The guest supplies no instruction bytes. */
@InternalKwasmApi
public class PatchSite internal constructor(public val stencil: Int, public val multiplier: Int)

private const val ROTATE_LOCALS = 2
private const val MEMORY_LOCALS = 4

internal fun hasPatchFrame(locals: Int): Boolean = locals == ROTATE_LOCALS || locals == MEMORY_LOCALS

private fun SsaValue.at(register: Int) = name != 0 && slot == register
private fun SsaValue.isLiteral(n: Int) = name == 0 && literal.toInt() == n

private fun SsaInstruction.numeric(code: Int, out: Int, a: Int, b: Int? = null): Boolean =
    op == SsaOp.Numeric && opcode == code && outputs.single().at(out) && inputs[0].at(a) &&
        (if (b == null) inputs[1].name == 0 else inputs[1].at(b))

private fun SsaInstruction.load(code: Int, out: Int, offset: Long): Boolean =
    op == SsaOp.Load && opcode == code && outputs.single().at(out) && inputs[0].at(0) && immediate == offset

/** Match every operand, write and recovery location used by stencils.S. */
internal fun NativeBody.patchSite(): PatchSite? {
    if (!induction.initial.at(0) || branch.recovery?.singleOrNull()?.at(0) != true) return null
    val op = operations
    if (locals == ROTATE_LOCALS && op.size == 5 && induction.step == -1 &&
        op[0].numeric(0x6a, 2, 1, 0) && op[1].numeric(0x77, 2, 2, 0) &&
        op[2].numeric(0x73, 2, 2, 1) && op[3].numeric(0x6c, 1, 2) &&
        op[4].numeric(0x6b, 0, 0) && op[4].inputs[1].isLiteral(1)
    ) return PatchSite(0, op[3].inputs[1].literal.toInt())
    if (locals == MEMORY_LOCALS && op.size == 7 && induction.step == 4 &&
        op[0].load(0x28, 4, 0) && op[1].load(0x2f, 5, 1) &&
        op[2].numeric(0x6a, 4, 4, 5) && op[3].numeric(0x6c, 5, 2) && op[4].numeric(0x73, 3, 4, 5) &&
        op[5].op == SsaOp.Store && op[5].opcode == 0x36 && op[5].immediate == 32768L &&
        op[5].inputs[0].at(0) && op[5].inputs[1].at(3) &&
        op[6].numeric(0x6a, 0, 0) && op[6].inputs[1].isLiteral(4)
    ) return PatchSite(1, op[3].inputs[1].literal.toInt())
    return null
}
