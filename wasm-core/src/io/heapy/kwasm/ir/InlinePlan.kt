package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType

/** A complete call path with no observable writes. Indexed reads check their own operand peak. */
internal sealed class InlinePlan(val cost: Int, val results: Int = 1) {
    class Argument(val index: Int, cost: Int) : InlinePlan(cost)
    class Field(val index: Int, val signed: Boolean, val cast: RefType?, cost: Int) : InlinePlan(cost)
    class Global(val index: Int, cost: Int) : InlinePlan(cost)
    class ReturnIfZero(val index: Int, cost: Int) : InlinePlan(cost, results = 0)
    class ArraySize(val index: Int, cost: Int) : InlinePlan(cost)
    class FieldIfNull(
        val test: Int,
        val index: Int,
        val signed: Boolean,
        cost: Int,
        /** Source charge through the second call, or zero for two direct reads. */
        val throughLastCall: Int = 0,
        val testGetter: Int = -1,
        val valueGetter: Int = -1,
    ) : InlinePlan(cost)
}

internal fun ExecutableBody.inlinePlan(source: List<Instr>, module: Module?): InlinePlan? {
    if (size == 0) return null
    val first = this[0]
    if (first.opcode == 0x23) return globalPlan(source, first.immediate)
    if (first.opcode != 0x20 || size > 8) return null
    val last = if (this[size - 1].opcode == 0x0F) size - 2 else size - 1
    // At a call the signature distinguishes a parameter from a zero-initialized local.
    if (last == 0) return InlinePlan.Argument(first.immediate, size)
    if (first.immediate != 0) return null
    if (last == 6) return guardedRead(source, module)
    val field = this[last]
    if (last == 2 && this[1].opcode == 0x02_FB && field.opcode == 0x0F_FB) {
        return InlinePlan.ArraySize(this[1].immediate, size)
    }
    if (field.primaryOpcode != 0xFB || field.subOpcode !in 2..4) return null
    val cast = when (last) {
        1 -> null
        2, 3 -> {
            // A tee after the cast writes a local that dies on return.
            if (last == 3 && this[2].opcode != 0x22) return null
            (source[1] as? Instr.RefCast)?.takeUnless { it.descriptor }?.targetType ?: return null
        }
        else -> return null
    }
    return InlinePlan.Field(field.immediate, field.subOpcode == 3, cast, size)
}

/** A null field skips the slow arm. Either read both fields directly or call two local getters. */
private fun ExecutableBody.guardedRead(source: List<Instr>, module: Module?): InlinePlan? {
    if (this[2].opcode != 0xD1 || this[3].opcode != 0x45 || this[5] != this[0]) return null
    val guard = source[4] as? Instr.If ?: return null
    if (guard.blockType != BlockType.Empty || guard.elseBody.isNotEmpty()) return null
    val test = this[1]
    val value = this[6]
    if (test.opcode == 0x02_FB && value.primaryOpcode == 0xFB && value.subOpcode in 2..4) {
        return InlinePlan.FieldIfNull(test.immediate, value.immediate, value.subOpcode == 3, size)
    }
    if (module == null || test.opcode != 0x10 || value.opcode != 0x10) return null
    val first = module.localGetter(test.immediate) ?: return null
    val second = module.localGetter(value.immediate) ?: return null
    return InlinePlan.FieldIfNull(
        first.index, second.index, second.signed, size + first.cost + second.cost,
        throughLastCall = 7 + first.cost,
        testGetter = test.immediate, valueGetter = value.immediate,
    )
}

// Only a direct projection can share the caller's receiver. Never follow imports or recurse.
private fun Module.localGetter(index: Int): InlinePlan.Field? {
    val local = index - importedFunctionCount
    val function = localFunctions.getOrNull(local) ?: return null
    val body = function.body
    if (body.size !in 2..3 || body.size == 3 && body[2] !== Instr.Return) return null
    val field = body[1] as? Instr.StructGet ?: return null
    val type = localFunctions.type(local)
    if ((body[0] as? Instr.LocalGet)?.index != 0 || function.locals.isNotEmpty() ||
        type.params.size != 1 || type.results.size != 1
    ) return null
    return InlinePlan.Field(field.fieldIndex, field.extension == Instr.PackedExtension.Signed, null, body.size)
}

private fun ExecutableBody.globalPlan(source: List<Instr>, index: Int): InlinePlan? {
    if (size == 1 || size == 2 && this[1].opcode == 0x0F) return InlinePlan.Global(index, size)
    // global.get [local.tee] i32.eqz if { return }. Only charge through the taken return.
    val test = if (this[1].opcode == 0x22) 2 else 1
    val guard = source.getOrNull(test + 1) as? Instr.If ?: return null
    if (this[test].opcode != 0x45 || guard.blockType != BlockType.Empty ||
        guard.thenBody.singleOrNull() !== Instr.Return
    ) return null
    return InlinePlan.ReturnIfZero(index, test + 3)
}
