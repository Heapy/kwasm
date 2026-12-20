package io.heapy.kwasm.binary

import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.Instr.Store as StoreInstruction

/**
 * Resource ceilings applied by [ModuleValidator].
 *
 * Decoded modules retain their original module and function-body byte sizes,
 * so every ceiling is enforced against the exact decoded value.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public data class ModuleValidationLimits(
    public val maxModuleSizeBytes: Long = 256L * 1024L * 1024L,
    public val maxFunctions: Long = 1_000_000L,
    public val maxFunctionBodySizeBytes: Long = 7_654_321L,
    public val maxLocalsPerFunction: Long = 50_000L,
    public val maxMemoryPages: Long = 1L shl 48,
    public val maxTableElements: Long = 10_000_000L,
    public val maxGlobals: Long = 1_000_000L,
    public val maxTypes: Long = 1_000_000L,
    public val maxRecursionGroups: Long = 1_000_000L,
    /**
     * Maximum statically nested structured control instructions.
     *
     * This is deliberately separate from the runtime call-frame limit: it
     * bounds decoder/validator metadata for hostile binaries before execution.
     */
    public val maxControlNesting: Long = 512L,
)

/** Optional instruction sets outside the WebAssembly Core 3.0 profile. */
@io.heapy.kwasm.ExperimentalKwasmApi
public data class ModuleFeatures(
    public val wideArithmetic: Boolean = false,
)

/** Pure validation entry point for the retained WebAssembly core model. */
@io.heapy.kwasm.ExperimentalKwasmApi
public object ModuleValidator {
    /**
     * Validate [module], throwing a [ValidationException] on the first error.
     * The module is never mutated.
     */
    public fun validate(
        module: Module,
        limits: ModuleValidationLimits = ModuleValidationLimits(),
        features: ModuleFeatures = ModuleFeatures(),
    ) {
        validate(module, limits, limits.maxTableElements.toULong(), features)
    }

    internal fun validate(module: Module, limits: ModuleValidationLimits, maxTableElements: ULong, features: ModuleFeatures) {
        Validator(module, limits, maxTableElements, features).validate()
    }
}

/**
 * Inspect an already validated module without imposing new decoding limits.
 * Only requested functions are visited, each at most once.
 */
internal fun Module.inspectInstructionStates(points: List<InstructionPoint>) {
    if (points.isEmpty()) return
    val only = points.singleOrNull()
    if (only != null && inspectedSite?.visit(only) == true) return
    val limits = ModuleValidationLimits(maxControlNesting = Long.MAX_VALUE)
    val validator = Validator(this, limits, ULong.MAX_VALUE, ModuleFeatures(wideArithmetic = true))
    if (only != null) {
        val request = InstructionPoint(only.position) { state ->
            only.inspect(state)
            state.cacheableSite()?.let { inspectedSite = it }
        }
        validator.inspect(only.position.functionIndex, listOf(request))
        return
    }
    for ((index, requests) in points.groupBy { it.position.functionIndex }) {
        validator.inspect(index, requests)
    }
}

private class ValidatorArms(
    val instruction: Instr,
    val signature: ValidatorBlockSignature,
    val height: Int,
) {
    var next = 0
    var reachable = false
}

private class ValidatorControlFrame(
    val body: List<Instr>,
    val instructionIndex: Int,
    val labelTypes: List<ValType>,
    val endTypes: List<ValType>,
    val parameterCount: Int,
    val height: Int,
    val isLoop: Boolean,
    val enteredFromReachablePath: Boolean,
    val entryInitializationCount: Int,
    val isLegacyCatch: Boolean = false,
    var unreachable: Boolean = false,
    var pathUnreachable: Boolean = false,
    var hasBranchExit: Boolean = false,
    val arms: ValidatorArms? = null,
) {
    var pc = 0
}

private data class ValidatorBlockSignature(
    val params: List<ValType>,
    val results: List<ValType>,
)

private class Validator(
    private val module: Module,
    private val limits: ModuleValidationLimits,
    private val maxTableElements: ULong,
    private val features: ModuleFeatures,
) {
    private val functionCount = module.importedFunctionCount + module.functions.size

    private val tableTypes: List<TableType> = buildList {
        module.imports.forEach { import ->
            val desc = import.desc
            if (desc is ImportDesc.Table) add(desc.type)
        }
        module.tables.forEach { add(it.type) }
    }

    private val memoryTypes: List<MemoryType> = buildList {
        module.imports.forEach { import ->
            val desc = import.desc
            if (desc is ImportDesc.Memory) add(desc.type)
        }
        module.memories.forEach { add(it.type) }
    }

    private val globalCount = module.importedGlobalCount + module.globals.size

    /** Function references declared by module initializers, elements, or exports. */
    private val declaredFunctionRefs: Set<Int> = buildSet {
        module.exports.forEach { export ->
            val desc = export.desc
            if (desc is ExportDesc.Function) add(desc.index)
        }
        module.globals.forEach { global -> collectRefFuncs(global.init, this) }
        module.tables.forEach { table -> collectRefFuncs(table.init, this) }
        module.elementSegments.forEach { segment ->
            val mode = segment.mode
            if (mode is ElementMode.Active) collectRefFuncs(mode.offset, this)
            segment.exprs.forEach { collectRefFuncs(it, this) }
        }
    }

    private val tagTypeIndices: List<Int> = buildList {
        module.imports.forEach { import ->
            val desc = import.desc
            if (desc is ImportDesc.Tag) add(desc.typeIndex)
        }
        module.tags.forEach { add(it.typeIndex) }
    }

    fun validate() {
        validateLimitConfiguration()
        checkLimit("module size", module.encodedSizeBytes.toLong(), limits.maxModuleSizeBytes)
        checkLimit("functions", functionCount.toLong(), limits.maxFunctions)
        checkLimit("globals", globalCount.toLong(), limits.maxGlobals)
        checkLimit("types", module.types.size.toLong(), limits.maxTypes)
        checkLimit(
            "recursion groups",
            module.recursionGroups.size.toLong(),
            limits.maxRecursionGroups,
        )

        validateTypes()
        validateImportsAndDefinitions()
        validateExports()
        validateStart()
        validateGlobals()
        validateElements()
        validateDataSegments()
        validateFunctions()
    }

    private fun validateLimitConfiguration() {
        val configured = listOf(
            "maxModuleSizeBytes" to limits.maxModuleSizeBytes,
            "maxFunctions" to limits.maxFunctions,
            "maxFunctionBodySizeBytes" to limits.maxFunctionBodySizeBytes,
            "maxLocalsPerFunction" to limits.maxLocalsPerFunction,
            "maxMemoryPages" to limits.maxMemoryPages,
            "maxTableElements" to limits.maxTableElements,
            "maxGlobals" to limits.maxGlobals,
            "maxTypes" to limits.maxTypes,
            "maxRecursionGroups" to limits.maxRecursionGroups,
            "maxControlNesting" to limits.maxControlNesting,
        )
        configured.forEach { (name, value) ->
            require(value >= 0L) { "$name must be non-negative" }
        }
    }

    private fun validateTypes() {
        module.types.forEachIndexed { index, type ->
            // The entire current recursion group is in scope, together with
            // all earlier groups. Later groups are never visible here.
            val group = module.typeSpace.groupAt(index)
            val visibleTypes = if (group == null) index + 1 else group.startTypeIndex + group.size
            if (type.supertypes.size > 1) invalid("type $index declares more than one supertype")
            type.supertypes.forEach { supertypeIndex ->
                requireIndex(supertypeIndex, module.types.size, "type $index supertype")
                // A declared supertype must be defined before this subtype.
                // Earlier members of the same recursion group are therefore
                // valid; only forward/self edges would make the nominal
                // subtype hierarchy cyclic.
                if (supertypeIndex >= index) {
                    invalid("type $index supertype $supertypeIndex must precede the subtype")
                }
                val supertype = module.types[supertypeIndex]
                if (supertype.isFinal) invalid("type $index extends final type $supertypeIndex")
                validateDeclaredSubtype(index, type, supertypeIndex, supertype)
            }
            when (type) {
                is FuncType -> {
                    type.params.forEach { validateValueType(it, "type $index parameter", visibleTypes) }
                    type.results.forEach { validateValueType(it, "type $index result", visibleTypes) }
                }
                is StructType -> type.fields.forEachIndexed { fieldIndex, field ->
                    validateFieldType(field, "type $index field $fieldIndex", visibleTypes)
                }
                is ArrayType -> validateFieldType(type.field, "type $index array field", visibleTypes)
            }
        }
    }

    private fun validateDeclaredSubtype(
        typeIndex: Int,
        subtype: DefinedType,
        supertypeIndex: Int,
        supertype: DefinedType,
    ) {
        val valid = when {
            subtype is FuncType && supertype is FuncType ->
                subtype.params.size == supertype.params.size &&
                    subtype.results.size == supertype.results.size &&
                    subtype.params.indices.all {
                        isSubtype(supertype.params[it], subtype.params[it])
                    } &&
                    subtype.results.indices.all {
                        isSubtype(subtype.results[it], supertype.results[it])
                    }
            subtype is StructType && supertype is StructType ->
                subtype.fields.size >= supertype.fields.size &&
                    supertype.fields.indices.all {
                        isFieldSubtype(subtype.fields[it], supertype.fields[it])
                    }
            subtype is ArrayType && supertype is ArrayType ->
                isFieldSubtype(subtype.field, supertype.field)
            else -> false
        }
        if (!valid) {
            invalid("type $typeIndex is not a valid subtype of type $supertypeIndex")
        }
    }

    private fun isFieldSubtype(actual: FieldType, expected: FieldType): Boolean {
        if (actual.mutability != expected.mutability) return false
        if (actual.mutability == Mutability.VAR &&
            actual.storage is StorageType.Value && expected.storage is StorageType.Value
        ) {
            return valueTypesEquivalent(module, actual.storage.type, module, expected.storage.type)
        }
        return isStorageSubtype(actual.storage, expected.storage)
    }

    private fun isStorageSubtype(actual: StorageType, expected: StorageType): Boolean =
        if (actual is StorageType.Value && expected is StorageType.Value) {
            isSubtype(actual.type, expected.type)
        } else {
            actual == expected
        }

    private fun validateFieldType(field: FieldType, location: String, visibleTypes: Int) {
        val storage = field.storage
        if (storage is StorageType.Value) validateValueType(storage.type, location, visibleTypes)
    }

    private fun validateImportsAndDefinitions() {
        var importedTagIndex = 0
        module.imports.forEachIndexed { importIndex, import ->
            when (val desc = import.desc) {
                is ImportDesc.Function -> requireTypeIndex(desc.typeIndex, "import $importIndex")
                is ImportDesc.Table -> validateTableType(desc.type, "import $importIndex")
                is ImportDesc.Memory -> validateMemoryType(desc.type, "import $importIndex")
                is ImportDesc.Global -> validateGlobalType(desc.type, "import $importIndex")
                is ImportDesc.Tag -> {
                    validateTag(desc.typeIndex, desc.attribute, "imported tag $importedTagIndex")
                    importedTagIndex++
                }
            }
        }

        module.functions.forEachIndexed { index, function ->
            val location = "function ${module.importedFunctionCount + index}"
            requireTypeIndex(function.typeIndex, location)
            checkLimit(
                "locals per function",
                function.locals.size.toLong(),
                limits.maxLocalsPerFunction,
                location,
            )
            checkLimit(
                "function body size",
                if (function.encodedBodySizeBytes > 0) {
                    function.encodedBodySizeBytes.toLong()
                } else {
                    estimateFunctionBodyBytes(function)
                },
                limits.maxFunctionBodySizeBytes,
                location,
            )
            if (function.locals.isNotEmpty()) {
                val localLocation = "$location local"
                function.locals.forEach { validateValueType(it, localLocation) }
            }
        }
        module.tables.forEachIndexed { index, table ->
            validateTableType(table.type, "table ${module.importedTableCount + index}")
            validateConstantExpression(
                table.init,
                table.type.element,
                "table ${module.importedTableCount + index} initializer",
                availableGlobalCount = module.importedGlobalCount,
            )
        }
        module.memories.forEachIndexed { index, memory ->
            validateMemoryType(memory.type, "memory ${module.importedMemoryCount + index}")
        }
        module.tags.forEachIndexed { index, tag ->
            validateTag(tag.typeIndex, tag.attribute, "tag ${module.importedTagCount + index}")
        }
    }

    private fun validateGlobalType(type: GlobalType, location: String) {
        validateValueType(type.type, "$location type")
    }

    private fun validateTag(typeIndex: Int, attribute: Int, location: String) {
        if (attribute != 0) invalid("$location has unsupported attribute $attribute")
        val type = requireTypeIndex(typeIndex, location)
        if (type.results.isNotEmpty()) invalid("$location type must have no results")
    }

    private fun validateMemoryType(type: MemoryType, location: String) {
        validateLimits(type.limits, isMemory = true, location = location)
    }

    private fun validateTableType(type: TableType, location: String) {
        validateReferenceType(type.element, "$location element type")
        validateLimits(type.limits, isMemory = false, location = location)
    }

    private fun validateLimits(value: Limits, isMemory: Boolean, location: String) {
        if (value.shared) throw UnsupportedFeature("threads", location)

        val min = value.min
        val max = value.max
        if (max != null && min > max) invalid("$location minimum $min exceeds maximum $max")

        if (isMemory) {
            val bound = if (value.indexType == IndexType.I32) WASM32_MAX_MEMORY_PAGES else WASM64_MAX_MEMORY_PAGES
            if (min > bound || (max ?: 0uL) > bound) {
                invalid("$location exceeds the WebAssembly ${value.indexType.name.lowercase()} memory maximum of $bound pages")
            }
            checkUnsignedLimit("memory pages", min, limits.maxMemoryPages.toULong(), location)
            if (max != null) checkUnsignedLimit("memory pages", max, limits.maxMemoryPages.toULong(), location)
        } else {
            if (
                value.indexType == IndexType.I32 &&
                (min > WASM32_MAX_TABLE_ELEMENTS || (max ?: 0uL) > WASM32_MAX_TABLE_ELEMENTS)
            ) {
                invalid("$location exceeds the WebAssembly i32 table maximum of $WASM32_MAX_TABLE_ELEMENTS elements")
            }
            checkUnsignedLimit("table elements", min, maxTableElements, location)
            if (max != null) checkUnsignedLimit("table elements", max, maxTableElements, location)
        }
    }

    private fun validateExports() {
        // The module already indexed every name. Only an invalid input needs
        // another set to identify the first duplicate in declaration order.
        val names = if (module.hasDuplicateExportNames) mutableSetOf<String>() else null
        module.exports.forEach { export ->
            if (names != null && !names.add(export.name)) invalid("duplicate export name '${export.name}'")
            when (val desc = export.desc) {
                is ExportDesc.Function -> requireIndex(desc.index, functionCount, "function export '${export.name}'")
                is ExportDesc.Table -> requireIndex(desc.index, tableTypes.size, "table export '${export.name}'")
                is ExportDesc.Memory -> requireIndex(desc.index, memoryTypes.size, "memory export '${export.name}'")
                is ExportDesc.Global -> requireIndex(desc.index, globalCount, "global export '${export.name}'")
                is ExportDesc.Tag -> requireIndex(desc.index, tagTypeIndices.size, "tag export '${export.name}'")
            }
        }
    }

    private fun validateStart() {
        val start = module.startFunction ?: return
        val type = functionType(start, "start function")
        if (type.params.isNotEmpty() || type.results.isNotEmpty()) {
            invalid("start function $start must have type [] -> []")
        }
    }

    private fun validateGlobals() {
        module.globals.forEachIndexed { index, global ->
            val absoluteIndex = module.importedGlobalCount + index
            validateGlobalType(global.type, "global $absoluteIndex")
            validateConstantExpression(
                global.init,
                global.type.type,
                "global $absoluteIndex initializer",
                availableGlobalCount = absoluteIndex,
            )
        }
    }

    private fun validateElements() {
        module.elementSegments.forEachIndexed { index, segment ->
            val location = "element segment $index"
            val segmentType = when (val mode = segment.mode) {
                is ElementMode.Active -> {
                    val table = tableType(mode.tableIndex, location)
                    if (segment.tableIndex != mode.tableIndex) {
                        invalid("$location has inconsistent table indices ${segment.tableIndex} and ${mode.tableIndex}")
                    }
                    val type = segment.activeType ?: FuncRefType
                    validateReferenceType(type, "$location type")
                    if (!isSubtype(type, table.element)) {
                        invalid("$location type $type is not compatible with table element type ${table.element}")
                    }
                    validateConstantExpression(
                        mode.offset,
                        indexValueType(table.limits.indexType),
                        "$location offset",
                    )
                    type
                }
                is ElementMode.Passive -> {
                    validateReferenceType(mode.type, "$location type")
                    if (segment.activeType != null && segment.activeType != mode.type) {
                        invalid("$location has inconsistent element types ${segment.activeType} and ${mode.type}")
                    }
                    mode.type
                }
                is ElementMode.Declarative -> {
                    validateReferenceType(mode.type, "$location type")
                    if (segment.activeType != null && segment.activeType != mode.type) {
                        invalid("$location has inconsistent element types ${segment.activeType} and ${mode.type}")
                    }
                    mode.type
                }
            }
            segment.exprs.forEachIndexed { exprIndex, expr ->
                validateConstantExpression(expr, segmentType, "$location expression $exprIndex")
            }
        }
    }

    private fun validateDataSegments() {
        val declaredCount = module.dataCount
        if (declaredCount != null) {
            if (declaredCount < 0) invalid("data count must be non-negative")
            if (declaredCount != module.dataSegments.size) {
                invalid("data count $declaredCount does not match ${module.dataSegments.size} data segments")
            }
        }

        module.dataSegments.forEachIndexed { index, segment ->
            when (val mode = segment.mode) {
                is DataMode.Active -> {
                    val memory = memoryType(mode.memoryIndex, "data segment $index")
                    validateConstantExpression(
                        mode.offset,
                        indexValueType(memory.limits.indexType),
                        "data segment $index offset",
                    )
                }
                DataMode.Passive -> Unit
            }
        }
    }

    private fun validateFunctions() {
        module.functions.forEachIndexed { localIndex, function ->
            functionValidator(module.importedFunctionCount + localIndex, function).validate(function.body)
        }
    }

    fun inspect(index: Int, points: List<InstructionPoint>) {
        val function = module.functions[index - module.importedFunctionCount]
        functionValidator(index, function).inspect(function.body, points)
    }

    private fun functionValidator(index: Int, function: Function): FunctionValidator {
        val type = requireTypeIndex(function.typeIndex, "function $index")
        return FunctionValidator(
            owner = this,
            functionIndex = index,
            functionType = type,
            locals = type.params + function.locals,
            parameterCount = type.params.size,
        )
    }

    private fun fieldValue(field: FieldType): ValType = when (val storage = field.storage) {
        StorageType.I8, StorageType.I16 -> ValType.I32
        is StorageType.Value -> storage.type
    }

    private fun isDefaultable(type: ValType): Boolean = type !is RefType || type.nullable

    private fun structType(index: Int, location: String): StructType =
        requireDefinedType(index, location) as? StructType ?: invalid("$location type $index is not a struct")

    private fun arrayType(index: Int, location: String): ArrayType =
        requireDefinedType(index, location) as? ArrayType ?: invalid("$location type $index is not an array")

    private fun requireDefaultable(field: FieldType, location: String) {
        if (!isDefaultable(fieldValue(field))) invalid("$location non-null field has no default value")
    }

    /** Function bodies and constant expressions use the same allocation signatures. */
    private inline fun validateInitializer(
        instruction: GcInitializer,
        location: String,
        popValues: (ValType, UInt) -> Unit,
    ): RefType {
        val index = instruction.typeIndex
        when (instruction) {
            is StructNew -> {
                val fields = structType(index, location).fields
                for (i in fields.indices.reversed()) {
                    if (instruction.defaults) requireDefaultable(fields[i], location)
                    else popValues(fieldValue(fields[i]), 1u)
                }
            }
            is ArrayNew -> {
                val field = arrayType(index, location).field
                popValues(ValType.I32, 1u)
                if (instruction.defaults) requireDefaultable(field, location)
                else popValues(fieldValue(field), 1u)
            }
            is ArrayNewFixed -> {
                popValues(fieldValue(arrayType(index, location).field), instruction.count)
            }
        }
        return RefType(HeapType.Index(index), nullable = false)
    }

    private fun validateConstantExpression(
        expr: List<Instr>,
        expected: ValType,
        location: String,
        availableGlobalCount: Int = globalCount,
    ) {
        validateValueType(expected, "$location expected type")
        val stack = mutableListOf<ValType>()

        fun pop(type: ValType) {
            if (stack.isEmpty()) invalid("$location has an operand stack underflow")
            val actual = stack.removeAt(stack.lastIndex)
            if (!isSubtype(actual, type)) invalid("$location expected $type but found $actual")
        }

        fun popReference(expectedHeap: HeapType): RefType {
            if (stack.isEmpty()) invalid("$location has an operand stack underflow")
            val actual = stack.removeAt(stack.lastIndex)
            val reference = actual as? RefType
                ?: invalid("$location expected a reference but found $actual")
            if (!heapSubtype(reference.heap, expectedHeap)) {
                invalid("$location expected a $expectedHeap reference but found $actual")
            }
            return reference
        }

        expr.forEachIndexed { instructionIndex, instruction ->
            when (instruction) {
                is I32Const -> stack.add(ValType.I32)
                is I64Const -> stack.add(ValType.I64)
                is F32Const -> stack.add(ValType.F32)
                is F64Const -> stack.add(ValType.F64)
                is Simd.Constant -> stack.add(ValType.V128)
                is RefNull -> {
                    validateHeapType(instruction.heap, "$location instruction $instructionIndex")
                    stack.add(RefType(instruction.heap, nullable = true))
                }
                is RefFunc -> {
                    val typeIndex = functionTypeIndex(instruction.funcIndex, "$location instruction $instructionIndex")
                    requireDeclaredFunctionRef(instruction.funcIndex, "$location instruction $instructionIndex")
                    stack.add(RefType(HeapType.Index(typeIndex), nullable = false))
                }
                is GlobalGet -> {
                    if (instruction.index < 0 || instruction.index >= availableGlobalCount) {
                        invalid("$location global.get index ${instruction.index} is not an available preceding global")
                    }
                    val global = module.globalType(instruction.index)
                    if (global.mutability != Mutability.CONST) {
                        invalid("$location global.get index ${instruction.index} is mutable")
                    }
                    stack.add(global.type)
                }
                is Numeric -> {
                    if (instruction.opcode !in 0x6A..0x6C && instruction.opcode !in 0x7C..0x7E) {
                        invalid("$location contains non-constant instruction 0x${instruction.opcode.toString(16)}")
                    }
                    repeat(instruction.arity) { pop(instruction.input) }
                    stack.add(instruction.result)
                }
                is GcInitializer -> stack.add(validateInitializer(instruction, location) { type, count ->
                    if (count > stack.size.toUInt()) invalid("$location has an operand stack underflow")
                    repeat(count.toInt()) { pop(type) }
                })
                AnyConvertExtern -> stack.add(RefType(HeapType.Any, popReference(HeapType.Extern).nullable))
                ExternConvertAny -> stack.add(RefType(HeapType.Extern, popReference(HeapType.Any).nullable))
                RefI31 -> {
                    pop(ValType.I32)
                    stack.add(RefType(HeapType.I31, nullable = false))
                }
                is RawImmediate -> rejectRawFeature(instruction, location)
                else -> invalid("$location contains non-constant instruction ${instructionName(instruction)}")
            }
        }

        if (stack.size != 1) invalid("$location must produce exactly one value, but produced ${stack.size}")
        val actual = stack.single()
        if (!isSubtype(actual, expected)) invalid("$location has type $actual, expected $expected")
    }

    private fun validateValueType(type: ValType, location: String, visibleTypes: Int = module.types.size) {
        val heap = (type as? RefType)?.heap
        if (heap is HeapType.Index) requireIndex(heap.value, visibleTypes, "$location type")
    }

    private fun validateReferenceType(type: RefType, location: String) {
        validateHeapType(type.heap, location)
    }

    private fun validateHeapType(type: HeapType, location: String) {
        if (type is HeapType.Index) requireDefinedType(type.value, location)
    }

    private fun requireTypeIndex(index: Int, location: String): FuncType {
        return requireDefinedType(index, location) as? FuncType
            ?: invalid("$location type index $index is not a function type")
    }

    private fun requireDefinedType(index: Int, location: String): DefinedType {
        requireIndex(index, module.types.size, "$location type")
        return module.types[index]
    }

    private fun functionType(index: Int, location: String): FuncType =
        requireTypeIndex(functionTypeIndex(index, location), location)

    private fun functionTypeIndex(index: Int, location: String): Int {
        requireIndex(index, functionCount, location)
        return module.functionTypeIndex(index)
    }

    private fun requireDeclaredFunctionRef(index: Int, location: String) {
        if (index !in declaredFunctionRefs) {
            invalid("$location ref.func index $index is not declared by an initializer, element, or export")
        }
    }

    private fun tableType(index: Int, location: String): TableType {
        requireIndex(index, tableTypes.size, "$location table")
        return tableTypes[index]
    }

    private fun memoryType(index: Int, location: String): MemoryType {
        requireIndex(index, memoryTypes.size, "$location memory")
        return memoryTypes[index]
    }

    private fun globalType(index: Int, location: String): GlobalType {
        requireIndex(index, globalCount, "$location global")
        return module.globalType(index)
    }

    private fun tagType(index: Int, location: String): FuncType {
        requireIndex(index, tagTypeIndices.size, "$location tag")
        return requireTypeIndex(tagTypeIndices[index], location)
    }

    private fun requireIndex(index: Int, size: Int, what: String) {
        if (index < 0 || index >= size) invalid("unknown $what index ${index.toUInt()} (size $size)")
    }

    private fun checkLimit(name: String, actual: Long, maximum: Long, location: String? = null) {
        if (actual > maximum) throw LimitExceeded(name, actual, maximum, location)
    }

    private fun checkUnsignedLimit(
        name: String,
        actual: ULong,
        maximum: ULong,
        location: String? = null,
    ) {
        if (actual > maximum) {
            throw LimitExceeded(
                name,
                minOf(actual, Long.MAX_VALUE.toULong()).toLong(),
                minOf(maximum, Long.MAX_VALUE.toULong()).toLong(),
                location,
            )
        }
    }

    private fun invalid(message: String): Nothing = throw InvalidModule(message)

    private fun rejectRawFeature(instruction: RawImmediate, location: String): Nothing = when (instruction.opcode) {
        0xFE -> throw UnsupportedFeature("threads", location)
        else -> invalid("$location contains unknown raw instruction 0x${instruction.opcode.toString(16)}")
    }

    private fun estimateFunctionBodyBytes(function: Function): Long =
        saturatingAdd(2L + function.locals.size, estimateInstructionBytes(function.body))

    private fun estimateInstructionBytes(instructions: List<Instr>): Long {
        var size = 0L
        val pending = ArrayDeque<List<Instr>>()
        pending.addLast(instructions)
        while (pending.isNotEmpty()) {
            val body = pending.removeLast()
            body.forEach { instruction ->
                size = saturatingAdd(size, instructionEstimatedSize(instruction))
                when (instruction) {
                    is Block -> pending.addLast(instruction.body)
                    is Loop -> pending.addLast(instruction.body)
                    is If -> {
                        pending.addLast(instruction.thenBody)
                        pending.addLast(instruction.elseBody)
                    }
                    is TryTable -> pending.addLast(instruction.body)
                    is LegacyTry -> {
                        pending.addLast(instruction.body)
                        instruction.catches.forEach { pending.addLast(it.body) }
                        instruction.catchAll?.let(pending::addLast)
                    }
                    else -> Unit
                }
            }
        }
        return size
    }

    private fun instructionEstimatedSize(instruction: Instr): Long = when (instruction) {
        is I32Const, is F32Const, is RefNull, is RefFunc, is Br, is BrIf, is Call -> 2L
        is I64Const, is F64Const -> 3L
        is Block, is Loop -> 3L
        is If -> 4L
        is BrTable -> 3L + instruction.rawTargets.size
        is CallIndirect -> 3L
        is CallRef -> 2L
        is SelectT -> 2L + instruction.types.size
        is Indexed -> 3L
        is Load, is StoreInstruction -> 3L
        is Bulk -> 4L
        is WideArithmetic -> 2L
        is Simd.Constant, is Simd.Shuffle -> 6L
        is Simd.Memory -> 6L
        is Simd.Lane -> 3L
        is RawImmediate -> 2L + instruction.rawImmediates.size + instruction.rawBytes.size
        else -> 1L
    }

    private fun instructionName(instruction: Instr): String =
        "opcode 0x${instruction.opcode.toString(16)}"

    private fun indexValueType(indexType: IndexType): ValType = when (indexType) {
        IndexType.I32 -> ValType.I32
        IndexType.I64 -> ValType.I64
    }

    private fun isSubtype(actual: ValType, expected: ValType): Boolean {
        return module.isValueSubtype(actual, expected)
    }

    private fun heapSubtype(actual: HeapType, expected: HeapType): Boolean =
        module.isHeapSubtype(actual, expected)

    private inner class FunctionValidator(
        private val owner: Validator,
        private val functionIndex: Int,
        private val functionType: FuncType,
        private val locals: List<ValType>,
        private val parameterCount: Int,
    ) {
        private val operands = mutableListOf<ValType?>()
        private val controls = mutableListOf<ValidatorControlFrame>()
        private val initializedLocals = BooleanArray(locals.size) { index ->
            index < parameterCount || isDefaultable(locals[index])
        }
        // Parameters and defaultable locals are always initialized. Only record
        // the first initialization of a non-null local in its enclosing frame.
        private val initializations = ArrayDeque<Int>()
        private var nextInstructionIndex = 0
        private var currentInstructionIndex = 0

        fun validate(body: List<Instr>) {
            walk(body) { false }
        }

        fun inspect(body: List<Instr>, points: List<InstructionPoint>) {
            val requests = points.groupBy { it.position.body }.mapValues { (_, entries) ->
                entries.sortedByDescending { it.position.pc }.toMutableList()
            }
            var remaining = points.size
            var current: List<Instr>? = null
            var pending: MutableList<InstructionPoint>? = null
            walk(body) { frame ->
                if (frame.body !== current) {
                    current = frame.body
                    pending = requests[(frame.body as FrozenInstructions).id]
                }
                val sites = pending
                if (sites != null && sites.lastOrNull()?.position?.pc == frame.pc) {
                    val labels = controls.map { active ->
                        ControlSite(
                            SourcePosition(functionIndex, (active.body as FrozenInstructions).id, active.pc),
                            active.height, active.isLoop, active.parameterCount, active.endTypes.size, active.labelTypes,
                        )
                    }
                    val state = InstructionState(operands, locals, initializedLocals, labels, isCurrentPathReachable())
                    do {
                        sites.removeAt(sites.lastIndex).inspect(state)
                        remaining--
                    } while (sites.lastOrNull()?.position?.pc == frame.pc)
                }
                remaining == 0
            }
            check(remaining == 0) { "requested instruction outside validated function" }
        }

        private inline fun walk(body: List<Instr>, stopBefore: (ValidatorControlFrame) -> Boolean) {
            enterControl(
                body = body,
                labelTypes = functionType.results,
                endTypes = functionType.results,
                startTypes = emptyList(),
                isLoop = false,
            )
            // The control stack also carries the traversal cursor. Nested
            // instructions never consume the host call stack.
            while (true) {
                val frame = controls.last()
                if (stopBefore(frame)) return
                if (frame.pc < frame.body.size) {
                    currentInstructionIndex = nextInstructionIndex++
                    validateInstruction(frame.body[frame.pc++], currentInstructionIndex)
                } else if (controls.size == 1) {
                    break
                } else {
                    finishNested(frame)
                }
            }
            leaveControl(currentInstructionIndex)
            if (operands.size != functionType.results.size) {
                invalidInstruction("function leaves ${operands.size} values, expected ${functionType.results.size}")
            }
        }

        private fun validateInstruction(instruction: Instr, instructionIndex: Int) {
            when (instruction) {
                is I32Const -> push(ValType.I32)
                is I64Const -> push(ValType.I64)
                is F32Const -> push(ValType.F32)
                is F64Const -> push(ValType.F64)

                is Reference -> validateReference(instruction, instructionIndex)
                is Control -> validateControl(instruction, instructionIndex)
                is Drop -> {
                    if (instruction.n < 1) invalidInstruction("drop count must be positive", instructionIndex)
                    repeat(instruction.n) { popAny() }
                }
                Select -> validateUntypedSelect(instructionIndex)
                is SelectT -> validateTypedSelect(instruction.types, instructionIndex)

                is CallSite -> validateCall(instruction, instructionIndex)

                is Load -> validateLoad(instruction, instructionIndex)
                is StoreInstruction -> validateStore(instruction, instructionIndex)
                is MemorySize -> push(memoryIndexType(instruction.memoryIndex, instructionIndex))
                is MemoryGrow -> {
                    val address = memoryIndexType(instruction.memoryIndex, instructionIndex)
                    pop(address)
                    push(address)
                }
                is Bulk -> validateBulk(instruction, instructionIndex)
                is Indexed -> validateIndexed(instruction, instructionIndex)
                is Numeric -> {
                    repeat(instruction.arity) { pop(instruction.input) }
                    push(instruction.result)
                }
                is WideArithmetic -> {
                    if (!owner.features.wideArithmetic) throw UnsupportedFeature("wide-arithmetic", instructionLocation(instructionIndex))
                    repeat(instruction.arity) { pop(ValType.I64) }
                    push(ValType.I64)
                    push(ValType.I64)
                }
                is Simd -> validateSimd(instruction, instructionIndex)
                is RawImmediate -> when (instruction.opcode) {
                    0xFE -> throw UnsupportedFeature("threads", instructionLocation(instructionIndex))
                    else -> invalidInstruction("unknown raw instruction 0x${instruction.opcode.toString(16)}", instructionIndex)
                }
                is Throw -> {
                    popAll(owner.tagType(instruction.tagIndex, instructionLocation(instructionIndex)).params)
                    markUnreachable()
                }
                ThrowRef -> {
                    pop(ExnRefType)
                    markUnreachable()
                }
                is TryTable -> validateTryTable(instruction, instructionIndex)
                is LegacyTry -> validateLegacyTry(instruction, instructionIndex)
                is Rethrow -> {
                    val target = controlAtDepth(instruction.depth, instructionIndex)
                    if (!target.isLegacyCatch) {
                        invalidInstruction(
                            "rethrow depth ${instruction.depth} does not target a legacy catch",
                            instructionIndex,
                        )
                    }
                    markUnreachable()
                }
                is Gc -> validateGc(instruction, instructionIndex)
            }
        }

        private fun validateReference(instruction: Reference, instructionIndex: Int) {
            when (instruction) {
                is RefNull -> {
                    owner.validateHeapType(instruction.heap, instructionLocation(instructionIndex))
                    push(RefType(instruction.heap, nullable = true))
                }
                is RefFunc -> {
                    val typeIndex = owner.functionTypeIndex(instruction.funcIndex, instructionLocation(instructionIndex))
                    owner.requireDeclaredFunctionRef(instruction.funcIndex, instructionLocation(instructionIndex))
                    push(RefType(HeapType.Index(typeIndex), nullable = false))
                }
                RefIsNull -> {
                    val actual = popAny()
                    if (actual != null && actual !is RefType) {
                        invalidInstruction("ref.is_null expected a reference, found $actual", instructionIndex)
                    }
                    push(ValType.I32)
                }
                RefEq -> {
                    pop(EqRefType)
                    pop(EqRefType)
                    push(ValType.I32)
                }
                RefAsNonNull -> {
                    val actual = popAny()
                    val ref = actual as? RefType
                    if (actual != null && ref == null) {
                        invalidInstruction("ref.as_non_null expected a reference, found $actual", instructionIndex)
                    }
                    if (ref != null) push(ref.copy(nullable = false))
                }
                is BrOnNull -> validateBrOnNull(instruction.depth, branchOnNull = true, instructionIndex)
                is BrOnNonNull -> validateBrOnNull(instruction.depth, branchOnNull = false, instructionIndex)
                is RefCheck -> validateRefTestOrCast(instruction, instructionIndex)
                is BrOnCast -> validateBrOnCast(instruction, instructionIndex)
            }
        }

        private fun validateControl(instruction: Control, instructionIndex: Int) {
            when (instruction) {
                Unreachable -> markUnreachable()
                Nop -> Unit
                Return -> {
                    popAll(functionType.results)
                    markUnreachable()
                }
                is Block -> validateBlock(instruction.blockType, instruction.body, isLoop = false, instructionIndex)
                is Loop -> validateBlock(instruction.blockType, instruction.body, isLoop = true, instructionIndex)
                is If -> validateIf(instruction, instructionIndex)
                Else -> invalidInstruction("standalone else marker", instructionIndex)
                End -> invalidInstruction("standalone end marker", instructionIndex)
                is Br -> {
                    val target = controlAtDepth(instruction.depth, instructionIndex)
                    recordBranchExit(target)
                    popAll(target.labelTypes)
                    markUnreachable()
                }
                is BrIf -> {
                    pop(ValType.I32)
                    val target = controlAtDepth(instruction.depth, instructionIndex)
                    recordBranchExit(target)
                    popAll(target.labelTypes)
                    pushAll(target.labelTypes)
                }
                is BrTable -> validateBrTable(instruction, instructionIndex)
            }
        }

        private fun validateTryTable(instruction: TryTable, instructionIndex: Int) {
            val signature = blockSignature(instruction.blockType, instructionIndex)
            // Catch label indices are resolved in the surrounding context C,
            // before the try_table body extends C.LABELS with its own label.
            instruction.catches.forEach { clause ->
                val payload = when (clause) {
                    is CatchClause.Tagged -> {
                        val values = owner.tagType(
                            clause.tagIndex,
                            instructionLocation(instructionIndex),
                        ).params
                        if (clause.withReference) {
                            values + RefType(HeapType.Exn, nullable = false)
                        } else {
                            values
                        }
                    }
                    is CatchClause.All ->
                        if (clause.withReference) {
                            listOf(RefType(HeapType.Exn, nullable = false))
                        } else {
                            emptyList()
                        }
                }
                val target = controlAtDepth(clause.depth, instructionIndex)
                recordBranchExit(target)
                if (!resultTypesSubtype(payload, target.labelTypes)) {
                    invalidInstruction(
                        "catch payload $payload does not match label ${target.labelTypes}",
                        instructionIndex,
                    )
                }
            }
            enterControl(
                body = instruction.body,
                labelTypes = signature.results,
                endTypes = signature.results,
                startTypes = signature.params,
                isLoop = false,
            )
        }

        private fun validateLegacyTry(instruction: LegacyTry, instructionIndex: Int) {
            val signature = blockSignature(instruction.blockType, instructionIndex)
            popAll(signature.params)
            enterArm(ValidatorArms(instruction, signature, operands.size), instruction.body)
        }

        private fun validateGc(instruction: Gc, instructionIndex: Int) {
            val location = instructionLocation(instructionIndex)
            fun structField(type: Int, field: Int): FieldType =
                structType(type, location).fields.getOrNull(field)
                    ?: invalidInstruction("unknown struct field $field", instructionIndex)
            fun objectRef(index: Int): RefType = RefType(HeapType.Index(index), nullable = true)
            fun checkAccess(field: FieldType, extension: PackedExtension, op: String) {
                val packed = field.storage !is StorageType.Value
                if (packed && extension == PackedExtension.None) {
                    invalidInstruction("packed field requires ${op}_s or ${op}_u", instructionIndex)
                }
                if (!packed && extension != PackedExtension.None) {
                    invalidInstruction("signed/unsigned $op requires a packed field", instructionIndex)
                }
            }
            fun requireMutable(field: FieldType, op: String) {
                if (field.mutability != Mutability.VAR) {
                    invalidInstruction("$op targets an immutable field", instructionIndex)
                }
            }
            fun checkData(field: FieldType, segment: Int, op: String) {
                requireDataCount(instructionIndex)
                owner.requireIndex(segment, module.dataSegments.size, "$op data")
                validateDataArrayStorage(field.storage, instructionIndex)
            }
            fun checkElement(field: FieldType, segment: Int, op: String) {
                owner.requireIndex(segment, module.elementSegments.size, "$op element")
                validateElementArrayStorage(field.storage, segment, instructionIndex)
            }
            fun popReference(): RefType? {
                val actual = popAny() ?: return null
                return actual as? RefType
                    ?: invalidInstruction("expected a reference, found $actual", instructionIndex)
            }

            when (instruction) {
                is GcInitializer -> push(validateInitializer(instruction, location) { type, count ->
                    // Beyond the concrete stack, an unreachable frame supplies any number of bottom values.
                    val frame = currentControl()
                    val available = operands.size - frame.height
                    if (count > available.toUInt() && !frame.unreachable) invalidInstruction("operand stack underflow")
                    repeat(minOf(count, available.toUInt()).toInt()) { pop(type) }
                })
                is StructGet -> {
                    val field = structField(instruction.typeIndex, instruction.fieldIndex)
                    checkAccess(field, instruction.extension, "struct.get")
                    pop(objectRef(instruction.typeIndex))
                    push(fieldValue(field))
                }
                is StructSet -> {
                    val field = structField(instruction.typeIndex, instruction.fieldIndex)
                    requireMutable(field, "struct.set")
                    pop(fieldValue(field))
                    pop(objectRef(instruction.typeIndex))
                }
                is ArrayNewData -> {
                    val field = arrayType(instruction.typeIndex, location).field
                    checkData(field, instruction.dataSegment, "array.new_data")
                    repeat(2) { pop(ValType.I32) }
                    push(RefType(HeapType.Index(instruction.typeIndex), nullable = false))
                }
                is ArrayNewElem -> {
                    val field = arrayType(instruction.typeIndex, location).field
                    checkElement(field, instruction.elementSegment, "array.new_elem")
                    repeat(2) { pop(ValType.I32) }
                    push(RefType(HeapType.Index(instruction.typeIndex), nullable = false))
                }
                is ArrayGet -> {
                    val field = arrayType(instruction.typeIndex, location).field
                    checkAccess(field, instruction.extension, "array.get")
                    pop(ValType.I32)
                    pop(objectRef(instruction.typeIndex))
                    push(fieldValue(field))
                }
                is ArraySet -> {
                    val field = arrayType(instruction.typeIndex, location).field
                    requireMutable(field, "array.set")
                    pop(fieldValue(field))
                    pop(ValType.I32)
                    pop(objectRef(instruction.typeIndex))
                }
                ArrayLen -> {
                    val ref = popReference()
                    if (ref != null && !owner.heapSubtype(ref.heap, HeapType.Array)) {
                        invalidInstruction("array.len expected an array reference", instructionIndex)
                    }
                    push(ValType.I32)
                }
                is ArrayFill -> {
                    val field = arrayType(instruction.typeIndex, location).field
                    requireMutable(field, "array.fill")
                    pop(ValType.I32)
                    pop(fieldValue(field))
                    pop(ValType.I32)
                    pop(objectRef(instruction.typeIndex))
                }
                is ArrayCopy -> {
                    val destination = arrayType(instruction.destinationType, location).field
                    val source = arrayType(instruction.sourceType, location).field
                    requireMutable(destination, "array.copy")
                    if (!owner.isStorageSubtype(source.storage, destination.storage)) {
                        invalidInstruction("array.copy field types are incompatible", instructionIndex)
                    }
                    repeat(2) { pop(ValType.I32) }
                    pop(objectRef(instruction.sourceType))
                    pop(ValType.I32)
                    pop(objectRef(instruction.destinationType))
                }
                is ArrayInitData -> {
                    val field = arrayType(instruction.typeIndex, location).field
                    requireMutable(field, "array.init_data")
                    checkData(field, instruction.dataSegment, "array.init_data")
                    repeat(3) { pop(ValType.I32) }
                    pop(objectRef(instruction.typeIndex))
                }
                is ArrayInitElem -> {
                    val field = arrayType(instruction.typeIndex, location).field
                    requireMutable(field, "array.init_elem")
                    checkElement(field, instruction.elementSegment, "array.init_elem")
                    repeat(3) { pop(ValType.I32) }
                    pop(objectRef(instruction.typeIndex))
                }
                AnyConvertExtern -> {
                    val ref = popReference()
                    if (ref != null && !owner.heapSubtype(ref.heap, HeapType.Extern)) {
                        invalidInstruction("any.convert_extern expected externref", instructionIndex)
                    }
                    push(RefType(HeapType.Any, ref?.nullable ?: true))
                }
                ExternConvertAny -> {
                    val ref = popReference()
                    if (ref != null && !owner.heapSubtype(ref.heap, HeapType.Any)) {
                        invalidInstruction("extern.convert_any expected anyref", instructionIndex)
                    }
                    push(RefType(HeapType.Extern, ref?.nullable ?: true))
                }
                RefI31 -> {
                    pop(ValType.I32)
                    push(RefType(HeapType.I31, nullable = false))
                }
                I31GetS, I31GetU -> {
                    pop(I31RefType)
                    push(ValType.I32)
                }
            }
        }

        private fun validateDataArrayStorage(storage: StorageType, instructionIndex: Int) {
            val valid = when (storage) {
                StorageType.I8, StorageType.I16 -> true
                is StorageType.Value -> storage.type in setOf(
                    ValType.I32,
                    ValType.I64,
                    ValType.F32,
                    ValType.F64,
                    ValType.V128,
                )
            }
            if (!valid) {
                invalidInstruction("array data instruction requires numeric or packed storage", instructionIndex)
            }
        }

        private fun validateElementArrayStorage(
            storage: StorageType,
            elementIndex: Int,
            instructionIndex: Int,
        ) {
            val valueType = (storage as? StorageType.Value)?.type
            val refType = valueType as? RefType
                ?: invalidInstruction("array element instruction requires reference storage", instructionIndex)
            val segment = module.elementSegments[elementIndex]
            val segmentType = when (val mode = segment.mode) {
                is ElementMode.Active -> segment.activeType ?: FuncRefType
                is ElementMode.Passive -> mode.type
                is ElementMode.Declarative -> mode.type
            }
            if (!owner.isSubtype(segmentType, refType)) {
                invalidInstruction(
                    "element type $segmentType is not compatible with array field $refType",
                    instructionIndex,
                )
            }
        }

        private fun validateBrOnNull(depth: Int, branchOnNull: Boolean, instructionIndex: Int) {
            val target = controlAtDepth(depth, instructionIndex)
            recordBranchExit(target)
            if (branchOnNull) {
                val actual = popAny()
                val ref = actual as? RefType
                if (actual != null && ref == null) {
                    invalidInstruction("br_on_null expected a reference, found $actual", instructionIndex)
                }
                popAll(target.labelTypes)
                pushAll(target.labelTypes)
                push(ref?.copy(nullable = false))
            } else {
                val labelRef = target.labelTypes.lastOrNull() as? RefType
                    ?: invalidInstruction(
                        "br_on_non_null label must end in a reference type",
                        instructionIndex,
                    )
                pop(labelRef.copy(nullable = true))
                val prefix = target.labelTypes.dropLast(1)
                popAll(prefix)
                pushAll(prefix)
            }
        }

        private fun validateRefTestOrCast(instruction: RefCheck, instructionIndex: Int) {
            val target = instruction.targetType
            owner.validateReferenceType(target, instructionLocation(instructionIndex))
            val actual = popAny()
            val source = actual as? RefType
            if (actual != null && source == null) {
                invalidInstruction("reference cast expected a reference, found $actual", instructionIndex)
            }
            val sourceTop = when {
                owner.heapSubtype(target.heap, HeapType.Any) -> HeapType.Any
                owner.heapSubtype(target.heap, HeapType.Func) -> HeapType.Func
                owner.heapSubtype(target.heap, HeapType.Extern) -> HeapType.Extern
                owner.heapSubtype(target.heap, HeapType.Exn) -> HeapType.Exn
                else -> invalidInstruction(
                    "reference cast target $target has no reference hierarchy",
                    instructionIndex,
                )
            }
            val expectedSource = RefType(sourceTop, nullable = true)
            if (source != null && !owner.isSubtype(source, expectedSource)) {
                invalidInstruction(
                    "reference cast source $source is not in the target hierarchy $expectedSource",
                    instructionIndex,
                )
            }
            push(if (instruction is RefCast) target else ValType.I32)
        }

        private fun validateBrOnCast(instruction: BrOnCast, instructionIndex: Int) {
            val source = instruction.sourceType
            val castType = instruction.targetType
            val location = instructionLocation(instructionIndex)
            owner.validateReferenceType(source, location)
            owner.validateReferenceType(castType, location)
            if (!owner.isSubtype(castType, source)) {
                invalidInstruction(
                    "br_on_cast target $castType is not a subtype of source $source",
                    instructionIndex,
                )
            }

            pop(source)
            val target = controlAtDepth(instruction.depth, instructionIndex)
            val labelRef = target.labelTypes.lastOrNull() as? RefType
                ?: invalidInstruction(
                    "br_on_cast label must end in a reference type",
                    instructionIndex,
                )
            val difference = referenceTypeDifference(source, castType)
            val branchType = if (instruction.onFailure) difference else castType
            if (!owner.isSubtype(branchType, labelRef)) {
                invalidInstruction(
                    "br_on_cast branch type $branchType does not match label type $labelRef",
                    instructionIndex,
                )
            }

            recordBranchExit(target)
            val prefix = target.labelTypes.dropLast(1)
            popAll(prefix)
            pushAll(prefix)
            push(if (instruction.onFailure) castType else difference)
        }

        private fun referenceTypeDifference(source: RefType, removed: RefType): RefType =
            if (removed.nullable) source.copy(nullable = false) else source

        private fun validateUntypedSelect(instructionIndex: Int) {
            pop(ValType.I32)
            val right = popAny()
            val left = popAny()
            if (left is RefType || right is RefType) {
                invalidInstruction("untyped select does not accept reference operands", instructionIndex)
            }
            if (left != null && right != null && left !== right) {
                invalidInstruction("select operands have different types $left and $right", instructionIndex)
            }
            push(left ?: right)
        }

        private fun validateTypedSelect(types: List<ValType>, instructionIndex: Int) {
            if (types.size != 1) invalidInstruction("typed select must declare exactly one result type", instructionIndex)
            val type = types.single()
            owner.validateValueType(type, instructionLocation(instructionIndex))
            pop(ValType.I32)
            pop(type)
            pop(type)
            push(type)
        }

        private fun validateBlock(
            blockType: BlockType,
            body: List<Instr>,
            isLoop: Boolean,
            instructionIndex: Int,
        ) {
            val signature = blockSignature(blockType, instructionIndex)
            enterControl(
                body = body,
                labelTypes = if (isLoop) signature.params else signature.results,
                endTypes = signature.results,
                startTypes = signature.params,
                isLoop = isLoop,
            )
        }

        private fun validateIf(instruction: If, instructionIndex: Int) {
            pop(ValType.I32)
            val signature = blockSignature(instruction.blockType, instructionIndex)
            popAll(signature.params)
            enterArm(ValidatorArms(instruction, signature, operands.size), instruction.thenBody)
        }

        private fun enterArm(
            arms: ValidatorArms,
            body: List<Instr>,
            catchPayload: List<ValType>? = null,
        ) {
            // Each arm protects the stack prefix below its frame. Only the
            // previous arm's results need to be discarded before the next arm.
            while (operands.size > arms.height) operands.removeAt(operands.lastIndex)
            pushAll(catchPayload ?: arms.signature.params)
            pushControl(
                ValidatorControlFrame(
                    body = body,
                    instructionIndex = currentInstructionIndex,
                    labelTypes = arms.signature.results,
                    endTypes = arms.signature.results,
                    parameterCount = arms.signature.params.size,
                    height = arms.height,
                    isLoop = false,
                    enteredFromReachablePath = isCurrentPathReachable(),
                    entryInitializationCount = initializations.size,
                    isLegacyCatch = catchPayload != null,
                    arms = arms,
                ),
            )
        }

        private fun finishNested(frame: ValidatorControlFrame) {
            currentInstructionIndex = frame.instructionIndex
            val arms = frame.arms
            val reachable = leaveControl(frame.instructionIndex, propagatePathUnreachable = arms == null)
            if (arms == null) return

            // All arms start in the surrounding context. Join their reachability
            // once, after the last arm, even if an earlier arm cannot return.
            if (reachable) arms.reachable = true
            val index = arms.next++
            when (val instruction = arms.instruction) {
                is If -> if (index == 0) return enterArm(arms, instruction.elseBody)
                is LegacyTry -> {
                    val catch = instruction.catches.getOrNull(index)
                    if (catch != null) {
                        val payload = owner.tagType(catch.tagIndex, instructionLocation(frame.instructionIndex)).params
                        return enterArm(arms, catch.body, payload)
                    }
                    if (index == instruction.catches.size && instruction.catchAll != null) {
                        return enterArm(arms, instruction.catchAll, emptyList())
                    }
                    instruction.delegateDepth?.let { controlAtDepth(it, frame.instructionIndex) }
                }
                else -> error("unexpected control instruction with alternative arms")
            }
            if (!arms.reachable) markPathUnreachable()
        }

        private fun pushControl(frame: ValidatorControlFrame) {
            // The implicit function label does not count. Revalidation may
            // have a tighter ceiling than the one applied by the decoder.
            val depth = controls.size.toLong()
            if (depth > limits.maxControlNesting) {
                checkLimit("control nesting", depth, limits.maxControlNesting, "function $functionIndex")
            }
            controls.add(frame)
        }

        private fun validateBrTable(instruction: BrTable, instructionIndex: Int) {
            val defaultFrame = controlAtDepth(instruction.defaultTarget, instructionIndex)
            instruction.rawTargets.forEach { depth ->
                val target = controlAtDepth(depth, instructionIndex)
                if (target.labelTypes.size != defaultFrame.labelTypes.size) {
                    invalidInstruction("br_table targets have different label arities", instructionIndex)
                }
            }
            pop(ValType.I32)
            val branchTypes = ArrayList<ValType?>(defaultFrame.labelTypes.size)
            for (index in defaultFrame.labelTypes.indices.reversed()) {
                branchTypes.add(0, pop(defaultFrame.labelTypes[index]))
            }
            (instruction.rawTargets.asList() + instruction.defaultTarget).forEach { depth ->
                val target = controlAtDepth(depth, instructionIndex)
                recordBranchExit(target)
                branchTypes.forEachIndexed { index, actual ->
                    if (actual != null && !owner.isSubtype(actual, target.labelTypes[index])) {
                        invalidInstruction(
                            "br_table operand $actual does not match label type ${target.labelTypes[index]}",
                            instructionIndex,
                        )
                    }
                }
            }
            markUnreachable()
        }

        private fun validateCall(call: CallSite, instructionIndex: Int) {
            val location = instructionLocation(instructionIndex)
            val type = when (call) {
                is Call -> owner.functionType(call.funcIndex, location)
                is CallIndirect -> {
                    val signature = owner.requireTypeIndex(call.typeIndex, location)
                    val table = owner.tableType(call.tableIndex, location)
                    if (!isFunctionReference(table.element)) {
                        invalidInstruction("call_indirect table ${call.tableIndex} does not contain function references", instructionIndex)
                    }
                    pop(owner.indexValueType(table.limits.indexType))
                    signature
                }
                is CallRef -> {
                    val signature = owner.requireTypeIndex(call.typeIndex, location)
                    pop(RefType(HeapType.Index(call.typeIndex), nullable = true))
                    signature
                }
            }
            if (call.tail && !resultTypesSubtype(type.results, functionType.results)) {
                invalidInstruction("tail call results ${type.results} do not match function results ${functionType.results}", instructionIndex)
            }
            popAll(type.params)
            if (call.tail) markUnreachable() else pushAll(type.results)
        }

        private fun validateLoad(instruction: Load, instructionIndex: Int) {
            val access = scalarAccess(instruction.opcode)
            if (access == null || instruction.opcode !in 0x28..0x35) {
                invalidInstruction("unknown load opcode 0x${instruction.opcode.toString(16)}", instructionIndex)
            }
            validateAlignment(instruction.align, access.alignment, instructionIndex)
            validateMemoryOffset(instruction.memoryIndex, instruction.offset, instructionIndex)
            applySignature(listOf(memoryIndexType(instruction.memoryIndex, instructionIndex)), listOf(access.type))
        }

        private fun validateStore(instruction: StoreInstruction, instructionIndex: Int) {
            val access = scalarAccess(instruction.opcode)
            if (access == null || instruction.opcode !in 0x36..0x3E) {
                invalidInstruction("unknown store opcode 0x${instruction.opcode.toString(16)}", instructionIndex)
            }
            validateAlignment(instruction.align, access.alignment, instructionIndex)
            validateMemoryOffset(instruction.memoryIndex, instruction.offset, instructionIndex)
            applySignature(listOf(memoryIndexType(instruction.memoryIndex, instructionIndex), access.type), emptyList())
        }

        private fun validateSimd(instruction: Simd, index: Int) {
            val op = instruction.operation
            if (op.laneCount != 0) {
                val lane = if (instruction is Simd.Lane) instruction.lane else (instruction as Simd.Memory).lane
                if (lane !in 0 until op.laneCount) invalidInstruction("invalid lane index $lane for $op", index)
            }
            if (instruction is Simd.Shuffle &&
                (instruction.low or instruction.high) and 0xe0e0e0e0e0e0e0e0uL.toLong() != 0L
            ) invalidInstruction("shuffle lane index exceeds 31", index)
            popAll(op.inputs)
            if (instruction is Simd.Memory) {
                validateAlignment(instruction.align, op.alignment, index)
                validateMemoryOffset(instruction.memoryIndex, instruction.offset, index)
                pop(memoryIndexType(instruction.memoryIndex, index))
            }
            op.result?.let { push(it) }
        }

        private fun validateAlignment(actual: Int, maximum: Int, instructionIndex: Int) {
            if (actual < 0 || actual > maximum) {
                invalidInstruction("alignment exponent $actual exceeds natural alignment $maximum", instructionIndex)
            }
        }

        private fun validateMemoryOffset(memoryIndex: Int, offset: ULong, instructionIndex: Int) {
            val memory = owner.memoryType(memoryIndex, instructionLocation(instructionIndex))
            if (memory.limits.indexType == IndexType.I32 && offset > UInt.MAX_VALUE.toULong()) {
                invalidInstruction("memory offset $offset does not fit the i32 address type", instructionIndex)
            }
        }

        private fun validateMemoryFill(instruction: MemoryFill, instructionIndex: Int) {
            val address = memoryIndexType(instruction.memoryIndex, instructionIndex)
            applySignature(listOf(address, ValType.I32, address), emptyList())
        }

        private fun validateMemoryCopy(instruction: MemoryCopy, instructionIndex: Int) {
            val destination = memoryIndexType(instruction.dstIndex, instructionIndex)
            val source = memoryIndexType(instruction.srcIndex, instructionIndex)
            applySignature(listOf(destination, source, minimumAddressType(destination, source)), emptyList())
        }

        private fun validateMemoryInit(instruction: MemoryInit, instructionIndex: Int) {
            requireDataCount(instructionIndex)
            owner.requireIndex(instruction.dataSegment, module.dataSegments.size, "memory.init data segment")
            val address = memoryIndexType(instruction.memoryIndex, instructionIndex)
            applySignature(listOf(address, ValType.I32, ValType.I32), emptyList())
        }

        private fun validateIndexed(instruction: Indexed, instructionIndex: Int) {
            when (instruction) {
                is LocalGet -> push(localType(instruction.index, instructionIndex, requireInitialized = true))
                is LocalSet -> {
                    pop(localType(instruction.index, instructionIndex, requireInitialized = false))
                    initializeLocal(instruction.index)
                }
                is LocalTee -> {
                    val type = localType(instruction.index, instructionIndex, requireInitialized = false)
                    pop(type)
                    push(type)
                    initializeLocal(instruction.index)
                }
                is GlobalGet -> push(owner.globalType(instruction.index, instructionLocation(instructionIndex)).type)
                is GlobalSet -> {
                    val global = owner.globalType(instruction.index, instructionLocation(instructionIndex))
                    if (global.mutability != Mutability.VAR) {
                        invalidInstruction("global.set targets immutable global ${instruction.index}", instructionIndex)
                    }
                    pop(global.type)
                }
                is TableGet -> {
                    val table = owner.tableType(instruction.index, instructionLocation(instructionIndex))
                    pop(owner.indexValueType(table.limits.indexType))
                    push(table.element)
                }
                is TableSet -> {
                    val table = owner.tableType(instruction.index, instructionLocation(instructionIndex))
                    pop(table.element)
                    pop(owner.indexValueType(table.limits.indexType))
                }
            }
        }

        private fun validateBulk(instruction: Bulk, instructionIndex: Int) {
            when (instruction) {
                is MemoryInit -> validateMemoryInit(instruction, instructionIndex)
                is DataDrop -> {
                    requireDataCount(instructionIndex)
                    owner.requireIndex(instruction.dataSegment, module.dataSegments.size, "data.drop data segment")
                }
                is MemoryCopy -> validateMemoryCopy(instruction, instructionIndex)
                is MemoryFill -> validateMemoryFill(instruction, instructionIndex)
                is TableInit -> validateTableInit(instruction.elementIndex, instruction.tableIndex, instructionIndex)
                is ElementDrop ->
                    owner.requireIndex(instruction.elementIndex, module.elementSegments.size, "elem.drop element segment")
                is TableCopy -> validateTableCopy(instruction.dstIndex, instruction.srcIndex, instructionIndex)
                is TableGrow -> validateTableGrow(instruction.tableIndex, instructionIndex)
                is TableSize -> {
                    val table = owner.tableType(instruction.tableIndex, instructionLocation(instructionIndex))
                    push(owner.indexValueType(table.limits.indexType))
                }
                is TableFill -> validateTableFill(instruction.tableIndex, instructionIndex)
            }
        }

        private fun validateTableInit(elementIndex: Int, tableIndex: Int, instructionIndex: Int) {
            owner.requireIndex(elementIndex, module.elementSegments.size, "table.init element segment")
            val segment = module.elementSegments[elementIndex]
            val segmentType = when (val mode = segment.mode) {
                is ElementMode.Active -> segment.activeType ?: FuncRefType
                is ElementMode.Passive -> mode.type
                is ElementMode.Declarative -> mode.type
            }
            val table = owner.tableType(tableIndex, instructionLocation(instructionIndex))
            if (!owner.isSubtype(segmentType, table.element)) {
                invalidInstruction("table.init element type $segmentType does not match ${table.element}", instructionIndex)
            }
            val address = owner.indexValueType(table.limits.indexType)
            applySignature(listOf(address, ValType.I32, ValType.I32), emptyList())
        }

        private fun validateTableCopy(destinationIndex: Int, sourceIndex: Int, instructionIndex: Int) {
            val destination = owner.tableType(destinationIndex, instructionLocation(instructionIndex))
            val source = owner.tableType(sourceIndex, instructionLocation(instructionIndex))
            if (!owner.isSubtype(source.element, destination.element)) {
                invalidInstruction("table.copy source element type ${source.element} does not match ${destination.element}", instructionIndex)
            }
            val destinationAddress = owner.indexValueType(destination.limits.indexType)
            val sourceAddress = owner.indexValueType(source.limits.indexType)
            applySignature(
                listOf(destinationAddress, sourceAddress, minimumAddressType(destinationAddress, sourceAddress)),
                emptyList(),
            )
        }

        private fun validateTableGrow(tableIndex: Int, instructionIndex: Int) {
            val table = owner.tableType(tableIndex, instructionLocation(instructionIndex))
            val address = owner.indexValueType(table.limits.indexType)
            applySignature(listOf(table.element, address), listOf(address))
        }

        private fun validateTableFill(tableIndex: Int, instructionIndex: Int) {
            val table = owner.tableType(tableIndex, instructionLocation(instructionIndex))
            val address = owner.indexValueType(table.limits.indexType)
            applySignature(listOf(address, table.element, address), emptyList())
        }

        private fun blockSignature(blockType: BlockType, instructionIndex: Int): ValidatorBlockSignature = when (blockType) {
            BlockType.Empty -> ValidatorBlockSignature(emptyList(), emptyList())
            is BlockType.Single -> {
                owner.validateValueType(blockType.type, instructionLocation(instructionIndex))
                ValidatorBlockSignature(emptyList(), listOf(blockType.type))
            }
            is BlockType.TypeIndex -> {
                val type = owner.requireTypeIndex(blockType.index, instructionLocation(instructionIndex))
                ValidatorBlockSignature(type.params, type.results)
            }
        }

        private fun enterControl(
            body: List<Instr>,
            labelTypes: List<ValType>,
            endTypes: List<ValType>,
            startTypes: List<ValType>,
            isLoop: Boolean,
        ) {
            val enteredFromReachablePath = isCurrentPathReachable()
            popAll(startTypes)
            val height = operands.size
            pushAll(startTypes)
            pushControl(
                ValidatorControlFrame(
                    body,
                    currentInstructionIndex,
                    labelTypes,
                    endTypes,
                    startTypes.size,
                    height,
                    isLoop,
                    enteredFromReachablePath,
                    initializations.size,
                ),
            )
        }

        private fun leaveControl(instructionIndex: Int, propagatePathUnreachable: Boolean = true): Boolean {
            val frame = controls.lastOrNull()
                ?: invalidInstruction("internal control stack underflow", instructionIndex)
            popAll(frame.endTypes)
            if (operands.size != frame.height) {
                invalidInstruction("control block leaves unexpected values on the stack", instructionIndex)
            }
            controls.removeAt(controls.lastIndex)
            pushAll(frame.endTypes)
            val hasReachableExit = (frame.enteredFromReachablePath && !frame.pathUnreachable) ||
                frame.hasBranchExit
            // A block signature cannot carry local initialization out of the
            // frame, even when every arm initializes the same local.
            while (initializations.size > frame.entryInitializationCount) {
                initializedLocals[initializations.removeLast()] = false
            }
            if (!hasReachableExit && propagatePathUnreachable && controls.isNotEmpty()) {
                markPathUnreachable()
            }
            return hasReachableExit
        }

        private fun controlAtDepth(depth: Int, instructionIndex: Int): ValidatorControlFrame {
            if (depth < 0 || depth >= controls.size) {
                invalidInstruction("unknown label depth ${depth.toUInt()}", instructionIndex)
            }
            return controls[controls.lastIndex - depth]
        }

        private fun currentControl(): ValidatorControlFrame = controls.lastOrNull()
            ?: invalidInstruction("instruction outside a control frame")

        private fun markUnreachable() {
            val frame = currentControl()
            while (operands.size > frame.height) operands.removeAt(operands.lastIndex)
            frame.unreachable = true
            frame.pathUnreachable = true
        }

        /**
         * Record that execution cannot reach the following instruction without
         * making the enclosing operand stack polymorphic. A completed nested
         * construct still has its declared result types at its boundary.
         */
        private fun markPathUnreachable() {
            currentControl().pathUnreachable = true
        }

        private fun recordBranchExit(target: ValidatorControlFrame) {
            if (!target.isLoop && isCurrentPathReachable()) target.hasBranchExit = true
        }

        private fun isCurrentPathReachable(): Boolean {
            val frame = controls.lastOrNull() ?: return true
            return frame.enteredFromReachablePath && !frame.pathUnreachable
        }

        private fun pop(expected: ValType): ValType? {
            val actual = popAny()
            if (actual != null && !owner.isSubtype(actual, expected)) {
                invalidInstruction("expected $expected on the stack, found $actual")
            }
            return actual
        }

        private fun popAny(): ValType? {
            val frame = currentControl()
            if (operands.size == frame.height) {
                if (frame.unreachable) return null
                invalidInstruction("operand stack underflow")
            }
            return operands.removeAt(operands.lastIndex)
        }

        private fun popAll(types: List<ValType>) {
            for (index in types.indices.reversed()) pop(types[index])
        }

        private fun push(type: ValType?) {
            operands.add(type)
        }

        private fun pushAll(types: List<ValType>) {
            operands.addAll(types)
        }

        private fun applySignature(params: List<ValType>, results: List<ValType>) {
            popAll(params)
            pushAll(results)
        }

        private fun localType(index: Int, instructionIndex: Int, requireInitialized: Boolean): ValType {
            if (index < 0 || index >= locals.size) {
                invalidInstruction("unknown local index ${index.toUInt()} (size ${locals.size})", instructionIndex)
            }
            // Stack polymorphism in dead code only affects operands. A local
            // still needs a prior assignment in the current lexical scope.
            if (requireInitialized && !initializedLocals[index]) {
                invalidInstruction("local.get reads uninitialized non-null local $index", instructionIndex)
            }
            return locals[index]
        }

        private fun initializeLocal(index: Int) {
            if (initializedLocals[index]) return
            initializedLocals[index] = true
            initializations.addLast(index)
        }

        private fun memoryIndexType(index: Int, instructionIndex: Int): ValType {
            val memory = owner.memoryType(index, instructionLocation(instructionIndex))
            return owner.indexValueType(memory.limits.indexType)
        }

        private fun requireDataCount(instructionIndex: Int) {
            if (module.dataCount == null) {
                invalidInstruction("bulk-memory data instruction requires a data-count section", instructionIndex)
            }
        }

        private fun isFunctionReference(type: ValType): Boolean =
            type is RefType && owner.heapSubtype(type.heap, HeapType.Func)

        private fun minimumAddressType(left: ValType, right: ValType): ValType =
            if (left === ValType.I32 || right === ValType.I32) ValType.I32 else ValType.I64

        private fun resultTypesSubtype(actual: List<ValType>, expected: List<ValType>): Boolean =
            actual.size == expected.size && actual.indices.all { owner.isSubtype(actual[it], expected[it]) }

        private fun instructionLocation(index: Int): String = "function $functionIndex instruction $index"

        private fun invalidInstruction(message: String, index: Int = currentInstructionIndex): Nothing =
            throw InvalidModule(message, functionIndex, index)
    }

    private companion object {
        val WASM32_MAX_MEMORY_PAGES: ULong = 65_536uL
        val WASM64_MAX_MEMORY_PAGES: ULong = 1uL shl 48
        val WASM32_MAX_TABLE_ELEMENTS: ULong = UInt.MAX_VALUE.toULong()

        fun saturatingAdd(left: Long, right: Long): Long =
            if (right > Long.MAX_VALUE - left) Long.MAX_VALUE else left + right

        fun collectRefFuncs(instructions: List<Instr>, destination: MutableSet<Int>) {
            instructions.forEach { instruction ->
                if (instruction is RefFunc) destination.add(instruction.funcIndex)
            }
        }
    }
}
