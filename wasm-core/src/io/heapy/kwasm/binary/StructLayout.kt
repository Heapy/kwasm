package io.heapy.kwasm.binary

/** Width in the portable heap model. A reference is charged as one 64-bit slot. */
internal enum class SlotKind(val width: Int) {
    I8(1), I16(2), I32(4), I64(8), F32(4), F64(8), V128(16), REF(8),
}

internal fun StorageType.slotKind(): SlotKind = when (this) {
    StorageType.I8 -> SlotKind.I8
    StorageType.I16 -> SlotKind.I16
    is StorageType.Value -> when (type) {
        ValType.I32 -> SlotKind.I32
        ValType.I64 -> SlotKind.I64
        ValType.F32 -> SlotKind.F32
        ValType.F64 -> SlotKind.F64
        ValType.V128 -> SlotKind.V128
        is RefType -> SlotKind.REF
    }
}

/** One shared layout per declared type. Each index addresses either scalar bits or a reference. */
internal class StructLayout(type: StructType) {
    val kinds = Array(type.fields.size) { type.fields[it].storage.slotKind() }
    val offsets = IntArray(kinds.size)
    val referenceIndices: IntArray
    val words: Int
    val referenceCount: Int
    val hasDescriptor = type.descriptor != null

    init {
        var nextWord = 0
        var nextRef = 0
        referenceIndices = IntArray(kinds.count { it == SlotKind.REF })
        for (i in kinds.indices) {
            if (kinds[i] == SlotKind.REF) {
                referenceIndices[nextRef] = i
                offsets[i] = nextRef++
            } else {
                offsets[i] = nextWord
                nextWord += if (kinds[i] == SlotKind.V128) 2 else 1
            }
        }
        words = nextWord
        referenceCount = nextRef + if (hasDescriptor) 1 else 0
    }
}
