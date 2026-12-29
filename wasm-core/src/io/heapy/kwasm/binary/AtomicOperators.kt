package io.heapy.kwasm.binary

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.AtomicKind.*

internal enum class AtomicKind {
    NOTIFY, WAIT, FENCE, PAUSE, LOAD, STORE, ADD, SUB, AND, OR, XOR, EXCHANGE, COMPARE_EXCHANGE,
}

/** The cooperative scheduler executes both orderings in a single total order. */
@io.heapy.kwasm.ExperimentalKwasmApi
public enum class AtomicOrder { SequentiallyConsistent, AcquireRelease }

/** Atomic memargs use an exact natural alignment. The memory determines the address type. */
@InternalKwasmApi
public class AtomicOperator internal constructor(
    public val subOpcode: Int,
    public val mnemonic: String,
    internal val kind: AtomicKind,
    internal val valueType: ValType,
    internal val bytes: Int,
) {
    public val hasMemory: Boolean get() = kind != FENCE && kind != PAUSE
    public val acceptsOrder: Boolean get() = kind != NOTIFY && kind != WAIT && kind != PAUSE
    public val acquireReleaseByte: Int get() = if (kind == LOAD || kind == STORE || kind == FENCE) 1 else 0x11
    public val alignment: Int = if (bytes == 0) 0 else bytes.countTrailingZeroBits()
    override fun toString(): String = mnemonic

    public companion object {
        public fun fromCode(subOpcode: Int): AtomicOperator? = table.getOrNull(subOpcode)
        public val entries: List<AtomicOperator> by lazy { table.filterNotNull().frozen() }
    }
}

private val table = arrayOfNulls<AtomicOperator>(0x4f).apply {
    fun op(code: Int, name: String, kind: AtomicKind, bytes: Int, wide: Boolean = false) {
        this[code] = AtomicOperator(code, name, kind, if (wide) ValType.I64 else ValType.I32, bytes)
    }
    op(0x00, "memory.atomic.notify", NOTIFY, 4)
    op(0x01, "memory.atomic.wait32", WAIT, 4)
    op(0x02, "memory.atomic.wait64", WAIT, 8, wide = true)
    op(0x03, "atomic.fence", FENCE, 0)
    op(0x04, "pause", PAUSE, 0)
    // Each operation family has the same seven (operand type, storage width) pairs.
    fun family(start: Int, kind: AtomicKind, mnemonic: String) {
        for ((i, bytes) in intArrayOf(4, 8, 1, 2, 1, 2, 4).withIndex()) {
            val wide = i == 1 || i >= 4
            val prefix = if (wide) "i64.atomic." else "i32.atomic."
            val width = if (i < 2) "" else (bytes * 8).toString()
            val suffix = if (i < 2 || kind == STORE) "" else "_u"
            val name = if (kind == LOAD || kind == STORE) mnemonic + width else "rmw$width.$mnemonic"
            op(start + i, prefix + name + suffix, kind, bytes, wide)
        }
    }
    family(0x10, LOAD, "load")
    family(0x17, STORE, "store")
    family(0x1e, ADD, "add")
    family(0x25, SUB, "sub")
    family(0x2c, AND, "and")
    family(0x33, OR, "or")
    family(0x3a, XOR, "xor")
    family(0x41, EXCHANGE, "xchg")
    family(0x48, COMPARE_EXCHANGE, "cmpxchg")
}
