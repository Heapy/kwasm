package io.heapy.kwasm

import io.heapy.kwasm.binary.DataMode
import io.heapy.kwasm.binary.DataSegment
import io.heapy.kwasm.binary.ElementMode
import io.heapy.kwasm.binary.ElementSegment
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.functionTypeMatches
import io.heapy.kwasm.binary.functionTypesEquivalent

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
        store.preflight(module, imports)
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

private inline fun <T, D> bindings(imports: List<T>, declarations: List<D>, create: (D) -> T): List<T> {
    if (declarations.isEmpty()) return imports
    return buildList(imports.size + declarations.size) {
        addAll(imports)
        for (declaration in declarations) add(create(declaration))
    }
}
