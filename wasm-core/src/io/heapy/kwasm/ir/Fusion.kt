package io.heapy.kwasm.ir

/**
 * One optional byte per source PC. Positive entries pack a family and the number
 * of covered instructions. A negative entry is a complete stack expression of
 * that length. Zero leaves the instruction alone. Every PC remains enterable.
 */
internal object Fusion {
    const val STACK_SET = 1
    const val OPERAND = 2
    const val PAIR = 3
    const val PAIR_SET = 4
    const val UPDATE_BRANCH = 5
    const val COMPARE_BRANCH = 6
    const val LOAD = 7
    const val LOAD_SET = 8
    const val LOAD_TEE = 9
    const val TWO_SLOT = 10
    const val EXPRESSION = 11
    const val FIELD_PATH = 12
    const val MAX_DEPTH = 8
    private const val MIN_LENGTH = 6
    private const val MAX_LENGTH = 127

    fun encode(kind: Int, length: Int): Byte =
        if (kind == EXPRESSION) (-length).toByte() else ((kind shl 3) or length).toByte()

    fun kind(code: Int): Int = if (code < 0) EXPRESSION else code ushr 3
    fun length(code: Int): Int = if (code < 0) -code else code and 7
    fun stackGrowth(code: Int): Int = when {
        code < 0 -> MAX_DEPTH
        kind(code) == FIELD_PATH -> 1
        else -> 2
    }

    fun plan(body: ExecutableBody, twoSlot: Boolean): ByteArray? {
        var entries: ByteArray? = null
        for (pc in 0 until body.size - 1) {
            val code = body.match(pc, twoSlot)
            if (code == 0.toByte()) continue
            if (entries == null) entries = ByteArray(body.size)
            entries[pc] = code
        }
        return entries
    }

    private fun ExecutableBody.match(pc: Int, twoSlot: Boolean): Byte {
        val first = this[pc].opcode
        val second = this[pc + 1].opcode
        if (!first.producer()) {
            return if (second == 0x21 && first.binary()) encode(STACK_SET, 2) else 0
        }
        if (second.binary()) return encode(OPERAND, if (opcodeAt(pc + 2) == 0x21) 3 else 2)
        if (first == 0x20 && second.load()) {
            val count = if (opcodeAt(pc + 2).load()) 3 else 2
            return when (opcodeAt(pc + count)) {
                0x21 -> encode(LOAD_SET, count + 1)
                0x22 -> encode(LOAD_TEE, count + 1)
                else -> encode(LOAD, count)
            }
        }
        if (first == 0x20 && second and 255 == 0xfb) return fieldPath(pc)
        if (!second.producer()) return 0
        val third = opcodeAt(pc + 2)
        if (twoSlot && first == 0x20 && third.binary() && opcodeAt(pc + 3).producer() &&
            opcodeAt(pc + 4).binary() && opcodeAt(pc + 5) == 0x21
        ) return encode(TWO_SLOT, 6)

        val length = expressionLength(pc)
        if (length >= MIN_LENGTH) return encode(EXPRESSION, length)
        if (first != 0x20 || !third.binary()) return 0
        val fourth = opcodeAt(pc + 3)
        if (third in 0x46..0x4F && fourth == 0x0D) return encode(COMPARE_BRANCH, 4)
        if (fourth == 0x21 && opcodeAt(pc + 4) == 0x0C) return encode(UPDATE_BRANCH, 5)
        var count = 3
        while (count < 5 && opcodeAt(pc + count).binary()) count++
        return if (opcodeAt(pc + count) == 0x21) encode(PAIR_SET, count + 1) else encode(PAIR, count)
    }

    // Only closed expressions can bypass the value stack. The first two producers
    // have already matched. Runtime exits have opcode zero and terminate lookahead.
    private fun ExecutableBody.expressionLength(start: Int): Int {
        var depth = 2
        for (pc in start + 2 until minOf(size, start + MAX_LENGTH)) {
            val op = this[pc].opcode
            when {
                op.producer() -> if (++depth > MAX_DEPTH) return 0
                op == 0x21 -> return if (depth == 1) pc - start + 1 else 0
                op.binary() && depth >= 2 -> depth--
                else -> return 0
            }
        }
        return 0
    }

    /**
     * Validation guarantees that only references reach intermediate getters and casts.
     * End at a getter and fit the length in the three bits of a fusion entry.
     */
    private fun ExecutableBody.fieldPath(pc: Int): Byte {
        var length = 0
        for (next in pc + 1 until minOf(size, pc + 7)) {
            when (this[next].opcode) {
                0x02_FB -> length = next - pc + 1
                0x03_FB, 0x04_FB -> return encode(FIELD_PATH, next - pc + 1)
                0x16_FB, 0x17_FB -> Unit
                else -> break
            }
        }
        return if (length == 0) 0 else encode(FIELD_PATH, length)
    }

    private fun ExecutableBody.opcodeAt(pc: Int) = if (pc < size) this[pc].opcode else 0
    private fun Int.producer() = this == 0x20 || this == 0x41
    private fun Int.binary() = i32Arity() == 2
    private fun Int.load() = this == 0x28 || this in 0x2C..0x2F
}
