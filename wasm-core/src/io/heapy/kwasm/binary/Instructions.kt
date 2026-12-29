package io.heapy.kwasm.binary

/** Immutable source instructions. Structured instructions retain their nested bodies. */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public sealed class Instr {
    public abstract val opcode: Int

    // --- Numeric constants ---
    public data class I32Const(public val value: Int) : Instr() { override val opcode: Int = 0x41 }
    public data class I64Const(public val value: Long) : Instr() { override val opcode: Int = 0x42 }
    public data class F32Const(public val value: Float) : Instr() { override val opcode: Int = 0x43 }
    public data class F64Const(public val value: Double) : Instr() { override val opcode: Int = 0x44 }

    public sealed class Reference : Instr()
    public data class RefNull(public val heap: HeapType) : Reference() { override val opcode: Int = 0xD0 }
    public object RefIsNull : Reference() { override val opcode: Int = 0xD1 }
    public data class RefFunc(public val funcIndex: Int) : Reference() { override val opcode: Int = 0xD2 }
    public object RefEq : Reference() { override val opcode: Int = 0xD3 }
    public object RefAsNonNull : Reference() { override val opcode: Int = 0xD4 }
    public data class BrOnNull(public val depth: Int) : Reference() { override val opcode: Int = 0xD5 }
    public data class BrOnNonNull(public val depth: Int) : Reference() { override val opcode: Int = 0xD6 }

    public sealed class RefCheck : Reference() {
        public abstract val targetType: RefType
    }
    public data class RefTest(override val targetType: RefType) : RefCheck() {
        override val opcode: Int get() = if (targetType.nullable) 0x15_FB else 0x14_FB
    }
    public data class RefCast(
        override val targetType: RefType,
        public val descriptor: Boolean = false,
    ) : RefCheck() {
        override val opcode: Int get() = when {
            descriptor -> if (targetType.nullable) 0x24_FB else 0x23_FB
            else -> if (targetType.nullable) 0x17_FB else 0x16_FB
        }
    }
    public data class RefGetDesc(public val typeIndex: Int) : Reference() {
        override val opcode: Int = 0x22_FB
    }
    public data class BrOnCast(
        public val depth: Int,
        public val sourceType: RefType,
        public val targetType: RefType,
        public val onFailure: Boolean = false,
        public val descriptor: Boolean = false,
    ) : Reference() {
        override val opcode: Int get() = when {
            descriptor -> if (onFailure) 0x26_FB else 0x25_FB
            else -> if (onFailure) 0x19_FB else 0x18_FB
        }
    }

    // --- Parametric ---
    public data class Drop(public val n: Int = 1) : Instr() { override val opcode: Int = 0x1A }
    public object Select : Instr() { override val opcode: Int = 0x1B }
    public data class SelectT(public val types: List<ValType>) : Instr() { override val opcode: Int = 0x1C }

    public sealed class Control : Instr()
    public object Unreachable : Control() { override val opcode: Int = 0x00 }
    public object Nop : Control() { override val opcode: Int = 0x01 }
    public object Return : Control() { override val opcode: Int = 0x0F }
    public data class Block(
        public val blockType: BlockType,
        public val body: List<Instr>,
    ) : Control() { override val opcode: Int = 0x02 }

    public data class Loop(
        public val blockType: BlockType,
        public val body: List<Instr>,
    ) : Control() { override val opcode: Int = 0x03 }

    public data class If(
        public val blockType: BlockType,
        public val thenBody: List<Instr>,
        public val elseBody: List<Instr>,
    ) : Control() { override val opcode: Int = 0x04 }

    public object Else : Control() { override val opcode: Int = 0x05 }
    public object End : Control() { override val opcode: Int = 0x0B }

    public data class Br(public val depth: Int) : Control() { override val opcode: Int = 0x0C }
    public data class BrIf(public val depth: Int) : Control() { override val opcode: Int = 0x0D }
    public class BrTable(
        targets: IntArray,
        public val defaultTarget: Int,
    ) : Control() {
        private val targetValues: IntArray = targets.copyOf()
        public val targets: IntArray get() = targetValues.copyOf()
        internal val rawTargets: IntArray get() = targetValues
        override val opcode: Int = 0x0E

        override fun equals(other: Any?): Boolean =
            other is BrTable &&
                defaultTarget == other.defaultTarget &&
                targetValues.contentEquals(other.targetValues)

        override fun hashCode(): Int =
            31 * targetValues.contentHashCode() + defaultTarget
    }

    public sealed class CallSite : Instr() {
        public abstract val tail: Boolean
    }

    public data class Call(public val funcIndex: Int, override val tail: Boolean = false) : CallSite() {
        override val opcode: Int get() = if (tail) 0x12 else 0x10
    }

    public data class CallIndirect(
        public val typeIndex: Int,
        public val tableIndex: Int,
        override val tail: Boolean = false,
    ) : CallSite() {
        override val opcode: Int get() = if (tail) 0x13 else 0x11
    }

    public data class CallRef(public val typeIndex: Int, override val tail: Boolean = false) : CallSite() {
        override val opcode: Int get() = if (tail) 0x15 else 0x14
    }

    public sealed class StackSwitching : Instr()
    public data class ContNew(public val typeIndex: Int) : StackSwitching() { override val opcode: Int = 0xE0 }
    public data class ContBind(public val from: Int, public val to: Int) : StackSwitching() { override val opcode: Int = 0xE1 }
    public data class Suspend(public val tagIndex: Int) : StackSwitching() { override val opcode: Int = 0xE2 }
    /** A null depth denotes a symmetric switch handler. */
    public data class On(public val tagIndex: Int, public val depth: Int?)
    public data class Resume(
        public val typeIndex: Int,
        public val handlers: List<On>,
        public val throwTag: Int? = null,
        public val throwRef: Boolean = false,
    ) : StackSwitching() {
        init { require(throwTag == null || !throwRef) }
        override val opcode: Int get() = when {
            throwTag != null -> 0xE4
            throwRef -> 0xE5
            else -> 0xE3
        }
    }
    public data class Switch(public val typeIndex: Int, public val tagIndex: Int) : StackSwitching() {
        override val opcode: Int = 0xE6
    }

    // --- Standardized exception handling ---
    public data class Throw(public val tagIndex: Int) : Instr() { override val opcode: Int = 0x08 }
    public object ThrowRef : Instr() { override val opcode: Int = 0x0A }
    public sealed class ExceptionBlock : Instr() {
        public abstract val blockType: BlockType
        public abstract val body: List<Instr>
    }

    public data class TryTable(
        override val blockType: BlockType,
        public val catches: List<CatchClause>,
        override val body: List<Instr>,
    ) : ExceptionBlock() { override val opcode: Int = 0x1F }

    // --- Legacy exception handling still emitted by Kotlin/Wasm toolchains ---
    public data class LegacyTry(
        override val blockType: BlockType,
        override val body: List<Instr>,
        public val catches: List<LegacyCatch>,
        public val catchAll: List<Instr>?,
        public val delegateDepth: Int?,
    ) : ExceptionBlock() { override val opcode: Int = 0x06 }
    public data class Rethrow(public val depth: Int) : Instr() { override val opcode: Int = 0x09 }

    // --- Memory ---
    public data class Load(
        override val opcode: Int,
        public val align: Int,
        public val offset: ULong,
        public val memoryIndex: Int = 0,
    ) : Instr() {
        public constructor(opcode: Int, align: Int, offset: UInt, memoryIndex: Int = 0) :
            this(opcode, align, offset.toULong(), memoryIndex)
    }

    public data class Store(
        override val opcode: Int,
        public val align: Int,
        public val offset: ULong,
        public val memoryIndex: Int = 0,
    ) : Instr() {
        public constructor(opcode: Int, align: Int, offset: UInt, memoryIndex: Int = 0) :
            this(opcode, align, offset.toULong(), memoryIndex)
    }
    /** A memarg with an array type. It consumes a reference before the byte address. */
    public class ArrayAccess internal constructor(
        override val opcode: Int,
        public val typeIndex: Int,
        public val align: Int,
        public val offset: UInt,
        public val lane: Int = -1,
    ) : Instr() {
        internal val vector = if (opcode and 255 == 0xfd) SimdOperator.fromCode(opcode ushr 8) else null
        internal val scalar = scalarAccess(opcode)
        internal val bytes: Int get() = vector?.memoryBytes ?: checkNotNull(scalar).width
        internal val store: Boolean get() = if (vector != null) vector.result == null else opcode in 0x36..0x3e
    }

    public data class MemorySize(public val memoryIndex: Int = 0) : Instr() {
        override val opcode: Int get() = 0x3F
    }
    public data class MemoryGrow(public val memoryIndex: Int = 0) : Instr() {
        override val opcode: Int get() = 0x40
    }

    /** Single-index variable and table accesses. */
    public sealed class Indexed : Instr() {
        public abstract val index: Int
    }
    public data class LocalGet(override val index: Int) : Indexed() {
        override val opcode: Int get() = 0x20
    }
    public data class LocalSet(override val index: Int) : Indexed() {
        override val opcode: Int get() = 0x21
    }
    public data class LocalTee(override val index: Int) : Indexed() {
        override val opcode: Int get() = 0x22
    }
    public data class GlobalGet(override val index: Int) : Indexed() {
        override val opcode: Int get() = 0x23
    }
    public data class GlobalSet(override val index: Int) : Indexed() {
        override val opcode: Int get() = 0x24
    }
    public data class TableGet(override val index: Int) : Indexed() {
        override val opcode: Int get() = 0x25
    }
    public data class TableSet(override val index: Int) : Indexed() {
        override val opcode: Int get() = 0x26
    }

    /** FC-prefixed memory, data, table and element operations. */
    public sealed class Bulk : Instr()
    public data class MemoryInit(public val dataSegment: Int, public val memoryIndex: Int) : Bulk() {
        override val opcode: Int get() = 0x08_FC
    }
    public data class DataDrop(public val dataSegment: Int) : Bulk() {
        override val opcode: Int get() = 0x09_FC
    }
    public data class MemoryCopy(public val dstIndex: Int, public val srcIndex: Int) : Bulk() {
        override val opcode: Int get() = 0x0A_FC
    }
    public data class MemoryFill(public val memoryIndex: Int) : Bulk() {
        override val opcode: Int get() = 0x0B_FC
    }
    public data class TableInit(public val elementIndex: Int, public val tableIndex: Int) : Bulk() {
        override val opcode: Int get() = 0x0C_FC
    }
    public data class ElementDrop(public val elementIndex: Int) : Bulk() {
        override val opcode: Int get() = 0x0D_FC
    }
    public data class TableCopy(public val dstIndex: Int, public val srcIndex: Int) : Bulk() {
        override val opcode: Int get() = 0x0E_FC
    }
    public data class TableGrow(public val tableIndex: Int) : Bulk() {
        override val opcode: Int get() = 0x0F_FC
    }
    public data class TableSize(public val tableIndex: Int) : Bulk() {
        override val opcode: Int get() = 0x10_FC
    }
    public data class TableFill(public val tableIndex: Int) : Bulk() {
        override val opcode: Int get() = 0x11_FC
    }

    /** Optional two-result operations. Both results are i64, low word first. */
    public class WideArithmetic private constructor(
        public val subOpcode: Int,
        public val mnemonic: String,
        public val arity: Int,
    ) : Instr() {
        override val opcode: Int = subOpcode shl 8 or 0xFC
        override fun toString(): String = mnemonic

        public companion object {
            public val entries: List<WideArithmetic> = listOf(
                WideArithmetic(19, "i64.add128", 4),
                WideArithmetic(20, "i64.sub128", 4),
                WideArithmetic(21, "i64.mul_wide_s", 2),
                WideArithmetic(22, "i64.mul_wide_u", 2),
            ).frozen()

            internal fun fromCode(sub: Int): WideArithmetic? = entries.getOrNull(sub - 19)
        }
    }

    /** Scalar operations, including FC-prefixed saturating conversions and rounding variants. */
    public class Numeric internal constructor(
        override val opcode: Int,
        public val input: ValType,
        public val arity: Int,
        public val result: ValType,
        public val mayTrap: Boolean,
    ) : Instr() {
        override fun toString(): String = "Numeric(0x${opcode.toString(16)})"

        public companion object {
            public operator fun invoke(opcode: Int): Numeric =
                requireNotNull(numericOperator(opcode)) { "unknown numeric opcode 0x${opcode.toString(16)}" }
        }
    }

    /** FB-prefixed heap operations. Reference tests and cast branches have their own effects. */
    public sealed class Gc : Instr()
    public enum class PackedExtension(internal val code: Int) { None(0), Signed(1), Unsigned(2) }

    /** Allocations allowed in both constant expressions and function bodies. */
    public sealed class GcInitializer : Gc() {
        public abstract val typeIndex: Int
    }
    public data class StructNew(
        override val typeIndex: Int,
        public val defaults: Boolean = false,
        public val descriptor: Boolean = false,
    ) : GcInitializer() {
        override val opcode: Int get() = when {
            descriptor -> if (defaults) 0x21_FB else 0x20_FB
            else -> if (defaults) 0x01_FB else 0x00_FB
        }
    }
    public data class StructGet(
        public val typeIndex: Int,
        public val fieldIndex: Int,
        public val extension: PackedExtension = PackedExtension.None,
    ) : Gc() {
        override val opcode: Int get() = 0x02_FB + (extension.code shl 8)
    }
    public data class StructSet(public val typeIndex: Int, public val fieldIndex: Int) : Gc() {
        override val opcode: Int get() = 0x05_FB
    }
    public data class ArrayNew(override val typeIndex: Int, public val defaults: Boolean = false) : GcInitializer() {
        override val opcode: Int get() = if (defaults) 0x07_FB else 0x06_FB
    }
    public data class ArrayNewFixed(override val typeIndex: Int, public val count: UInt) : GcInitializer() {
        override val opcode: Int get() = 0x08_FB
    }
    public data class ArrayNewData(public val typeIndex: Int, public val dataSegment: Int) : Gc() {
        override val opcode: Int get() = 0x09_FB
    }
    public data class ArrayNewElem(public val typeIndex: Int, public val elementSegment: Int) : Gc() {
        override val opcode: Int get() = 0x0A_FB
    }
    public data class ArrayGet(
        public val typeIndex: Int,
        public val extension: PackedExtension = PackedExtension.None,
    ) : Gc() {
        override val opcode: Int get() = 0x0B_FB + (extension.code shl 8)
    }
    public data class ArraySet(public val typeIndex: Int) : Gc() {
        override val opcode: Int get() = 0x0E_FB
    }
    public object ArrayLen : Gc() { override val opcode: Int = 0x0F_FB }
    public data class ArrayFill(public val typeIndex: Int) : Gc() {
        override val opcode: Int get() = 0x10_FB
    }
    public data class ArrayCopy(public val destinationType: Int, public val sourceType: Int) : Gc() {
        override val opcode: Int get() = 0x11_FB
    }
    public data class ArrayInitData(public val typeIndex: Int, public val dataSegment: Int) : Gc() {
        override val opcode: Int get() = 0x12_FB
    }
    public data class ArrayInitElem(public val typeIndex: Int, public val elementSegment: Int) : Gc() {
        override val opcode: Int get() = 0x13_FB
    }
    public object AnyConvertExtern : Gc() { override val opcode: Int = 0x1A_FB }
    public object ExternConvertAny : Gc() { override val opcode: Int = 0x1B_FB }
    public object RefI31 : Gc() { override val opcode: Int = 0x1C_FB }
    public object I31GetS : Gc() { override val opcode: Int = 0x1D_FB }
    public object I31GetU : Gc() { override val opcode: Int = 0x1E_FB }

    /** Full subopcode, including the ninth bit used by Relaxed SIMD. */
    public sealed class Simd(public val operation: SimdOperator) : Instr() {
        final override val opcode: Int get() = (operation.subOpcode shl 8) or 0xFD

        public class Plain internal constructor(op: SimdOperator) : Simd(op) {
            override fun toString(): String = operation.mnemonic
        }

        public data class Constant(public val low: Long, public val high: Long) :
            Simd(checkNotNull(SimdOperator.fromCode(0x0c)))

        public data class Shuffle(public val low: Long, public val high: Long) :
            Simd(checkNotNull(SimdOperator.fromCode(0x0d)))

        public class Lane internal constructor(op: SimdOperator, public val lane: Int) : Simd(op)

        public class Memory internal constructor(
            op: SimdOperator,
            public val memoryIndex: Int,
            public val align: Int,
            public val offset: ULong,
            public val lane: Int = -1,
        ) : Simd(op)
    }

    public data class Atomic(
        public val operation: AtomicOperator,
        public val memoryIndex: Int = 0,
        public val align: Int = operation.alignment,
        public val offset: ULong = 0uL,
        public val explicitOrder: AtomicOrder? = null,
        public val arrayType: Int? = null,
    ) : Instr() {
        public val order: AtomicOrder get() = explicitOrder ?: AtomicOrder.SequentiallyConsistent
        override val opcode: Int get() = (operation.subOpcode shl 8) or 0xFE
    }
}

@io.heapy.kwasm.ExperimentalKwasmApi
public sealed class CatchClause {
    public abstract val depth: Int
    public abstract val withReference: Boolean

    public data class Tagged(
        public val tagIndex: Int,
        override val depth: Int,
        override val withReference: Boolean,
    ) : CatchClause()

    public data class All(
        override val depth: Int,
        override val withReference: Boolean,
    ) : CatchClause()
}

@io.heapy.kwasm.ExperimentalKwasmApi
public data class LegacyCatch(
    public val tagIndex: Int,
    public val body: List<Instr>,
)

/**
 * Block type for block/loop/if. Either empty (0x40), a single value type,
 * or a type index (for multi-value results).
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public sealed class BlockType {
    public object Empty : BlockType()
    public data class Single(public val type: ValType) : BlockType()
    public data class TypeIndex(public val index: Int) : BlockType()
}
