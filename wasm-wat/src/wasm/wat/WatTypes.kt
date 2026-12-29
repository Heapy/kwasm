package io.heapy.kwasm.wat

import io.heapy.kwasm.wat.Sexpr.Node

/** The value type prefix and, for the explicit reference forms, the signed heap type. */
internal data class WatType(val code: Int, val heap: Long? = null, val exact: Boolean = false)

internal val functionReference = WatType(0x70)

private val valueTypes = mapOf(
    "i32" to WatType(0x7f), "i64" to WatType(0x7e),
    "f32" to WatType(0x7d), "f64" to WatType(0x7c), "v128" to WatType(0x7b),
    "funcref" to functionReference, "externref" to WatType(0x6f),
    "anyref" to WatType(0x6e), "eqref" to WatType(0x6d), "i31ref" to WatType(0x6c),
    "structref" to WatType(0x6b), "arrayref" to WatType(0x6a), "exnref" to WatType(0x69),
    "contref" to WatType(0x68), "nullcontref" to WatType(0x75),
    "nullref" to WatType(0x71), "nullexternref" to WatType(0x72),
    "nullfuncref" to WatType(0x73), "nullexnref" to WatType(0x74),
)

internal fun ModuleWriter.heapType(item: Sexpr): Long {
    if (item is Node && item.head == "exact") return typeIndices.resolve(item.argument()).toUInt().toLong()
    val type = when (val name = item.symbol) {
        "none" -> "nullref"
        "nofunc" -> "nullfuncref"
        "noextern" -> "nullexternref"
        "noexn" -> "nullexnref"
        "nocont" -> "nullcontref"
        else -> "${name}ref"
    }
    val abstract = valueTypes[type]
    if (abstract != null) return abstract.code - 128L
    return typeIndices.resolve(item).toUInt().toLong()
}

internal fun ModuleWriter.valType(item: Sexpr?): WatType {
    if (item is Node && item.head == "ref") {
        val nullable = item.items.getOrNull(1).symbol == "null"
        if (item.items.size != (if (nullable) 3 else 2)) throw WatException("invalid reference type")
        val heap = heapType(item.items.last())
        if (nullable && heap < 0) return WatType(heap.toInt() + 128)
        return WatType(if (nullable) 0x63 else 0x64, heap, exact = item.items.last().head == "exact")
    }
    return valueTypes[item.symbol] ?: throw WatException("expected value type at ${item?.pos}")
}

internal fun ModuleWriter.referenceType(item: Sexpr?): WatType = valType(item).also {
    if (it.code in 0x7b..0x7f) throw WatException("expected reference type at ${item?.pos}")
}

// Abstract nullable references use the one-byte abbreviation for their heap type.
internal val WatType.nullable: Boolean get() = code != 0x64
internal val WatType.heapCode: Long get() = heap ?: (code - 128L)

internal fun BinaryWriter.writeHeapType(type: WatType) {
    if (type.exact) writeByte(0x62).writeU32Int(type.heapCode.toInt())
    else writeS64(type.heapCode)
}

internal fun BinaryWriter.writeValType(type: WatType) {
    writeByte(type.code)
    if (type.heap != null) writeHeapType(type)
}

/** Structure fields may be grouped, named, mutable, or packed. An array has one storage type. */
internal fun ModuleWriter.writeAggregateType(out: BinaryWriter, type: Node, typeIndex: Int) {
    fun field(item: Sexpr) {
        val mutable = item is Node && item.head == "mut"
        val storage = if (mutable) {
            val parts = item.items
            if (parts.size != 2) throw WatException("expected one mutable storage type at ${item.pos}")
            parts[1]
        } else item
        when (storage.symbol) {
            "i8" -> out.writeByte(0x78)
            "i16" -> out.writeByte(0x77)
            else -> out.writeValType(valType(storage))
        }
        out.writeByte(if (mutable) 1 else 0)
    }
    if (type.head == "array") {
        if (type.items.size != 2) throw WatException("expected one array field at ${type.pos}")
        out.writeByte(0x5e)
        field(type.items[1])
        return
    }
    val fields = mutableListOf<Sexpr>()
    val names = IndexSpace("field")
    structFields[typeIndex] = names
    for (group in type.items.drop(1)) {
        if (group !is Node || group.head != "field") throw WatException("expected field at ${group.pos}")
        val name = group.items.getOrNull(1).identifier
        if (name == null) {
            for (item in group.items.drop(1)) {
                names.define(null)
                fields += item
            }
        } else {
            if (group.items.size != 3) throw WatException("invalid field $name")
            names.define(name)
            fields += group.items[2]
        }
    }
    out.writeByte(0x5f).writeU32Int(fields.size)
    for (item in fields) field(item)
}
