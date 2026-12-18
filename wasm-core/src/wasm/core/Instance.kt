package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.DataMode
import io.heapy.kwasm.binary.DataSegment
import io.heapy.kwasm.binary.ElementMode
import io.heapy.kwasm.binary.ElementSegment
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.frozen
import io.heapy.kwasm.binary.functionTypeMatches
import io.heapy.kwasm.binary.functionTypesEquivalent
import io.heapy.kwasm.binary.normalizeRefType

internal class FlatDirectCallTable(
    val importedFunctionCount: Int,
    val functions: Array<Function>,
    val types: Array<FuncType>,
    val parameterCounts: IntArray,
    val functionNames: Array<String?>,
)

/**
 * A resolved module instance: holds runtime state (memories, tables, globals)
 * plus the resolved function index space (imports followed by locals).
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class Instance private constructor(
    public val store: Store,
    public val module: Module,
    public val imports: ResolvedImports,
    initialize: Boolean,
) {
    public constructor(store: Store, module: Module, imports: ResolvedImports) :
        this(store, module, imports, initialize = true)

    public constructor(module: Module, imports: ResolvedImports = ResolvedImports()) :
        this(Store(), module, imports)

    // An instance can only point to already constructed instances. Freeze the
    // bindings and remember the terminal address of each alias once, at link
    // time. Plain host imports need no address table.
    private val targets = if (imports.functions.any { it.guestAddress != null }) {
        arrayOfNulls<GuestFunctionAddress>(imports.functions.size)
    } else null

    init {
        validateResolvedImports()
        store.storage.preflight(module, imports)
    }

    internal val flatDirectCalls: FlatDirectCallTable? =
        if (USE_FLAT_DIRECT_CALL_METADATA) buildFlatDirectCallTable() else null

    internal val gcOwner = GcOwner(module.typeSpace)

    public val memories: List<MemoryInstance> =
        bindings(imports.memories, module.memories) { MemoryInstance(it.type) }
    public val tables: List<TableInstance> =
        bindings(imports.tables, module.tables) { TableInstance(it.type, module) }
    public val globals: List<GlobalInstance> =
        bindings(imports.globals, module.globals) { GlobalInstance(it.type, module) }
    public val tags: List<TagInstance> =
        bindings(imports.tags, module.tags) { TagInstance(module.functionTypeByTypeIndex(it.typeIndex), module) }
    // Passive element instances retain the references computed at instantiation.
    internal val elementSegments: MutableList<Array<Value.Ref>> = MutableList(module.elementSegments.size) { emptyArray() }
    internal val dataSegments: MutableList<DataSegment> = module.dataSegments.toMutableList()

    /** Absolute function index space: host imports first, then locals. */
    public val functionCount: Int
        get() = imports.functions.size + module.functions.size

    public fun isImportedFunction(absIndex: Int): Boolean = absIndex < imports.functions.size

    internal fun guestTarget(importIndex: Int): GuestFunctionAddress? = targets?.get(importIndex)

    private fun buildFlatDirectCallTable(): FlatDirectCallTable {
        val importedFunctionCount = imports.functions.size
        val functions = module.functions.toTypedArray()
        val types = Array(functions.size) { index ->
            module.functionTypeByTypeIndex(functions[index].typeIndex)
        }
        val functionNames = arrayOfNulls<String>(functions.size)
        val names = module.nameSection?.functionNames
        for (index in functions.indices) {
            functionNames[index] = names?.get(importedFunctionCount + index)
        }
        return FlatDirectCallTable(
            importedFunctionCount = importedFunctionCount,
            functions = functions,
            types = types,
            parameterCounts = IntArray(types.size) { types[it].params.size },
            functionNames = functionNames,
        )
    }

    init {
        if (initialize) initializeState()
        store.register(this)
        if (initialize) markImportsBound()
    }

    internal fun markImportsBound() {
        imports.globals.forEach { it.markImported() }
    }

    private fun initializeState() {
        try {
            store.gcHeap.checkBoundary(initializing = this)
            initializeGlobals()
            initializeTables()
            initializeDataSegments()
        } catch (failure: WasmInstantiationException) {
            throw failure
        } catch (trap: WasmTrap) {
            throw InstantiationFailure(trap.message ?: trap.kind.specMessage, trap)
        } catch (failure: RuntimeException) {
            throw InstantiationFailure(failure.message ?: "runtime initialization failed", failure)
        }
    }

    private fun validateResolvedImports() {
        validateImportCount("function", module.importedFunctionCount, imports.functions.size)
        validateImportCount("memory", module.importedMemoryCount, imports.memories.size)
        validateImportCount("table", module.importedTableCount, imports.tables.size)
        validateImportCount("global", module.importedGlobalCount, imports.globals.size)
        validateImportCount("tag", module.importedTagCount, imports.tags.size)

        var functionIndex = 0
        var memoryIndex = 0
        var tableIndex = 0
        var globalIndex = 0
        var tagIndex = 0
        module.imports.forEach { import ->
            when (val desc = import.desc) {
                is ImportDesc.Function -> {
                    val expected = module.functionTypeByTypeIndex(desc.typeIndex)
                    val index = functionIndex++
                    val resolved = imports.functions[index]
                    resolved.guestAddress?.let { address ->
                        checkNotNull(targets)[index] = resolveAlias(import, address, resolved.type)
                    }
                    val actual = functionType(index)
                    if (!functionTypeMatches(functionTypeContext(index), actual, module, expected)) {
                        incompatibleImport(import, expected, actual)
                    }
                }
                is ImportDesc.Memory -> {
                    val actual = imports.memories[memoryIndex++]
                    val expected = desc.type.limits
                    val validMaximum =
                        expected.max == null || actual.maxPages?.let { it <= expected.max } == true
                    if (
                        actual.indexType != expected.indexType ||
                        actual.sizeInPages < expected.min ||
                        !validMaximum
                    ) {
                        incompatibleImport(import, desc.type, "runtime memory")
                    }
                }
                is ImportDesc.Table -> {
                    imports.tables[tableIndex++].checkImport(import, desc.type, module)
                }
                is ImportDesc.Global -> {
                    imports.globals[globalIndex++].checkImport(import, desc.type, module)
                }
                is ImportDesc.Tag -> {
                    val expected = module.functionTypeByTypeIndex(desc.typeIndex)
                    val actual = imports.tags[tagIndex++]
                    if (!functionTypesEquivalent(module, expected, actual.typeContext, actual.type)) {
                        incompatibleImport(import, expected, actual.type)
                    }
                }
            }
        }
    }

    private fun resolveAlias(
        import: Import,
        address: GuestFunctionAddress,
        signature: FuncType,
    ): GuestFunctionAddress {
        if (address.instance.store !== store) {
            throw LinkException("guest function belongs to another store", import.module, import.field)
        }
        val target = address.instance
        val index = address.functionIndex
        if (index !in 0 until target.functionCount) {
            throw LinkException("unknown guest function $index", import.module, import.field)
        }
        val terminal = if (target.isImportedFunction(index)) target.guestTarget(index) ?: address else address
        val context = terminal.instance.functionTypeContext(terminal.functionIndex)
        val type = terminal.instance.functionType(terminal.functionIndex)
        if (signature !== type && !functionTypesEquivalent(context, signature, context, type)) {
            incompatibleImport(import, type, signature)
        }
        return terminal
    }

    private fun validateImportCount(kind: String, expected: Int, actual: Int) {
        if (actual != expected) {
            throw LinkException("expected $expected $kind imports, received $actual")
        }
    }

    private fun incompatibleImport(import: Import, expected: Any, actual: Any): Nothing =
        throw LinkException(
            "incompatible import: expected $expected, found $actual",
            import.module,
            import.field,
        )

    private fun initializeGlobals() {
        val evaluator = ConstExprEvaluator(this)
        val importedCount = imports.globals.size
        module.globals.forEachIndexed { i, g ->
            val v = evaluator.eval(g.init, g.type.type)
            globals[importedCount + i].init(v)
        }
    }

    private fun initializeTables() {
        val evaluator = ConstExprEvaluator(this)
        module.tables.forEachIndexed { index, declaration ->
            val table = tables[imports.tables.size + index]
            val initial = evaluator.evalRef(declaration.init, declaration.type.element)
            table.fillRange(0, initial, table.size)
        }
        module.elementSegments.forEachIndexed { segmentIndex, seg ->
            when (val mode = seg.mode) {
                is ElementMode.Active -> {
                    val table = tables[mode.tableIndex]
                    val offset = when (table.indexType) {
                        IndexType.I32 -> (evaluator.eval(mode.offset, ValType.I32) as Value.I32).v.toUInt().toULong()
                        IndexType.I64 -> (evaluator.eval(mode.offset, ValType.I64) as Value.I64).v.toULong()
                    }
                    val tableSize = table.size.toULong()
                    val elementCount = seg.exprs.size.toULong()
                    if (elementCount > tableSize || offset > tableSize - elementCount) {
                        val firstInvalid = if (offset >= tableSize) offset else tableSize
                        throw ExecutionTrap.oobTable(
                            if (firstInvalid > Int.MAX_VALUE.toULong()) {
                                Int.MAX_VALUE
                            } else {
                                firstInvalid.toInt()
                            },
                            table.size,
                        )
                    }
                    // Each active segment is atomic. Earlier segments targeting
                    // an imported table remain visible after instantiation
                    // fails, but a failing segment must not leave a partial
                    // prefix behind.
                    val values = evaluateElementRoots(segmentIndex, seg, seg.activeType ?: FuncRefType, evaluator)
                    elementSegments[segmentIndex] = emptyArray()
                    values.forEachIndexed { i, refValue ->
                        table.set((offset + i.toULong()).toInt(), refValue)
                    }
                }
                is ElementMode.Passive -> {
                    evaluateElementRoots(segmentIndex, seg, mode.type, evaluator)
                }
                // Active and declarative segments remain empty after instantiation.
                is ElementMode.Declarative -> Unit
            }
        }
    }

    // Keep the initialized prefix visible to a pressure trace during the next constant expression.
    private fun evaluateElementRoots(
        index: Int,
        segment: ElementSegment,
        type: RefType,
        evaluator: ConstExprEvaluator,
    ): Array<Value.Ref> {
        val values = Array<Value.Ref>(segment.exprs.size) { Value.NULL_GC }
        elementSegments[index] = values
        for (i in values.indices) values[i] = evaluator.evalRef(segment.exprs[i], type)
        return values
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

    private fun initializeDataSegments() {
        val evaluator = ConstExprEvaluator(this)
        module.dataSegments.forEachIndexed { segmentIndex, seg ->
            when (val mode = seg.mode) {
                is DataMode.Active -> {
                    val mem = memories[mode.memoryIndex]
                    val address = when (mem.indexType) {
                        IndexType.I32 ->
                            (evaluator.eval(mode.offset, ValType.I32) as Value.I32).v.toUInt().toULong()
                        IndexType.I64 ->
                            (evaluator.eval(mode.offset, ValType.I64) as Value.I64).v.toULong()
                    }
                    if (
                        seg.rawInit.size > mem.byteSize ||
                        address > (mem.byteSize - seg.rawInit.size).toULong()
                    ) {
                        throw ExecutionTrap.oobMemory(
                            if (address > Long.MAX_VALUE.toULong()) Long.MAX_VALUE else address.toLong(),
                            seg.rawInit.size,
                        )
                    }
                    seg.rawInit.copyInto(mem.data(), address.toInt())
                    // Active data is no longer observable by memory.init after
                    // the instantiation expression has initialized memory.
                    dataSegments[segmentIndex] = seg.dropped()
                }
                DataMode.Passive -> Unit
            }
        }
    }

    /** Run the start function if present. */
    public suspend fun runStart() {
        val s = module.startFunction ?: return
        invokeFunction(s)
    }

    public fun functionType(absIndex: Int): FuncType {
        val imported = imports.functions
        return if (absIndex < imported.size) {
            val target = guestTarget(absIndex)
            if (target == null) imported[absIndex].type else target.instance.functionType(target.functionIndex)
        } else {
            val local = module.functions[absIndex - imported.size]
            module.functionTypeByTypeIndex(local.typeIndex)
        }
    }

    /** Module whose type-index space owns [functionType]'s indexed references. */
    internal fun functionTypeContext(absIndex: Int): Module? {
        if (absIndex !in 0 until functionCount) throw LinkException("unknown guest function $absIndex")
        if (!isImportedFunction(absIndex)) return module
        val target = guestTarget(absIndex) ?: return imports.functions[absIndex].resolvedTypeContext(module)
        return target.instance.functionTypeContext(target.functionIndex)
    }

    /** Call a host-imported function by absolute index. */
    internal suspend fun callHost(absIndex: Int, args: List<Value>): List<Value> {
        val function = imports.functions[absIndex].fn
        return if (function is CallerAwareHostFunctionAdapter) {
            function.delegate.call(
                context = HostCallContext(this, absIndex),
                args = args,
            )
        } else {
            function.call(args)
        }
    }

    /** Resolve an export by name, or null if absent. */
    public fun export(name: String): Export? = module.export(name)

    public fun exportedFunction(name: String): ExportedFunction? {
        val function = (export(name)?.desc as? ExportDesc.Function) ?: return null
        return ExportedFunction(functionType(function.index), this, function.index)
    }

    public fun exportedMemory(name: String): MemoryInstance? =
        (export(name)?.desc as? ExportDesc.Memory)?.let { memories[it.index] }

    public fun exportedTable(name: String): TableInstance? =
        (export(name)?.desc as? ExportDesc.Table)?.let { tables[it.index] }

    public fun exportedGlobal(name: String): GlobalInstance? =
        (export(name)?.desc as? ExportDesc.Global)?.let { globals[it.index] }

    public fun exportedTag(name: String): TagInstance? =
        (export(name)?.desc as? ExportDesc.Tag)?.let { tags[it.index] }

    public suspend fun invoke(
        exportName: String,
        arguments: List<Value> = emptyList(),
    ): List<Value> {
        val export = export(exportName)
            ?: throw LinkException("unknown export '$exportName'")
        val function = export.desc as? ExportDesc.Function
            ?: throw LinkException("export '$exportName' is not a function")
        return invokeFunction(function.index, arguments)
    }

    /** Continue the heap frames installed by snapshot restoration. */
    public suspend fun resume(): List<Value> = resumeExecution()

    @InternalKwasmApi
    public val snapshotMemories: List<MemoryInstance> get() = memories.distinctBindings(imports.aliases.memories)
    @InternalKwasmApi
    public val snapshotTables: List<TableInstance> get() = tables.distinctBindings(imports.aliases.tables)
    private val snapshotGlobals: List<GlobalInstance> get() = globals.distinctBindings(imports.aliases.globals)

    internal fun captureRuntimeSnapshot(copyMemories: Boolean): RuntimeInstanceSnapshot =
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

    internal fun validateRuntimeSnapshot(snapshot: RuntimeInstanceSnapshot) {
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

    private fun isImportedConstant(index: Int, global: GlobalInstance): Boolean =
        index < imports.globals.size - imports.aliases.globals.size && global.type.mutability == Mutability.CONST

    internal fun restoreRuntimeSnapshot(snapshot: RuntimeInstanceSnapshot, freshInstance: Boolean) {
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

    /**
     * Bind detached heap nodes produced by the portable snapshot codec and
     * validate every value reachable through GC objects and exception payloads.
     *
     * This walk is iterative so hostile cyclic/deep graphs cannot consume the
     * host call stack. It mutates only the decoded graph, never live instance
     * state; [Store] still performs its full validation before installation.
     */
    internal fun rebindAndValidateSnapshotGraph(snapshot: RuntimeStoreSnapshot) {
        val queue = SnapshotGraphQueue(this)
        snapshot.instance.tables.forEachIndexed { tableIndex, table ->
            table.values().forEachIndexed { elementIndex, value ->
                queue.add(value) { "table $tableIndex element $elementIndex" }
            }
        }
        snapshot.instance.elementValues.forEach { (index, segment) ->
            segment.values().forEachIndexed { slot, value ->
                queue.add(value) { "element segment $index value $slot" }
            }
        }
        snapshot.instance.globals().forEachIndexed { index, value ->
            queue.add(value) { "global $index" }
        }
        snapshot.valueStack().forEachIndexed { index, value ->
            queue.add(value) { "value stack slot $index" }
        }
        snapshot.frames.forEachIndexed { frameIndex, frame ->
            frame.locals().forEachIndexed { localIndex, value ->
                queue.add(value) { "frame $frameIndex local $localIndex" }
            }
            frame.controls.forEachIndexed { controlIndex, control ->
                control.caughtException?.let { exception ->
                    queue.add(Value.Ref.Exn(exception)) {
                        "frame $frameIndex control $controlIndex caught exception"
                    }
                }
            }
        }
        snapshot.pendingImport?.arguments()?.forEachIndexed { index, value ->
            queue.add(value) { "pending import argument $index" }
        }

        while (queue.pending.isNotEmpty()) {
            val location = queue.pending.removeFirst()
            when (val value = location.reference) {
                is Value.Ref.Gc -> {
                    val objectValue = value.value ?: continue
                    val originalOwner = objectValue.owner
                    if (originalOwner != null && originalOwner !== gcOwner) {
                        throw SnapshotStateException(
                            "$location belongs to a different instance",
                        )
                    }
                    objectValue.owner = gcOwner
                    when (objectValue) {
                        is StructObject -> {
                            val type = module.types.getOrNull(objectValue.typeIndex)
                                as? StructType
                                ?: throw SnapshotStateException(
                                    "$location refers to non-struct type ${objectValue.typeIndex}",
                                )
                            if (objectValue.fields.size != type.fields.size) {
                                throw SnapshotStateException(
                                    "$location has ${objectValue.fields.size} fields; " +
                                        "type ${objectValue.typeIndex} has ${type.fields.size}",
                                )
                            }
                            if (!objectValue.fields.hasLayoutOf(type)) {
                                throw SnapshotStateException("$location has an incompatible struct layout")
                            }
                            for (index in type.layout.referenceIndices) {
                                val raw = objectValue.fields.reference(index)
                                val fieldValue = raw.bindSnapshotFunction(this)
                                if (fieldValue !== raw) objectValue.fields[index] = fieldValue
                                val expected = type.fields[index].storage.snapshotValueType()
                                if (!snapshotGraphValueMatches(fieldValue, expected)) {
                                    throw SnapshotStateException(
                                        "$location field $index has ${fieldValue.valueType()}, " +
                                            "expected $expected",
                                    )
                                }
                                queue.add(fieldValue, location) { "field $index" }
                            }
                        }
                        is ArrayObject -> {
                            if (objectValue.elements.size > store.config.limits.maxGcArrayElements) {
                                throw SnapshotStateException("$location exceeds the per-array element limit")
                            }
                            val type = module.types.getOrNull(objectValue.typeIndex)
                                as? ArrayType
                                ?: throw SnapshotStateException(
                                    "$location refers to non-array type ${objectValue.typeIndex}",
                                )
                            if (objectValue.elements.storage != type.field.storage) {
                                throw SnapshotStateException("$location has incompatible array storage")
                            }
                            if (objectValue.elements.isNumeric) continue
                            val expected = type.field.storage.snapshotValueType()
                            objectValue.elements.forEachIndexed { index, raw ->
                                val element = raw.bindSnapshotFunction(this)
                                if (element !== raw) objectValue.elements[index] = element
                                if (!snapshotGraphValueMatches(element, expected)) {
                                    throw SnapshotStateException(
                                        "$location element $index has ${element.valueType()}, " +
                                            "expected $expected",
                                    )
                                }
                                queue.add(element, location) { "element $index" }
                            }
                        }
                    }
                }
                is Value.Ref.Exn -> {
                    val exception = value.value ?: continue
                    val tagIndex = exception.tagIndex
                        ?: tags.indexOfFirst { it === exception.tag }
                    if (tagIndex !in tags.indices) {
                        throw SnapshotStateException(
                            "$location refers to unknown exception tag $tagIndex",
                        )
                    }
                    exception.tag = tags[tagIndex]
                    exception.bindSnapshotFunctions(this)
                    val expected = exception.tag.type.params
                    if (exception.arguments.size != expected.size) {
                        throw SnapshotStateException(
                            "$location has ${exception.arguments.size} exception arguments; " +
                                "tag $tagIndex expects ${expected.size}",
                        )
                    }
                    exception.arguments.forEachIndexed { index, argument ->
                        if (!snapshotGraphValueMatches(argument, expected[index])) {
                            throw SnapshotStateException(
                                "$location argument $index has ${argument.valueType()}, " +
                                    "expected ${expected[index]}",
                            )
                        }
                        queue.add(argument, location) { "argument $index" }
                    }
                }
                else -> error("only live guest objects may be queued")
            }
        }
    }

    internal inline fun validateSnapshotValue(value: Value, location: () -> String) {
        val problem = snapshotValueProblem(value) ?: return
        throw SnapshotStateException("${location()} $problem")
    }

    private fun snapshotValueProblem(value: Value): String? = when {
        value is Value.V128 && value.bytes.size != 16 ->
            "has a v128 payload of ${value.bytes.size} bytes; expected 16"
        value is Value.Ref.Func && value.owner != null && value.owner !== this ->
            "refers to a function in a different instance"
        value is Value.Ref.Func && (value.index < -1 || value.index >= functionCount) ->
            "refers to function ${value.index}; function count is $functionCount"
        else -> null
    }

    private fun snapshotGraphValueMatches(value: Value, expected: ValType): Boolean {
        val referenceType = normalizeRefType(expected) as? RefType
        return if (referenceType == null) {
            value.matches(expected, module)
        } else {
            val reference = value as? Value.Ref ?: return false
            // Graph descriptors are decoded before payloads. Bind a referenced
            // node before checking its nominal/abstract heap type so forward
            // edges and cycles validate independently of traversal order.
            if (reference is Value.Ref.Gc) {
                val objectValue = reference.value
                if (objectValue != null) {
                    if (objectValue.owner != null && objectValue.owner !== gcOwner) return false
                    objectValue.owner = gcOwner
                }
            }
            module.referenceMatches(reference, referenceType)
        }
    }

    public companion object {
        /** Restore installs all globals, tables, memory and segments from the checked snapshot. */
        internal fun forSnapshot(store: Store, module: Module, imports: ResolvedImports): Instance =
            Instance(store, module, imports, initialize = false)

        public fun instantiate(
            store: Store,
            module: Module,
            imports: ResolvedImports = ResolvedImports(),
        ): Instance = Instance(store, module, imports)
    }
}

// Queue only the first encounter of each non-null guest object. A linked
// path keeps traversal linear in the number of edges even for a long list.
private class SnapshotGraphQueue(private val instance: Instance) {
    private val seen = mutableSetOf<Any>()
    val pending = ArrayDeque<Entry>()

    class Entry(
        val reference: Value.Ref,
        private val parent: Entry?,
        private val label: String,
    ) {
        override fun toString(): String {
            val parts = ArrayDeque<String>()
            var current = this
            while (true) {
                val previous = current.parent ?: break
                if (parts.size < 16) parts.addFirst(current.label)
                else if (parts.size == 16) parts.addFirst("…")
                current = previous
            }
            parts.addFirst(current.label)
            return parts.joinToString(" ")
        }
    }

    inline fun add(value: Value, parent: Entry? = null, label: () -> String) {
        instance.validateSnapshotValue(value) {
            if (parent == null) label() else "$parent ${label()}"
        }
        val reference = discover(value) ?: return
        enqueue(reference, parent, label(), value is Value.Ref.Host)
    }

    private fun discover(value: Value): Value.Ref? {
        val reference = when (value) {
            is Value.Ref.Gc, is Value.Ref.Exn -> value
            is Value.Ref.Host -> value.externalizedGuestOrNull()
            else -> null
        }
        val identity = when (reference) {
            is Value.Ref.Gc -> reference.value
            is Value.Ref.Exn -> reference.value
            else -> null
        } ?: return null
        // Both object classes use identity equality. Never hash opaque host payloads.
        return if (seen.add(identity)) reference else null
    }

    private fun enqueue(reference: Value.Ref, parent: Entry?, label: String, externalized: Boolean) {
        val step = if (externalized) "$label externalized guest reference" else label
        pending.addLast(Entry(reference, parent, step))
    }
}

private fun StorageType.snapshotValueType(): ValType = when (this) {
    StorageType.I8, StorageType.I16 -> ValType.I32
    is StorageType.Value -> type
}

/**
 * Resolved imports supplied by the host or linker. Each binding list is copied
 * on construction. The imported objects themselves keep their original identity.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class ResolvedImports(
    functions: List<HostImport> = emptyList(),
    memories: List<MemoryInstance> = emptyList(),
    tables: List<TableInstance> = emptyList(),
    globals: List<GlobalInstance> = emptyList(),
    tags: List<TagInstance> = emptyList(),
) {
    public val functions: List<HostImport> = functions.freezeBindings()
    public val memories: List<MemoryInstance> = memories.freezeBindings()
    public val tables: List<TableInstance> = tables.freezeBindings()
    public val globals: List<GlobalInstance> = globals.freezeBindings()
    public val tags: List<TagInstance> = tags.freezeBindings()

    @InternalKwasmApi
    public val aliases: ImportAliases = ImportAliases.of(this)
}

private inline fun <T, D> bindings(imports: List<T>, declarations: List<D>, create: (D) -> T): List<T> {
    if (declarations.isEmpty()) return imports
    return buildList(imports.size + declarations.size) {
        addAll(imports)
        for (declaration in declarations) add(create(declaration))
    }
}

private fun <T> List<T>.freezeBindings(): List<T> = if (isEmpty()) emptyList() else frozen()

/**
 * Host-provided function callable from WebAssembly. The host may trap by
 * throwing [ExecutionTrap].
 *
 * Host code inherits the runtime's snapshot execution gate. Replacing the
 * coroutine [kotlin.coroutines.ContinuationInterceptor] (for example with
 * `withContext(Dispatchers.IO)`) temporarily leaves that gate. A switched
 * block may perform I/O, but must not read or mutate guest/store state or
 * registered snapshot-participant state. Apply its result only after returning
 * to this host function's inherited continuation, which is gated again.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public fun interface HostFunction {
    public suspend fun call(args: List<Value>): List<Value>
}

/**
 * Context supplied to a [CallerAwareHostFunction].
 *
 * [caller] is the guest instance that executed the import. It can be used to
 * resolve caller-owned memories and other exports without attaching mutable
 * guest state to a reusable host registration. [functionIndex] is the
 * absolute function index in that caller.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class HostCallContext internal constructor(
    public val caller: Instance,
    public val functionIndex: Int,
)

/**
 * Host function that needs access to the guest instance executing the import.
 *
 * Prefer this only for ABIs whose pointer arguments address caller-owned
 * memory. Ordinary scalar host functions should continue to use
 * [HostFunction].
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public fun interface CallerAwareHostFunction {
    public suspend fun call(context: HostCallContext, args: List<Value>): List<Value>
}

private class CallerAwareHostFunctionAdapter(
    val delegate: CallerAwareHostFunction,
) : HostFunction {
    override suspend fun call(args: List<Value>): List<Value> =
        error(
            "caller-aware host function requires Instance.callHost; " +
                "it cannot be invoked through HostImport.fn directly",
        )
}

/** Result of a host function that may have a typed signature. */
@io.heapy.kwasm.ExperimentalKwasmApi
public class HostImport(
    type: FuncType,
    public val guestAddress: GuestFunctionAddress? = null,
    public val fn: HostFunction,
) {
    // Module-owned declarations are already frozen and carry group identity.
    public val type: FuncType = if (type.definitionIndex >= 0) type else type.frozenAt(-1)

    internal var typeContext: Module? = null
        private set

    public constructor(type: FuncType, fn: HostFunction) : this(type, null, fn)

    public constructor(type: FuncType, fn: CallerAwareHostFunction) :
        this(type, null, CallerAwareHostFunctionAdapter(fn))

    internal constructor(
        type: FuncType,
        guestAddress: GuestFunctionAddress?,
        typeContext: Module?,
        fn: HostFunction,
    ) : this(type, guestAddress, fn) {
        this.typeContext = typeContext
    }

    internal fun resolvedTypeContext(importer: Module): Module? {
        guestAddress?.let { return it.instance.functionTypeContext(it.functionIndex) }
        // A host can bind the exact signature returned by importer.functionType().
        // A matching numeric index alone says nothing about a different type space.
        return typeContext ?: importer.takeIf { it.types.getOrNull(type.definitionIndex) === type }
    }
}

/** Direct cross-instance guest function address retained by [Linker]. */
@io.heapy.kwasm.ExperimentalKwasmApi
public data class GuestFunctionAddress(
    public val instance: Instance,
    public val functionIndex: Int,
)
