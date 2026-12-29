package io.heapy.kwasm.compiler

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.SsaBlock
import io.heapy.kwasm.ir.SsaEdge
import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*

private const val FRAME = "io/heapy/kwasm/CompiledFrame"
private const val CONTEXT = 1
private const val ENTRY = 2
private const val SLOTS = 3
private const val COST = 4

/** Reserve two words per Wasm slot. Transient operands may change width at an instruction. */
private fun register(slot: Int): Int = 5 + 2 * slot

internal class JvmBody(private val plan: RegionPlan, visitor: MethodVisitor) : MethodVisitor(ASM9, visitor) {
    private val flow = plan.flow
    private val labels = Array(flow.blocks.size) { Label() }

    fun generate() {
        visitCode()
        context()
        frameCall("getSlots", "()[J")
        visitVarInsn(ASTORE, SLOTS)
        visitInsn(ICONST_0)
        visitVarInsn(ISTORE, COST)
        for ((i, type) in flow.locals.withIndex()) restore(i, type)
        val entries = Array(plan.entryBlocks.size) { Label() }
        val invalid = Label()
        visitVarInsn(ILOAD, ENTRY)
        visitTableSwitchInsn(0, entries.lastIndex, invalid, *entries)
        visitLabel(invalid)
        visitInsn(ICONST_M1)
        visitInsn(IRETURN)
        for ((ordinal, index) in plan.entryBlocks.withIndex()) {
            visitLabel(entries[ordinal])
            for ((i, type) in flow.blocks[index].stack.withIndex()) restore(flow.locals.size + i, type)
            visitJumpInsn(GOTO, labels[index])
        }
        for (block in flow.blocks) {
            visitLabel(labels[block.index])
            body(block)
        }
        visitMaxs(0, 0)
        visitEnd()
    }

    private fun context() = visitVarInsn(ALOAD, CONTEXT)
    private fun frameCall(name: String, signature: String) = visitMethodInsn(INVOKEVIRTUAL, FRAME, name, signature, false)

    private fun restore(slot: Int, type: ValType) {
        visitVarInsn(ALOAD, SLOTS)
        visitLdcInsn(slot)
        visitInsn(LALOAD)
        if (!type.wide) visitInsn(L2I)
        visitVarInsn(if (type.wide) LSTORE else ISTORE, register(slot))
    }

    fun read(value: SsaValue) {
        if (value.name != 0) visitVarInsn(if (value.type.wide) LLOAD else ILOAD, register(value.slot))
        else if (value.type.wide) visitLdcInsn(value.literal)
        else visitLdcInsn(value.literal.toInt())
    }

    private fun write(value: SsaValue) = visitVarInsn(if (value.type.wide) LSTORE else ISTORE, register(value.slot))

    private fun body(block: SsaBlock) {
        for ((i, op) in block.instructions.withIndex()) {
            val a = op.inputs
            fun edge(index: Int) = transfer(block, block.successors[index], i)
            when (op.op) {
                SsaOp.Resume, SsaOp.Call -> return exit(block, i)
                SsaOp.Return -> return leave(op.inputs, block.cost, 0)
                SsaOp.Jump -> return edge(0)
                SsaOp.Branch -> {
                    val taken = Label()
                    jumpIf(op, taken)
                    edge(1)
                    visitLabel(taken)
                    return edge(0)
                }
                SsaOp.Table -> {
                    val choices = Array(block.successors.size) { Label() }
                    if (choices.size > 1) {
                        read(a.single())
                        visitTableSwitchInsn(0, choices.size - 2, choices.last(), *choices.copyOfRange(0, choices.lastIndex))
                    }
                    for ((j, label) in choices.withIndex()) {
                        visitLabel(label)
                        edge(j)
                    }
                    return
                }
                SsaOp.Select -> {
                    val second = Label()
                    val end = Label()
                    read(a[2])
                    visitJumpInsn(IFEQ, second)
                    read(a[0])
                    visitJumpInsn(GOTO, end)
                    visitLabel(second)
                    read(a[1])
                    visitLabel(end)
                }
                SsaOp.Load, SsaOp.Store -> {
                    val valid = Label()
                    read(a.first())
                    visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "toUnsignedLong", "(I)J", false)
                    visitLdcInsn(op.immediate + op.accessWidth)
                    visitInsn(LADD)
                    context()
                    frameCall("getByteSize", "()J")
                    visitInsn(LCMP)
                    visitJumpInsn(IFLE, valid)
                    exit(block, i)
                    visitLabel(valid)
                    context()
                    read(a.first())
                    if (op.immediate != 0L) {
                        visitLdcInsn(op.immediate.toInt())
                        visitInsn(IADD)
                    }
                    val width = op.accessWidth * 8
                    if (op.op == SsaOp.Store) {
                        read(a[1])
                        if (a[1].type.wide && width != 64) visitInsn(L2I)
                        frameCall("store$width", if (width == 64) "(IJ)V" else "(II)V")
                    } else {
                        frameCall("load$width", if (width == 64) "(I)J" else "(I)I")
                        when (op.opcode) {
                            0x2c, 0x30 -> visitInsn(I2B)
                            0x2e, 0x32 -> visitInsn(I2S)
                        }
                        if (op.opcode == 0x35) {
                            visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "toUnsignedLong", "(I)J", false)
                        } else if (op.opcode in 0x30..0x34) visitInsn(I2L)
                    }
                }
                SsaOp.GlobalRead -> {
                    context()
                    visitLdcInsn(op.immediate.toInt())
                    if (op.outputs.single().type.wide) frameCall("globalI64", "(I)J") else frameCall("globalI32", "(I)I")
                }
                SsaOp.GlobalWrite -> {
                    context()
                    visitLdcInsn(op.immediate.toInt())
                    read(a.single())
                    if (a.single().type.wide) frameCall("setGlobalI64", "(IJ)V") else frameCall("setGlobalI32", "(II)V")
                }
                SsaOp.Numeric, SsaOp.Match -> {
                    if (op.recovery != null) guard(op) { exit(block, i) }
                    numeric(op)
                }
                SsaOp.Constant -> if (op.outputs.single().type.wide) visitLdcInsn(op.immediate) else visitLdcInsn(op.immediate.toInt())
                SsaOp.Copy -> read(a.single())
                SsaOp.Simd, SsaOp.Reference -> error("integer plan required")
            }
            op.outputs.singleOrNull()?.let(::write)
        }
        transfer(block, block.successors.single(), -1)
    }

    private fun transfer(block: SsaBlock, edge: SsaEdge, i: Int) {
        if (edge.target < 0) return exit(block, i)
        if (edge.backedge) {
            val paid = Label()
            context()
            cost(block.cost)
            frameCall("backedge", "(I)Z")
            visitJumpInsn(IFNE, paid)
            exit(block, i)
            visitLabel(paid)
            visitInsn(ICONST_0)
            visitVarInsn(ISTORE, COST)
        } else if (block.cost != 0) visitIincInsn(COST, block.cost)
        val params = flow.blocks[edge.target].parameters
        for ((p, value) in params.zip(edge.arguments)) if (p.slot != value.slot) {
            check(p.slot < value.slot)
            read(value)
            write(p)
        }
        visitJumpInsn(GOTO, labels[edge.target])
    }

    private fun cost(add: Int) {
        visitVarInsn(ILOAD, COST)
        if (add != 0) {
            visitLdcInsn(add)
            visitInsn(IADD)
        }
    }

    private fun exit(block: SsaBlock, i: Int) {
        val op = block.instructions[i]
        leave(checkNotNull(op.recovery), op.costBefore, plan.exit(block.index, i))
    }

    private fun leave(stack: List<SsaValue>, amount: Int, exit: Int) {
        if (exit != 0 || flow.kind == ControlKind.Loop) {
            for ((i, type) in flow.locals.withIndex()) {
                visitVarInsn(ALOAD, SLOTS)
                visitLdcInsn(i)
                visitVarInsn(if (type.wide) LLOAD else ILOAD, register(i))
                if (!type.wide) visitInsn(I2L)
                visitInsn(LASTORE)
            }
        }
        for ((i, value) in stack.withIndex()) {
            visitVarInsn(ALOAD, SLOTS)
            visitLdcInsn(flow.locals.size + i)
            read(value)
            if (!value.type.wide) visitInsn(I2L)
            visitInsn(LASTORE)
        }
        context()
        cost(amount)
        visitLdcInsn(exit)
        frameCall("leave", "(II)I")
        visitInsn(IRETURN)
    }
}
