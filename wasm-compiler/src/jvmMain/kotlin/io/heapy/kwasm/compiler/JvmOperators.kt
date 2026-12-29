package io.heapy.kwasm.compiler

import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes.*

internal fun JvmBody.guard(op: SsaInstruction, exit: () -> Unit) {
    val valid = Label()
    val trap = Label()
    val (a, b) = op.inputs
    val wide = b.type.wide
    read(b)
    if (wide) {
        visitInsn(LCONST_0)
        visitInsn(LCMP)
    }
    visitJumpInsn(IFEQ, trap)
    if (op.opcode == 0x6d || op.opcode == 0x7f) {
        read(a)
        if (wide) {
            visitLdcInsn(Long.MIN_VALUE)
            visitInsn(LCMP)
            visitJumpInsn(IFNE, valid)
        } else {
            visitLdcInsn(Int.MIN_VALUE)
            visitJumpInsn(IF_ICMPNE, valid)
        }
        read(b)
        if (wide) {
            visitLdcInsn(-1L)
            visitInsn(LCMP)
            visitJumpInsn(IFNE, valid)
        } else {
            visitInsn(ICONST_M1)
            visitJumpInsn(IF_ICMPNE, valid)
        }
    } else visitJumpInsn(GOTO, valid)
    visitLabel(trap)
    exit()
    visitLabel(valid)
}

private fun JvmBody.intrinsic(wide: Boolean, method: String, arguments: String, result: String) {
    val owner = if (wide) "java/lang/Long" else "java/lang/Integer"
    visitMethodInsn(INVOKESTATIC, owner, method, "($arguments)$result", false)
}

internal fun JvmBody.jumpIf(op: SsaInstruction, label: Label) {
    val wide = op.inputs.first().type.wide
    val code = if (wide) op.opcode - 11 else op.opcode
    read(op.inputs.first())
    if (code == 0x0d || code == 0x45) {
        if (wide) {
            visitInsn(LCONST_0)
            visitInsn(LCMP)
        }
        visitJumpInsn(if (code == 0x45) IFEQ else IFNE, label)
        return
    }
    if (op.op == SsaOp.Match) {
        visitLdcInsn(1 shl op.immediate.toInt())
        visitInsn(IOR)
        visitLdcInsn((op.immediate shr 32).toInt())
    } else read(op.inputs[1])
    val relation = when (code) {
        0x46 -> IFEQ
        0x47 -> IFNE
        0x48, 0x49 -> IFLT
        0x4a, 0x4b -> IFGT
        0x4c, 0x4d -> IFLE
        0x4e, 0x4f -> IFGE
        else -> error("invalid predicate $code")
    }
    if (code > 0x47 && code % 2 == 1) {
        intrinsic(wide, "compareUnsigned", if (wide) "JJ" else "II", "I")
    } else if (wide) visitInsn(LCMP)
    else return visitJumpInsn(IF_ICMPEQ + (relation - IFEQ), label)
    visitJumpInsn(relation, label)
}

internal fun JvmBody.numeric(op: SsaInstruction) {
    if (op.opcode in 0x45..0x5a) {
        val yes = Label()
        val end = Label()
        jumpIf(op, yes)
        visitInsn(ICONST_0)
        visitJumpInsn(GOTO, end)
        visitLabel(yes)
        visitInsn(ICONST_1)
        visitLabel(end)
        return
    }
    val wide = op.inputs.first().type.wide
    val type = if (wide) "J" else "I"
    for (input in op.inputs) read(input)
    if (op.opcode in 0x86..0x8a) visitInsn(L2I)
    when (op.opcode) {
        in 0x67..0x69, in 0x79..0x7b -> {
            val method = when (op.opcode) {
                0x67, 0x79 -> "numberOfLeadingZeros"
                0x68, 0x7a -> "numberOfTrailingZeros"
                else -> "bitCount"
            }
            intrinsic(wide, method, type, "I")
            if (wide) visitInsn(I2L)
        }
        0x6a, 0x7c -> visitInsn(if (wide) LADD else IADD)
        0x6b, 0x7d -> visitInsn(if (wide) LSUB else ISUB)
        0x6c, 0x7e -> visitInsn(if (wide) LMUL else IMUL)
        0x6d, 0x7f -> visitInsn(if (wide) LDIV else IDIV)
        0x6e, 0x80 -> intrinsic(wide, "divideUnsigned", type + type, type)
        0x6f, 0x81 -> visitInsn(if (wide) LREM else IREM)
        0x70, 0x82 -> intrinsic(wide, "remainderUnsigned", type + type, type)
        0x71, 0x83 -> visitInsn(if (wide) LAND else IAND)
        0x72, 0x84 -> visitInsn(if (wide) LOR else IOR)
        0x73, 0x85 -> visitInsn(if (wide) LXOR else IXOR)
        0x74, 0x86 -> visitInsn(if (wide) LSHL else ISHL)
        0x75, 0x87 -> visitInsn(if (wide) LSHR else ISHR)
        0x76, 0x88 -> visitInsn(if (wide) LUSHR else IUSHR)
        0x77, 0x89 -> intrinsic(wide, "rotateLeft", type + "I", type)
        0x78, 0x8a -> intrinsic(wide, "rotateRight", type + "I", type)
        0xa7 -> visitInsn(L2I)
        0xac -> visitInsn(I2L)
        0xad -> intrinsic(false, "toUnsignedLong", "I", "J")
        in 0xc0..0xc4 -> {
            if (wide) visitInsn(L2I)
            if (op.opcode != 0xc4) visitInsn(if (op.opcode == 0xc0 || op.opcode == 0xc2) I2B else I2S)
            if (wide) visitInsn(I2L)
        }
        else -> error("invalid integer operation ${op.opcode}")
    }
}
