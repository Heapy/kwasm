package io.heapy.kwasm.binary

/** Frozen declarations and their signatures share the same local index on every host. */
internal class LocalFunctions(
    source: List<Function>,
    types: List<DefinedType>,
) : AbstractList<Function>() {
    private val declarations = run {
        val bodies = FrozenInstructions.Builder()
        Array(source.size) { i ->
            val function = source[i]
            function.copy(locals = function.locals.frozen(), body = bodies.freeze(function.body))
        }
    }

    // Module validation diagnoses invalid type indices before execution can use this column.
    private val signatures = Array(declarations.size) { types.getOrNull(declarations[it].typeIndex) as? FuncType }

    override val size: Int get() = declarations.size
    override fun get(index: Int): Function = declarations[index]
    fun type(index: Int): FuncType = checkNotNull(signatures[index])
}

/**
 * A list implementation that cannot be recovered as a [MutableList] by a
 * caller. Kotlin's ordinary `toList()` may return an ArrayList whose mutation
 * methods remain reachable through a cast, which is unsuitable for a
 * validated, shareable module graph.
 */
internal class FrozenList<T> private constructor(private val values: Array<Any?>) : AbstractList<T>() {
    constructor(source: Collection<T>) : this(source.toTypedArray<Any?>())
    constructor(size: Int, read: (Int) -> T) : this(Array<Any?>(size) { read(it) })

    override val size: Int
        get() = values.size

    @Suppress("UNCHECKED_CAST")
    override fun get(index: Int): T = values[index] as T
}

internal fun <T> Collection<T>.frozen(): List<T> = when {
    isEmpty() -> emptyList()
    this is FrozenList<T> -> this
    else -> FrozenList(this)
}

/**
 * A module-local ordinal for tooling and a reference-identity key for runtime caches.
 * Even equal empty arms have distinct identities. Keys never retain code or a store.
 */
internal class BodyId(val ordinal: Int)

internal class FrozenInstructions private constructor(
    source: List<Instr>,
    val id: BodyId,
) : AbstractList<Instr>() {
    private val values = source.toTypedArray()

    override val size: Int
        get() = values.size

    override fun get(index: Int): Instr = values[index]

    internal class Builder {
        private var nextBodyIndex = 0

        // Build private arrays first and publish only once all child bodies are
        // detached. The host call stack is independent of the nesting limit.
        fun freeze(source: List<Instr>): FrozenInstructions {
            val pending = ArrayDeque<FrozenInstructions>()
            fun child(body: List<Instr>): FrozenInstructions {
                val copy = FrozenInstructions(body, BodyId(nextBodyIndex++))
                if (body.isNotEmpty()) pending.addLast(copy)
                return copy
            }
            val root = child(source)
            while (pending.isNotEmpty()) {
                val values = pending.removeLast().values
                for (index in values.indices) {
                    values[index] = when (val instruction = values[index]) {
                        is Instr.SelectT -> instruction.copy(types = instruction.types.frozen())
                        is Instr.Block -> instruction.copy(body = child(instruction.body))
                        is Instr.Loop -> instruction.copy(body = child(instruction.body))
                        is Instr.If -> instruction.copy(
                            thenBody = child(instruction.thenBody),
                            elseBody = child(instruction.elseBody),
                        )
                        is Instr.BrTable -> Instr.BrTable(instruction.rawTargets, instruction.defaultTarget)
                        is Instr.TryTable -> instruction.copy(
                            catches = instruction.catches.frozen(),
                            body = child(instruction.body),
                        )
                        is Instr.LegacyTry -> instruction.copy(
                            body = child(instruction.body),
                            catches = instruction.catches.map {
                                it.copy(body = child(it.body))
                            }.frozen(),
                            catchAll = instruction.catchAll?.let(::child),
                        )
                        is Instr.RawImmediate -> Instr.RawImmediate(
                            instruction.opcode,
                            instruction.rawImmediates,
                            instruction.rawBytes,
                        )
                        else -> instruction
                    }
                }
            }
            return root
        }
    }
}

internal fun freezeDefinedType(index: Int, type: DefinedType): DefinedType =
    when (type) {
        is FuncType -> type.frozenAt(index)
        is StructType -> type.copy(
            fields = type.fields.frozen(),
            supertypes = type.supertypes.frozen(),
        )
        is ArrayType -> type.copy(supertypes = type.supertypes.frozen())
    }

internal fun freezeInstructions(instructions: List<Instr>): List<Instr> =
    FrozenInstructions.Builder().freeze(instructions)

internal fun freezeElementSegment(segment: ElementSegment): ElementSegment {
    val frozenOffset = segment.offset?.let(::freezeInstructions)
    val frozenMode =
        when (val mode = segment.mode) {
            is ElementMode.Active -> mode.copy(offset = freezeInstructions(mode.offset))
            is ElementMode.Passive -> mode
            is ElementMode.Declarative -> mode
        }
    return segment.copy(
        offset = frozenOffset,
        mode = frozenMode,
        exprs = segment.exprs.map(::freezeInstructions).frozen(),
    )
}

internal fun freezeDataSegment(segment: DataSegment): DataSegment {
    val mode =
        when (val current = segment.mode) {
            is DataMode.Active -> current.copy(offset = freezeInstructions(current.offset))
            DataMode.Passive -> current
        }
    return segment.withFrozenMode(mode)
}
