package io.heapy.kwasm.binary

/** Core GC/typed-reference subtyping over a validated module's type graph. */
internal fun Module.isHeapSubtype(actual: HeapType, expected: HeapType): Boolean =
    typeSpace.isHeapSubtype(actual, expected)

private fun TypeSpace.isHeapSubtype(actual: HeapType, expected: HeapType): Boolean {
    if (actual == expected) return actual !is HeapType.Index || actual.value in types.indices

    if (actual is HeapType.Index) {
        if (expected is HeapType.Index) {
            if (expected.value !in types.indices) return false
            return anySupertype(actual.value) {
                it == expected.value || CrossModuleTypeEquivalence(this, this).indexedType(it, expected.value)
            }
        }
        return when (types.getOrNull(actual.value)) {
            is FuncType -> expected === HeapType.Func
            is StructType ->
                expected === HeapType.Struct ||
                    expected === HeapType.Eq ||
                    expected === HeapType.Any
            is ArrayType ->
                expected === HeapType.Array ||
                    expected === HeapType.Eq ||
                    expected === HeapType.Any
            null -> false
        }
    }

    return when (actual) {
        HeapType.NoFunc ->
            expected === HeapType.Func ||
                expected is HeapType.Index && types.getOrNull(expected.value) is FuncType
        HeapType.NoExtern -> expected === HeapType.Extern
        HeapType.NoExn -> expected === HeapType.Exn
        HeapType.None ->
            expected === HeapType.I31 ||
                expected === HeapType.Struct ||
                expected === HeapType.Array ||
                expected === HeapType.Eq ||
                expected === HeapType.Any ||
                expected is HeapType.Index &&
                when (types.getOrNull(expected.value)) {
                    is StructType, is ArrayType -> true
                    else -> false
                }
        HeapType.I31 -> expected === HeapType.Eq || expected === HeapType.Any
        HeapType.Struct -> expected === HeapType.Eq || expected === HeapType.Any
        HeapType.Array -> expected === HeapType.Eq || expected === HeapType.Any
        HeapType.Eq -> expected === HeapType.Any
        else -> false
    }
}

internal fun Module.isValueSubtype(actual: ValType, expected: ValType): Boolean {
    return valueTypeSubtypeAcross(this, actual, this, expected)
}

/**
 * Function imports and calls accept a declared subtype. A signature provided
 * by a host has no enclosing declaration to supply a supertype chain.
 * Tag imports continue to require equivalence in both directions.
 */
internal fun functionTypeMatches(
    actualModule: Module?,
    actual: FuncType,
    expectedModule: Module,
    expected: FuncType,
): Boolean {
    if (actual === expected && actualModule === expectedModule) return true
    if (actualModule == null || actual.supertypes.isEmpty() ||
        actualModule.types.getOrNull(actual.definitionIndex) !== actual
    ) {
        return functionTypesEquivalent(actualModule, actual, expectedModule, expected)
    }
    return actualModule.typeSpace.anySupertype(actual.definitionIndex) { index ->
        val candidate = actualModule.types[index] as? FuncType ?: return@anySupertype false
        functionTypesEquivalent(actualModule, candidate, expectedModule, expected)
    }
}

/**
 * Structural recursive-type equivalence across two module type-index spaces.
 *
 * Raw Kotlin data-class equality is insufficient here because an indexed
 * reference in one module may denote the same recursive shape at a different
 * numeric index in another module. A definition denotes a position in a
 * whole recursion group. References inside it use relative positions, while
 * references to earlier groups compare their definitions.
 */
internal fun functionTypesEquivalent(
    leftModule: Module?,
    left: FuncType,
    rightModule: Module?,
    right: FuncType,
): Boolean = CrossModuleTypeEquivalence(leftModule?.typeSpace, rightModule?.typeSpace).function(left, right)

internal fun valueTypesEquivalent(
    leftModule: Module?,
    left: ValType,
    rightModule: Module?,
    right: ValType,
): Boolean = CrossModuleTypeEquivalence(leftModule?.typeSpace, rightModule?.typeSpace).valueType(left, right)

internal fun valueTypeSubtypeAcross(
    actualModule: Module?,
    actual: ValType,
    expectedModule: Module?,
    expected: ValType,
): Boolean {
    // Scalar types and the reference abbreviations are singletons. An indexed
    // reference, even the very same object, still needs its module context.
    if (actual === expected && actual !is RefType) return true
    val actualRef = normalizeRefType(actual) as? RefType ?: return false
    val expectedRef = normalizeRefType(expected) as? RefType ?: return false
    if (actualRef.nullable && !expectedRef.nullable) return false

    return heapTypeSubtypeAcross(actualModule?.typeSpace, actualRef.heap, expectedModule?.typeSpace, expectedRef.heap)
}

internal fun heapTypeSubtypeAcross(
    actualModule: TypeSpace?,
    actualHeap: HeapType,
    expectedModule: TypeSpace?,
    expectedHeap: HeapType,
): Boolean {
    return when {
        actualHeap is HeapType.Index && expectedHeap is HeapType.Index -> {
            if (actualModule == null || expectedModule == null) return false
            if (expectedHeap.value !in expectedModule.types.indices) return false
            actualModule.anySupertype(actualHeap.value) { index ->
                (actualModule === expectedModule && index == expectedHeap.value) ||
                    CrossModuleTypeEquivalence(actualModule, expectedModule)
                        .indexedType(index, expectedHeap.value)
            }
        }
        actualHeap is HeapType.Index -> {
            val module = actualModule ?: return false
            module.isHeapSubtype(actualHeap, expectedHeap)
        }
        expectedHeap is HeapType.Index -> {
            val module = expectedModule ?: return false
            module.isHeapSubtype(actualHeap, expectedHeap)
        }
        else -> isAbstractHeapSubtype(actualHeap, expectedHeap)
    }
}

private class CrossModuleTypeEquivalence(
    private val leftModule: TypeSpace?,
    private val rightModule: TypeSpace?,
) {
    // Most comparisons terminate without following an index. Allocate traversal
    // state only when comparing distinct definitions, and never recurse on the
    // host stack for a chain of references in a guest's type graph.
    private class Work {
        val seen = hashSetOf<Pair<Int, Int>>()
        val pending = ArrayDeque<Pair<Int, Int>>()
    }

    private var work: Work? = null

    private var leftStart = 0
    private var rightStart = 0
    private var groupSize = 0

    fun function(left: FuncType, right: FuncType): Boolean {
        val l = left.definitionIndex
        val r = right.definitionIndex
        if (l >= 0 && r >= 0 && leftModule?.types?.getOrNull(l) === left &&
            rightModule?.types?.getOrNull(r) === right
        ) {
            if (leftModule === rightModule && l == r) return true
            if (leftModule.groupAt(l) != null || rightModule.groupAt(r) != null) {
                return indexedType(l, r)
            }
            leftStart = l
            rightStart = r
            groupSize = 1
        }
        // Host-provided signatures need not be declarations in a module.
        return definitions(left, right) && checkPending()
    }

    fun valueType(left: ValType, right: ValType): Boolean = value(left, right) && checkPending()

    fun indexedType(leftIndex: Int, rightIndex: Int): Boolean =
        indexed(leftIndex, rightIndex) && checkPending()

    private fun checkPending(): Boolean {
        val pending = work?.pending ?: return true
        val left = checkNotNull(leftModule)
        val right = checkNotNull(rightModule)
        while (pending.isNotEmpty()) {
            val (l, r) = pending.removeLast()
            leftStart = l
            rightStart = r
            groupSize = left.groupAt(l)?.size ?: 1
            for (offset in 0 until groupSize) {
                if (!definitions(left.types[l + offset], right.types[r + offset])) return false
            }
        }
        return true
    }

    private fun definitions(left: DefinedType, right: DefinedType): Boolean {
        if (left.isFinal != right.isFinal || left.supertypes.size != right.supertypes.size) {
            return false
        }
        if (!left.supertypes.indices.all { index ->
                indexed(left.supertypes[index], right.supertypes[index])
            }
        ) {
            return false
        }
        return when {
            left is FuncType && right is FuncType ->
                valueLists(left.params, right.params) &&
                    valueLists(left.results, right.results)
            left is StructType && right is StructType ->
                left.fields.size == right.fields.size &&
                    left.fields.indices.all { field(left.fields[it], right.fields[it]) }
            left is ArrayType && right is ArrayType -> field(left.field, right.field)
            else -> false
        }
    }

    private fun field(left: FieldType, right: FieldType): Boolean =
        left.mutability == right.mutability && storage(left.storage, right.storage)

    private fun storage(left: StorageType, right: StorageType): Boolean =
        when {
            left === StorageType.I8 && right === StorageType.I8 -> true
            left === StorageType.I16 && right === StorageType.I16 -> true
            left is StorageType.Value && right is StorageType.Value ->
                value(left.type, right.type)
            else -> false
        }

    private fun valueLists(left: List<ValType>, right: List<ValType>): Boolean =
        left.size == right.size && left.indices.all { value(left[it], right[it]) }

    private fun value(left: ValType, right: ValType): Boolean {
        val normalizedLeft = normalizeRefType(left)
        val normalizedRight = normalizeRefType(right)
        if (normalizedLeft !is RefType || normalizedRight !is RefType) {
            return normalizedLeft == normalizedRight
        }
        if (normalizedLeft.nullable != normalizedRight.nullable) return false
        return heap(normalizedLeft.heap, normalizedRight.heap)
    }

    private fun heap(left: HeapType, right: HeapType): Boolean =
        if (left is HeapType.Index && right is HeapType.Index) {
            indexed(left.value, right.value)
        } else {
            left == right
        }

    private fun indexed(leftIndex: Int, rightIndex: Int): Boolean {
        val leftTypes = leftModule?.types ?: return false
        val rightTypes = rightModule?.types ?: return false
        if (leftIndex !in leftTypes.indices || rightIndex !in rightTypes.indices) return false
        val leftOffset = leftIndex - leftStart
        val rightOffset = rightIndex - rightStart
        if (leftOffset in 0 until groupSize || rightOffset in 0 until groupSize) {
            // A bound variable and a reference to a preceding definition are
            // different even if both indexes resolve to the same module type.
            return leftOffset == rightOffset
        }
        if (leftModule === rightModule && leftIndex == rightIndex) return true
        val leftGroup = leftModule.groupAt(leftIndex)
        val rightGroup = rightModule.groupAt(rightIndex)
        if (leftGroup?.size != rightGroup?.size) return false
        val l = leftGroup?.startTypeIndex ?: leftIndex
        val r = rightGroup?.startTypeIndex ?: rightIndex
        if (leftIndex - l != rightIndex - r) return false
        val state = work ?: Work().also { work = it }
        val pair = l to r
        if (state.seen.add(pair)) state.pending.addLast(pair)
        return true
    }
}

internal fun normalizeRefType(type: ValType): ValType = when (type) {
    ValType.Ref.FuncRef -> FuncRefType
    ValType.Ref.ExternRef -> ExternRefType
    else -> type
}

internal fun isAbstractHeapSubtype(actual: HeapType, expected: HeapType): Boolean {
    if (actual == expected) return true
    return when (actual) {
        HeapType.NoFunc -> expected === HeapType.Func
        HeapType.NoExtern -> expected === HeapType.Extern
        HeapType.NoExn -> expected === HeapType.Exn
        HeapType.None ->
            expected === HeapType.I31 ||
                expected === HeapType.Struct ||
                expected === HeapType.Array ||
                expected === HeapType.Eq ||
                expected === HeapType.Any
        HeapType.I31 -> expected === HeapType.Eq || expected === HeapType.Any
        HeapType.Struct -> expected === HeapType.Eq || expected === HeapType.Any
        HeapType.Array -> expected === HeapType.Eq || expected === HeapType.Any
        HeapType.Eq -> expected === HeapType.Any
        is HeapType.Index -> false
        else -> false
    }
}

/** A valid definition has at most one supertype, always at an earlier index. */
private inline fun TypeSpace.anySupertype(actual: Int, matches: (Int) -> Boolean): Boolean {
    var current = actual
    while (current in types.indices) {
        if (matches(current)) return true
        val parent = types[current].supertypes.singleOrNull() ?: break
        if (parent >= current) break // Validation may still be checking this module.
        current = parent
    }
    return false
}
