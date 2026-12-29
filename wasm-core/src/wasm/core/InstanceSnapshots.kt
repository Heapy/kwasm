package io.heapy.kwasm

import io.heapy.kwasm.binary.DataMode
import io.heapy.kwasm.binary.ElementMode
import io.heapy.kwasm.binary.ElementSegment
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Mutability

private val Instance.snapshotGlobals: List<GlobalInstance> get() = globals.distinctBindings(imports.aliases.globals)

/** Assign each bound object to its first occurrence, including storage supplied by the host. */
@InternalKwasmApi
public class GraphStorage internal constructor(
    public val memories: List<MemoryInstance>,
    public val tables: List<TableInstance>,
    public val globals: List<GlobalInstance>,
) {
    public companion object {
        public fun owners(instances: List<Instance>): List<GraphStorage> {
            val memories = mutableSetOf<MemoryInstance>()
            val tables = mutableSetOf<TableInstance>()
            val globals = mutableSetOf<GlobalInstance>()
            return instances.map { member ->
                GraphStorage(
                    member.memories.filter(memories::add),
                    member.tables.filter(tables::add),
                    member.globals.filter(globals::add),
                )
            }
        }
    }
}

// Imports in a component graph refer to storage owned by an earlier member.
private fun Instance.savedMemories(local: Boolean) = if (local) memories.drop(imports.memories.size) else snapshotMemories
private fun Instance.savedTables(local: Boolean) = if (local) tables.drop(imports.tables.size) else snapshotTables
private fun Instance.savedGlobals(local: Boolean) = if (local) globals.drop(imports.globals.size) else snapshotGlobals

internal fun Instance.captureRuntimeSnapshot(
    copyMemories: Boolean,
    local: Boolean = false,
    storage: GraphStorage? = null,
): RuntimeInstanceSnapshot =
    RuntimeInstanceSnapshot(
        aliases = imports.aliases,
        memories = if (copyMemories) (storage?.memories ?: savedMemories(local)).map { it.snapshotMemory() } else emptyList(),
        tables = (storage?.tables ?: savedTables(local)).map { table ->
            RuntimeTableSnapshot(List(table.size, table::get))
        },
        globals = (storage?.globals ?: savedGlobals(local)).map { it.value },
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

/** Owns all replacement buffers so installing a checked snapshot requires only swaps and counters. */
internal fun interface PreparedStorage {
    fun install()
}

internal fun Instance.prepareSnapshotStorage(
    snapshot: RuntimeInstanceSnapshot,
    freshInstance: Boolean,
    local: Boolean = false,
    storage: GraphStorage? = null,
): PreparedStorage {
    val memories = storage?.memories ?: savedMemories(local)
    val tables = storage?.tables ?: savedTables(local)
    val globals = storage?.globals ?: savedGlobals(local)
    fun constant(index: Int, global: GlobalInstance): Boolean = when {
        storage != null -> global.type.mutability == Mutability.CONST && global in imports.globals
        local -> false
        else -> isImportedConstant(index, global)
    }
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
    val evaluator = ConstExprEvaluator(this)
    val elements = snapshot.elementSegmentsDropped.mapIndexed { index, dropped ->
        val original = module.elementSegments[index]
        val saved = snapshot.elementValues[index]
        if (!dropped && (original.mode !is ElementMode.Passive || original.exprs.isEmpty())) {
            throw SnapshotStateException("element segment $index cannot be live")
        }
        if ((saved != null) != (!dropped && original.requiresValues())) {
            throw SnapshotStateException("inconsistent passive values for element segment $index")
        }
        if (dropped) return@mapIndexed emptyArray<Value.Ref>()
        val type = (original.mode as ElementMode.Passive).type
        if (saved == null) {
            // The compact form is only used for local functions and nulls.
            Array(original.exprs.size) { evaluator.evalRef(original.exprs[it]) }
        } else {
            if (saved.size != original.exprs.size) {
                throw SnapshotStateException("element segment $index has the wrong number of values")
            }
            val values = saved.values(this)
            values.forEachIndexed { slot, value ->
                if (!value.matches(type, module)) {
                    throw SnapshotStateException("element segment $index value $slot does not match $type")
                }
            }
            values.toTypedArray()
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
    val tableUpdates = snapshot.tables.mapIndexed { index, table ->
        val values = table.values(this)
        values.forEachIndexed { elementIndex, value ->
            validateSnapshotValue(value) { "table $index element $elementIndex" }
        }
        tables[index].prepareSnapshotRefs(values)
    }
    snapshotGlobals.forEachIndexed { index, value ->
        if (!globals[index].accepts(value)) {
            throw SnapshotStateException(
                "global $index has ${value.valueType()}, expected ${globals[index].type.type}",
            )
        }
        validateSnapshotValue(value) { "global $index" }
        if (constant(index, globals[index]) && !globals[index].value.sameSnapshotValue(value)) {
            throw SnapshotStateException("immutable imported global $index differs from the snapshot")
        }
    }
    val data = snapshotDataSegments.mapIndexed { index, bytes ->
        val original = module.dataSegments[index]
        if (bytes.size != 0 && (original.mode !is DataMode.Passive || !bytes.matches(original))) {
            throw SnapshotStateException(
                "data segment $index must be dropped or contain its exact passive payload",
            )
        }
        if (bytes.size == 0) original.dropped() else original
    }
    // Allocate the largest buffers last, after checking smaller sections and all memory sizes.
    val memoryUpdates = snapshot.memories.mapIndexed { index, memory ->
        memories[index].prepareSnapshotBytes(memory, freshInstance)
    }
    return PreparedStorage {
        for (update in memoryUpdates) update.install()
        for (update in tableUpdates) update.install()
        snapshotGlobals.forEachIndexed { index, value ->
            val global = globals[index]
            if (!constant(index, global)) global.installSnapshotValue(value)
        }
        elements.forEachIndexed { index, values -> elementSegments[index] = values }
        data.forEachIndexed { index, segment -> dataSegments[index] = segment }
    }
}

private fun Instance.isImportedConstant(index: Int, global: GlobalInstance): Boolean =
    index < imports.globals.size - imports.aliases.globals.size && global.type.mutability == Mutability.CONST

private fun ElementSegment.requiresValues(): Boolean = exprs.any { expression ->
    when (expression.singleOrNull()) {
        is Instr.RefFunc, is Instr.RefNull -> false
        else -> true
    }
}
