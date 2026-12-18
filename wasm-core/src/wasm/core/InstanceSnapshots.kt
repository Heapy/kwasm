package io.heapy.kwasm

import io.heapy.kwasm.binary.DataMode
import io.heapy.kwasm.binary.ElementMode
import io.heapy.kwasm.binary.ElementSegment
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Mutability

private val Instance.snapshotGlobals: List<GlobalInstance> get() = globals.distinctBindings(imports.aliases.globals)

internal fun Instance.captureRuntimeSnapshot(copyMemories: Boolean): RuntimeInstanceSnapshot =
    RuntimeInstanceSnapshot(
        aliases = imports.aliases,
        memories = if (copyMemories) snapshotMemories.map { RuntimeMemorySnapshot(it.data()) } else emptyList(),
        tables = snapshotTables.map { table ->
            RuntimeTableSnapshot(List(table.size, table::get))
        },
        globals = snapshotGlobals.map { it.value },
        elementSegmentsDropped = elementSegments.map { it.isEmpty() },
        dataPayloads = dataSegments.map { RuntimeMemorySnapshot(it) },
        elementValues = buildMap {
            elementSegments.forEachIndexed { index, values ->
                if (values.isNotEmpty() && module.elementSegments[index].requiresValues()) {
                    put(index, RuntimeTableSnapshot(values.asList()))
                }
            }
        },
    )

internal fun Instance.validateRuntimeSnapshot(snapshot: RuntimeInstanceSnapshot) {
    val memories = snapshotMemories
    val tables = snapshotTables
    val globals = snapshotGlobals
    if (snapshot.memories.size != memories.size) {
        throw SnapshotStateException(
            "snapshot has ${snapshot.memories.size} memories; instance has ${memories.size}",
        )
    }
    if (snapshot.tables.size != tables.size) {
        throw SnapshotStateException(
            "snapshot has ${snapshot.tables.size} tables; instance has ${tables.size}",
        )
    }
    val snapshotGlobals = snapshot.globals(this)
    if (snapshotGlobals.size != globals.size) {
        throw SnapshotStateException(
            "snapshot has ${snapshotGlobals.size} globals; instance has ${globals.size}",
        )
    }
    if (snapshot.elementSegmentsDropped.size != elementSegments.size) {
        throw SnapshotStateException(
            "snapshot has ${snapshot.elementSegmentsDropped.size} element segments; " +
                "instance has ${elementSegments.size}",
        )
    }
    if (snapshot.elementValues.keys.any { it !in elementSegments.indices }) {
        throw SnapshotStateException("unknown element segment in snapshot")
    }
    snapshot.elementSegmentsDropped.forEachIndexed { index, dropped ->
        val original = module.elementSegments[index]
        val saved = snapshot.elementValues[index]
        if (!dropped && (original.mode !is ElementMode.Passive || original.exprs.isEmpty())) {
            throw SnapshotStateException("element segment $index cannot be live")
        }
        if ((saved != null) != (!dropped && original.requiresValues())) {
            throw SnapshotStateException("inconsistent passive values for element segment $index")
        }
        if (saved != null) {
            val type = (original.mode as ElementMode.Passive).type
            if (saved.size != original.exprs.size) {
                throw SnapshotStateException("element segment $index has the wrong number of values")
            }
            saved.values(this).forEachIndexed { slot, value ->
                if (!value.matches(type, module)) {
                    throw SnapshotStateException("element segment $index value $slot does not match $type")
                }
            }
        }
    }
    val snapshotDataSegments = snapshot.dataPayloads
    if (snapshotDataSegments.size != dataSegments.size) {
        throw SnapshotStateException(
            "snapshot has ${snapshotDataSegments.size} data segments; instance has ${dataSegments.size}",
        )
    }

    snapshot.memories.forEachIndexed { index, memory ->
        memories[index].validateSnapshotMemory(memory)
    }
    snapshot.tables.forEachIndexed { index, table ->
        val values = table.values(this)
        tables[index].validateSnapshotRefs(values)
        values.forEachIndexed { elementIndex, value ->
            validateSnapshotValue(value) { "table $index element $elementIndex" }
        }
    }
    snapshotGlobals.forEachIndexed { index, value ->
        if (!globals[index].accepts(value)) {
            throw SnapshotStateException(
                "global $index has ${value.valueType()}, expected ${globals[index].type.type}",
            )
        }
        validateSnapshotValue(value) { "global $index" }
        if (isImportedConstant(index, globals[index]) && !globals[index].value.sameSnapshotValue(value)) {
            throw SnapshotStateException("immutable imported global $index differs from the snapshot")
        }
    }
    snapshotDataSegments.forEachIndexed { index, bytes ->
        val original = module.dataSegments[index]
        if (bytes.size != 0 && (original.mode !is DataMode.Passive || !bytes.matches(original))) {
            throw SnapshotStateException(
                "data segment $index must be dropped or contain its exact passive payload",
            )
        }
    }
}

private fun Instance.isImportedConstant(index: Int, global: GlobalInstance): Boolean =
    index < imports.globals.size - imports.aliases.globals.size && global.type.mutability == Mutability.CONST

internal fun Instance.restoreRuntimeSnapshot(snapshot: RuntimeInstanceSnapshot, freshInstance: Boolean) {
    val memories = snapshotMemories
    val tables = snapshotTables
    val globals = snapshotGlobals
    snapshot.memories.forEachIndexed { index, memory ->
        memories[index].restoreSnapshotMemory(memory, freshInstance)
    }
    snapshot.tables.forEachIndexed { index, table ->
        tables[index].restoreSnapshotRefs(table.values(this))
    }
    snapshot.globals(this).forEachIndexed { index, value ->
        val global = globals[index]
        if (!isImportedConstant(index, global)) global.restoreSnapshotValue(value)
    }
    snapshot.elementSegmentsDropped.forEachIndexed { index, dropped ->
        val original = module.elementSegments[index]
        val saved = snapshot.elementValues[index]
        elementSegments[index] = when {
            dropped -> emptyArray()
            saved != null -> saved.values(this).toTypedArray()
            // Validation restricts this path to local functions and nulls.
            else -> evaluateElements(original, original.mode as ElementMode.Passive, ConstExprEvaluator(this))
        }
    }
    snapshot.dataPayloads.forEachIndexed { index, bytes ->
        val original = module.dataSegments[index]
        dataSegments[index] = if (bytes.size == 0) original.dropped() else original
    }
}

private fun evaluateElements(
    segment: ElementSegment,
    mode: ElementMode.Passive,
    evaluator: ConstExprEvaluator,
): Array<Value.Ref> =
    Array(segment.exprs.size) { evaluator.evalRef(segment.exprs[it], mode.type) }

private fun ElementSegment.requiresValues(): Boolean = exprs.any { expression ->
    when (expression.singleOrNull()) {
        is Instr.RefFunc, is Instr.RefNull -> false
        else -> true
    }
}
