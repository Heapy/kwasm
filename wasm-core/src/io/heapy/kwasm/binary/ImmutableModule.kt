package io.heapy.kwasm.binary

/**
 * A list implementation that cannot be recovered as a [MutableList] by a
 * caller. Kotlin's ordinary `toList()` may return an ArrayList whose mutation
 * methods remain reachable through a cast, which is unsuitable for a
 * validated, shareable module graph.
 */
internal class FrozenList<T>(source: Collection<T>) : AbstractList<T>() {
    private val values: Array<Any?> = source.toTypedArray<Any?>()

    override val size: Int
        get() = values.size

    @Suppress("UNCHECKED_CAST")
    override fun get(index: Int): T = values[index] as T
}

internal fun <T> Collection<T>.frozen(): List<T> = if (isEmpty()) emptyList() else FrozenList(this)

/**
 * A planner's cache entry for one frozen body. Declared here so the runtime
 * planner, which this package must not reference, can still park a whole entry
 * on the body it planned.
 */
internal interface FrozenCodeCache

/**
 * [linearHotCodeCache] holds a whole cache entry behind a single reference, so
 * two planners racing over a shared module can only lose an entry; neither can
 * read an owner and a plan that belong to different planners.
 */
internal class FrozenInstructions private constructor(
    source: List<Instr>,
    // Unique within a frozen function, including distinct empty arms. This
    // avoids structural hashing of nested instructions during stack inspection.
    val bodyIndex: Int,
) : AbstractList<Instr>() {
    private val values = source.toTypedArray()

    internal var linearHotCodeCache: FrozenCodeCache? = null

    override val size: Int
        get() = values.size

    override fun get(index: Int): Instr = values[index]

    internal companion object {
        // Build private arrays first and publish only once all child bodies are
        // detached. The host call stack is independent of the nesting limit.
        fun freeze(source: List<Instr>): FrozenInstructions {
            val pending = ArrayDeque<FrozenInstructions>()
            var nextBodyIndex = 0
            fun child(body: List<Instr>): FrozenInstructions {
                val copy = FrozenInstructions(body, nextBodyIndex++)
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
    FrozenInstructions.freeze(instructions)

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
