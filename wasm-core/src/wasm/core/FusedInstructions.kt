package io.heapy.kwasm

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.Fusion
import io.heapy.kwasm.ir.IrInstruction

internal const val DEFER_BRANCH: Long = -2L
internal const val FALL_THROUGH: Long = -1L

/** Decide before publishing PC and fuel. A taken backedge needs the scalar loop checkpoint. */
internal fun compareBranch(
    frame: GuestCallFrame,
    locals: RuntimeValueStack,
    base: Int,
    body: ExecutableBody,
    pc: Int,
): Long {
    val left = locals.getI32(base + body[pc].immediate)
    val right = body[pc + 1].producer(locals, base)
    if (executeI32Binary(body[pc + 2].opcode, left, right) == 0) return FALL_THROUGH
    val depth = body[pc + 3].immediate
    val target = frame.controls.lastIndex - depth
    if (target in 0 until frame.controls.size && frame.controls[target].kind == ControlKind.Loop) {
        return DEFER_BRANCH
    }
    return depth.toUInt().toLong()
}

/**
 * The caller commits the source count and any branch after success. All eligibility
 * checks precede side effects. False means retry from the original PC.
 */
internal fun executeFusion(
    instance: Instance,
    control: GuestControlFrame,
    stack: RuntimeValueStack,
    locals: RuntimeValueStack,
    base: Int,
    scratch: IntArray,
    body: ExecutableBody,
    pc: Int,
    code: Int,
): Boolean {
    val end = pc + Fusion.length(code)
    val kind = Fusion.kind(code)
    try {
        when (kind) {
            Fusion.STACK_SET -> {
                val right = stack.removeLastI32()
                val result = body[pc].binary(control, pc, stack.removeLastI32(), right)
                locals.setI32(base + body[pc + 1].immediate, result)
            }
            Fusion.OPERAND -> {
                val right = body[pc].producer(locals, base)
                val result = body[pc + 1].binary(control, pc + 1, stack.removeLastI32(), right)
                if (end == pc + 2) stack.addLastI32(result)
                else locals.setI32(base + body[pc + 2].immediate, result)
            }
            Fusion.PAIR, Fusion.PAIR_SET, Fusion.UPDATE_BRANCH -> {
                val left = locals.getI32(base + body[pc].immediate)
                val right = body[pc + 1].producer(locals, base)
                var result = body[pc + 2].binary(control, pc + 2, left, right)
                val target = when (kind) {
                    Fusion.PAIR -> end
                    Fusion.PAIR_SET -> end - 1
                    else -> end - 2
                }
                for (i in pc + 3 until target) result = body[i].binary(control, i, stack.removeLastI32(), result)
                if (target == end) stack.addLastI32(result)
                else locals.setI32(base + body[target].immediate, result)
            }
            Fusion.LOAD, Fusion.LOAD_SET, Fusion.LOAD_TEE -> {
                val lastLoad = if (kind == Fusion.LOAD) end - 1 else end - 2
                val first = body[pc + 1]
                val memory = instance.memories[first.memoryIndex]
                if (memory.indexType != IndexType.I32) return false
                val next = if (lastLoad == pc + 2) instance.memories[body[lastLoad].memoryIndex] else null
                if (next != null && next.indexType != IndexType.I32) return false
                var result = control.at(pc + 1) {
                    executePlannedI32Load(memory, first, locals.getI32(base + body[pc].immediate))
                }
                if (next != null) {
                    result = control.at(lastLoad) { executePlannedI32Load(next, body[lastLoad], result) }
                }
                if (kind != Fusion.LOAD) locals.setI32(base + body[end - 1].immediate, result)
                if (kind != Fusion.LOAD_SET) stack.addLastI32(result)
            }
            Fusion.FIELD_PATH -> {
                // Read the current object graph on every execution. On any failed guard the
                // original stack and PC still describe the first local.get.
                var value = locals[base + body[pc].immediate] as Value.Ref
                for (i in pc + 1 until end - 1) {
                    val op = body[i]
                    if (op.subOpcode == 2) {
                        val struct = (value as? Value.Ref.Gc)?.value as? StructObject ?: return false
                        value = struct.reference(op.immediate)
                    } else {
                        val cast = control.body[i] as Instr.RefCast
                        if (!value.matchesReference(cast.targetType, instance.module)) return false
                    }
                }
                val struct = (value as? Value.Ref.Gc)?.value as? StructObject ?: return false
                val field = body[end - 1]
                struct.pushTo(field.immediate, stack, signed = field.subOpcode == 3)
                if (instance.store.config.canonicalizeNaNs) stack.canonicalizeTopNaN()
            }
            Fusion.TWO_SLOT -> {
                val left = locals.getI32(base + body[pc].immediate)
                val right = body[pc + 1].producer(locals, base)
                val inner = body[pc + 2].binary(control, pc + 2, left, right)
                val outer = body[pc + 4].binary(control, pc + 4, inner, body[pc + 3].producer(locals, base))
                locals.setI32(base + body[pc + 5].immediate, outer)
            }
            Fusion.EXPRESSION -> {
                var depth = 0
                for (i in pc until end - 1) {
                    val op = body[i]
                    if (op.opcode == 0x20 || op.opcode == 0x41) {
                        scratch[depth++] = op.producer(locals, base)
                    } else {
                        val right = scratch[--depth]
                        scratch[depth - 1] = op.binary(control, i, scratch[depth - 1], right)
                    }
                }
                locals.setI32(base + body[end - 1].immediate, scratch[0])
            }
            else -> error("invalid data fusion $code")
        }
        return true
    } catch (trap: WasmTrap) {
        // The group fits wholly within this slice. Include the failing member, never its suffix.
        val store = instance.store
        if (store.config.checkpointMode == CheckpointMode.Enabled) {
            store.meter.remaining -= control.pc - pc
        }
        throw trap
    }
}

private fun IrInstruction.producer(locals: RuntimeValueStack, base: Int): Int =
    if (opcode == 0x41) immediate else locals.getI32(base + immediate)

private fun IrInstruction.binary(control: GuestControlFrame, pc: Int, left: Int, right: Int): Int =
    if (mayTrap) control.at(pc) { executeI32Binary(opcode, left, right) }
    else executeI32Binary(opcode, left, right)

/** Preserve the member PC on a trap. Only successful groups advance the caller's PC. */
private inline fun GuestControlFrame.at(index: Int, operation: () -> Int): Int {
    val start = pc
    pc = index + 1
    val result = operation()
    pc = start
    return result
}
