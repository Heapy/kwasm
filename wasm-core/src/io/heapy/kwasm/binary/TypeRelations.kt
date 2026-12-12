package io.heapy.kwasm.binary

/** Core GC/typed-reference subtyping over a validated module's type graph. */
internal fun Module.isHeapSubtype(actual: HeapType, expected: HeapType): Boolean {
    if (actual == expected) return actual !is HeapType.Index || actual.value in types.indices

    if (actual is HeapType.Index) {
        if (expected is HeapType.Index) {
            return anySupertype(actual.value) { it == expected.value }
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
 * Structural recursive-type equivalence across two module type-index spaces.
 *
 * Raw Kotlin data-class equality is insufficient here because an indexed
 * reference in one module may denote the same recursive shape at a different
 * numeric index in another module. The coinductive pair set also makes this
 * total for mutually recursive function/GC types.
 */
internal fun functionTypesEquivalent(
    leftModule: Module?,
    left: FuncType,
    rightModule: Module?,
    right: FuncType,
): Boolean = CrossModuleTypeEquivalence(leftModule, rightModule).function(left, right)

internal fun valueTypesEquivalent(
    leftModule: Module?,
    left: ValType,
    rightModule: Module?,
    right: ValType,
): Boolean = CrossModuleTypeEquivalence(leftModule, rightModule).valueType(left, right)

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

    val actualHeap = actualRef.heap
    val expectedHeap = expectedRef.heap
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
    private val leftModule: Module?,
    private val rightModule: Module?,
) {
    // Most comparisons terminate without following an index. Allocate traversal
    // state only when comparing distinct definitions, and never recurse on the
    // host stack for a chain of references in a guest's type graph.
    private class Work {
        val seen = hashSetOf<Pair<Int, Int>>()
        val pending = ArrayDeque<Pair<Int, Int>>()
    }

    private var work: Work? = null

    fun function(left: FuncType, right: FuncType): Boolean =
        definitions(left, right) && checkPending()

    fun valueType(left: ValType, right: ValType): Boolean = value(left, right) && checkPending()

    fun indexedType(leftIndex: Int, rightIndex: Int): Boolean =
        indexed(leftIndex, rightIndex) && checkPending()

    private fun checkPending(): Boolean {
        val pending = work?.pending ?: return true
        val leftTypes = checkNotNull(leftModule).types
        val rightTypes = checkNotNull(rightModule).types
        while (pending.isNotEmpty()) {
            val (left, right) = pending.removeLast()
            if (!definitions(leftTypes[left], rightTypes[right])) return false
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
        if (leftModule === rightModule && leftIndex == rightIndex) return true
        val state = work ?: Work().also { work = it }
        val pair = leftIndex to rightIndex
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
private inline fun Module.anySupertype(actual: Int, matches: (Int) -> Boolean): Boolean {
    var current = actual
    while (current in types.indices) {
        if (matches(current)) return true
        val parent = types[current].supertypes.singleOrNull() ?: break
        if (parent >= current) break // Validation may still be checking this module.
        current = parent
    }
    return false
}
