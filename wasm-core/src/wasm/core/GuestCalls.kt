package io.heapy.kwasm

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.functionTypeMatches
import io.heapy.kwasm.ir.IndexedAccess
import io.heapy.kwasm.ir.InlinePlan
import io.heapy.kwasm.ir.IrInstruction

/** True leaves a frozen pending import for the suspendable dispatcher. */
internal fun Instance.prepareCall(op: IrInstruction): Boolean = when (op.opcode) {
    0x10, 0x12 -> prepareCall(op.immediate, tail = op.opcode == 0x12)
    0x11, 0x13 -> prepareTableCall(op.immediate, op.tableIndex, tail = op.opcode == 0x13)
    0x14, 0x15 -> prepareReferenceCall(op.immediate, tail = op.opcode == 0x15)
    else -> error("invalid call opcode")
}

internal fun Instance.prepareTableCall(typeIndex: Int, tableIndex: Int, tail: Boolean): Boolean {
    val reference = resolveIndirect(this, tableIndex, store.stack.values)
    return prepareDynamicCall(reference, typeIndex, tail)
}

private fun Instance.prepareReferenceCall(typeIndex: Int, tail: Boolean): Boolean {
    val reference = store.stack.values.removeLast() as Value.Ref.Func
    if (reference.isNullRef()) throw ExecutionTrap.nullFunctionReference()
    return prepareDynamicCall(reference, typeIndex, tail)
}

private fun Instance.prepareDynamicCall(reference: Value.Ref.Func, typeIndex: Int, tail: Boolean): Boolean {
    val target = reference.owner ?: this
    checkFunctionType(this, target, reference.index, typeIndex)
    return target.prepareCall(reference.index, tail)
}

internal fun Instance.prepareCall(index: Int, tail: Boolean, arguments: List<Value>? = null): Boolean {
    if (!isImportedFunction(index)) {
        pushGuestCall(index, arguments, tail)
        return false
    }
    val address = guestTarget(index)
    val target = address?.instance ?: this
    val function = address?.functionIndex ?: index
    if (!target.isImportedFunction(function)) {
        target.pushGuestCall(function, arguments, tail)
        return false
    }
    target.prepareHostImport(function, arguments, tail)
    return true
}

/** A null argument list transfers the validated suffix of the guest stack into locals. */
private fun Instance.pushGuestCall(
    functionIndex: Int,
    arguments: List<Value>?,
    tail: Boolean,
) {
    val index = functionIndex - module.importedFunctionCount
    val function = module.localFunctions[index]
    val type = module.localFunctions.type(index)
    val parameters = type.params.size
    val results = type.results.size
    val declared = function.locals.size
    val stack = store.stack
    val counters = store.controller.signals.counters
    if (arguments == null) counters?.regions?.call(stack.frames.last(), this, functionIndex)
    val base = if (tail) {
        stack.releaseLastFrame()
    } else {
        stack.values.size - if (arguments == null) parameters else 0
    }

    stack.ensureCallCapacity(parameters, declared)
    val plan = store.code.planFor(function.body, module, functionIndex)
    if (counters != null) counters.select(function.body, plan).entries++
    if (arguments == null && !tail && store.compiled?.covers(module, functionIndex) != true) {
        val short = plan.inlinePlan
        if (short != null && results == short.results && tryInlineCall(short, base, parameters, declared)) {
            counters?.regions?.direct(this, functionIndex, function.body, short.cost,
                if (short is IndexedAccess) short.tier else RegionTier.Inline)
            return
        }
        if (counters?.regions != null && short is IndexedAccess) {
            counters.regions.direct(this, functionIndex, function.body, null, short.tier)
        }
        val program = plan.registers
        if (program != null && program.tryDirectCall(this, base, functionIndex, function.body)) return
    }

    appendGuestFrame(functionIndex, function, type, plan, base, tail, arguments)
}

/** A paid call needs an actual frame on deoptimization. Never dispatch or inline it again. */
internal fun Instance.restoreGuestCall(functionIndex: Int) {
    val index = functionIndex - module.importedFunctionCount
    val function = module.localFunctions[index]
    val type = module.localFunctions.type(index)
    val base = store.stack.values.size - type.params.size
    val plan = store.code.planFor(function.body, module, functionIndex)
    appendGuestFrame(functionIndex, function, type, plan, base, false, null)
}

private fun Instance.appendGuestFrame(
    functionIndex: Int, function: Function, type: FuncType, plan: BodyPlan, base: Int, tail: Boolean, arguments: List<Value>?,
) {
    val parameters = type.params.size
    val results = type.results.size
    val declared = function.locals.size
    val stack = store.stack
    val localsBase = stack.locals.size
    if (arguments == null) {
        stack.values.moveTopTo(stack.locals, parameters)
    } else {
        for (argument in arguments) stack.locals.addLast(argument)
    }
    if (tail) stack.values.truncate(base)
    if (declared != 0) stack.locals.appendZeroLocals(functionIndex, function.locals, module)

    val root = stack.acquireControl(
        kind = ControlKind.Function,
        body = function.body,
        pc = 0,
        stackBase = base,
        parameterCount = 0,
        resultCount = results,
        labelArity = results,
        bodyPlan = plan,
    )
    val frame = stack.acquireFrame(
        instance = this,
        functionIndex = functionIndex,
        type = type,
        localsBase = localsBase,
        localCount = parameters + declared,
        stackBase = base,
        root = root,
    )
    stack.frames.addLast(frame)
    store.config.listener?.onCallStarted(this, functionIndex, stack.locals.toList(localsBase, parameters))
}

/**
 * The call checkpoint and capacity checks have already run. Keep the arguments and
 * the countdown intact on any miss so the real frame can pause or fault at its source PC.
 */
private fun Instance.tryInlineCall(read: InlinePlan, base: Int, parameters: Int, declared: Int): Boolean {
    val config = store.config
    val meter = store.meter
    if (config.listener != null || meter.costs != null) return false
    val checked = config.checkpointMode == CheckpointMode.Enabled
    var cost = read.cost
    if (checked && meter.remaining <= cost) return false
    val values = store.stack.values
    when (read) {
        is IndexedAccess -> return tryIndexedAccess(read, base, checked)
        is InlinePlan.Argument -> {
            if (read.index >= parameters) return false
            if (read.index != 0) values.copyTo(base + read.index, values, base)
            if (parameters > 1) values.truncate(base + 1)
        }
        is InlinePlan.Field -> {
            if (parameters != 1) return false
            val struct = (values.last() as? Value.Ref.Gc)?.value as? StructObject ?: return false
            if (read.cast != null && !values.lastMatchesReference(module, read.cast)) return false
            values.dropLast(1)
            struct.pushTo(read.index, values, read.signed)
        }
        is InlinePlan.Global -> {
            if (base >= config.limits.maxValueStackSlots) return false
            val value = globals[read.index].value
            values.truncate(base)
            values.addLast(value)
        }
        is InlinePlan.ReturnIfZero -> {
            if (base >= config.limits.maxValueStackSlots || (globals[read.index].value as Value.I32).v != 0) return false
            values.truncate(base)
        }
        is InlinePlan.ArraySize -> {
            if (parameters != 1) return false
            val struct = (values.last() as? Value.Ref.Gc)?.value as? StructObject ?: return false
            val array = (struct.reference(read.index) as? Value.Ref.Gc)?.value as? ArrayObject ?: return false
            values.dropLast(1)
            values.addLastI32(array.size)
        }
        is InlinePlan.FieldIfNull -> {
            if (parameters != 1) return false
            val struct = (values.last() as? Value.Ref.Gc)?.value as? StructObject ?: return false
            val through = read.throughLastCall
            if (through != 0) {
                // Both getters reuse one local and one frame, each in addition to this call.
                if (store.stack.frames.size >= config.limits.maxFrames - 1 ||
                    store.stack.locals.size + parameters + declared >= config.limits.maxLocalStackSlots ||
                    checked && store.controller.signals.pending
                ) return false
            }
            if (!struct.reference(read.test).isNullRef()) return false
            if (through != 0 && checked) {
                if (store.controller.signals.pending) return false
                // The entire path fits this slice. Settle both pure calls together and start
                // the next countdown at the last call, exactly as if it had dispatched.
                meter.remaining -= through
                meter.arrive(beforeInstruction = false)
                meter.renew()
                cost -= through
            }
            if (through != 0) {
                // Only a successful guard replaces both calls. A miss dispatches them normally.
                val counters = store.controller.signals.counters
                if (counters != null) {
                    val imports = module.importedFunctionCount
                    counters.select(module.localFunctions[read.testGetter - imports].body).entries++
                    counters.select(module.localFunctions[read.valueGetter - imports].body).entries++
                }
            }
            values.dropLast(1)
            struct.pushTo(read.index, values, read.signed)
        }
    }
    if (checked) meter.remaining -= cost
    return true
}

private fun resolveIndirect(
    instance: Instance,
    tableIndex: Int,
    stack: RuntimeValueStack,
): Value.Ref.Func {
    val table = instance.tables[tableIndex]
    val rawIndex = popIndex(stack, table.indexType)
    if (rawIndex >= table.size.toULong()) {
        throw ExecutionTrap.undefinedElement(rawIndex.saturatedInt(), table.size)
    }
    val elementIndex = rawIndex.toInt()
    val reference = table.get(elementIndex)
    if (reference.isNullRef()) throw ExecutionTrap.indirectNull()
    return reference as Value.Ref.Func
}

private fun checkFunctionType(
    callingInstance: Instance,
    targetInstance: Instance,
    functionIndex: Int,
    expectedTypeIndex: Int,
) {
    if (targetInstance.store !== callingInstance.store) {
        throw LinkException("cross-instance guest call requires both instances to share a Store")
    }
    if (functionIndex !in 0 until targetInstance.functionCount) {
        throw LinkException("unknown guest function $functionIndex")
    }
    val expected = callingInstance.module.functionTypeByTypeIndex(expectedTypeIndex)
    val actual = targetInstance.functionType(functionIndex)
    val actualModule = targetInstance.functionTypeContext(functionIndex)
    if (!functionTypeMatches(actualModule, actual, callingInstance.module, expected)) {
        throw ExecutionTrap.indirectTypeMismatch(
            expectedTypeIndex,
            targetInstance.module.functionTypeIndex(functionIndex),
        )
    }
}
