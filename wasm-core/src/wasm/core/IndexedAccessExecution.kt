package io.heapy.kwasm

import io.heapy.kwasm.ir.IndexedAccess
import io.heapy.kwasm.ir.pureI32Binary

internal val IndexedAccess.tier: RegionTier get() = if (writes) RegionTier.IndexedStore else RegionTier.Indexed

private fun IndexedAccess.Input.read(struct: StructObject?, array: ArrayObject, index: Int): Int = when (this) {
    IndexedAccess.Index -> index
    IndexedAccess.Length -> array.size
    is IndexedAccess.Field -> checkNotNull(struct).bits(slot).toInt()
    is IndexedAccess.Literal -> value
}

internal fun IndexedAccess.fits(store: Store, base: Int): Boolean {
    val stack = store.stack
    val limits = store.config.limits
    return frames <= limits.maxFrames - stack.frames.size &&
        locals <= limits.maxLocalStackSlots - stack.locals.size &&
        peak <= limits.maxValueStackSlots - base
}

internal fun IndexedAccess.address(receiver: Value.Ref.Gc, index: Int): Int =
    if (offset < 0) index else index + (receiver.value as StructObject).bits(offset).toInt()

/** No guest instruction, allocation, or host call can intervene between this check and the access. */
internal fun Instance.guardedArray(plan: IndexedAccess, receiver: Value.Ref.Gc, index: Int): ArrayObject? {
    for (i in plan.casts.indices) if (!receiver.matchesReference(plan.casts[i], module)) return null
    val struct = receiver.value as? StructObject
    val storage = if (plan.storage < 0) receiver else struct?.reference(plan.storage) as? Value.Ref.Gc
    val array = storage?.value as? ArrayObject ?: return null
    if (!array.containsIndex(plan.address(receiver, index))) return null
    for (i in plan.conditions.indices) {
        val test = plan.conditions[i]
        val condition = if (test.right == null) {
            (struct ?: return null).reference((test.left as IndexedAccess.Field).slot).isNullRef()
        } else {
            pureI32Binary(test.opcode, test.left.read(struct, array, index), test.right.read(struct, array, index)) != 0
        }
        if (condition != test.inverted) return null
    }
    return array
}

internal fun Instance.countNestedCalls(plan: IndexedAccess) {
    val counters = store.controller.signals.counters ?: return
    for (index in plan.calls) counters.select(module.localFunctions[index - module.importedFunctionCount].body).entries++
}

/** The caller paid for the outer call. Perform only reads until every nested checkpoint can commit. */
internal fun Instance.tryIndexedAccess(plan: IndexedAccess, base: Int, checked: Boolean): Boolean {
    if (!plan.fits(store, base)) return false
    val values = store.stack.values
    val receiver = values[base + plan.receiver] as? Value.Ref.Gc ?: return false
    val index = values.getI32(base + 1 - plan.receiver)
    val array = guardedArray(plan, receiver, index) ?: return false
    if (checked) {
        val meter = store.meter
        if (plan.lastCall != 0) {
            if (store.controller.signals.pending) return false
            // The caller checked the full path fits the current slice. No intermediate
            // checkpoint has an observer or a refilling side effect.
            meter.remaining -= plan.lastCall
            meter.arrive(beforeInstruction = false)
            meter.renew()
        }
        meter.remaining -= plan.cost - plan.lastCall
    }
    countNestedCalls(plan)
    val address = plan.address(receiver, index)
    if (plan.writes) array.popFrom(address, values, gcOwner)
    values.truncate(base)
    if (!plan.writes) array.pushTo(address, values, plan.signed)
    return true
}
