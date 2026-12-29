package io.heapy.kwasm.component

import io.heapy.kwasm.Value

/**
 * One conversion for memory and flat values. Joined variant slots keep their raw
 * low bits until the selected case is known. A null address denotes flat slots.
 */
internal class CanonicalABI(
    val scope: CallScope,
    val options: Options,
) {
    val frame = scope.frame
    val storage = CanonicalMemory(frame, options)
    private val pointer = options.pointer
    private var inputs: List<Value> = emptyList()
    private var cursor = 0
    private val outputs = mutableListOf<Long>()

    fun lift(t: Wire, args: List<Value>, maxFlat: Int): Any? {
        if (t.layout(pointer).flat.size > maxFlat) return load(t, args.first().bits())
        inputs = args
        cursor = 0
        return read(t, null)
    }

    fun load(t: Wire, ptr: Long): Any? {
        storage.check(ptr, t.layout(pointer).alignment, t.layout(pointer).size)
        return read(t, ptr)
    }

    private fun bits(ptr: Long?, width: Int): Long {
        if (ptr != null) return storage.read(ptr, width)
        return inputs.getOrNull(cursor++)?.bits() ?: trap("missing canonical argument")
    }

    private fun read(t: Wire, ptr: Long?): Any? {
        when (t.kind) {
            Kind.UNIT -> return Unit
            Kind.RECORD, Kind.TUPLE -> {
                val parts = t.parts.mapIndexed { i, part -> read(part, ptr?.plus(t.layout(pointer).offsets[i])) }
                return if (t.kind == Kind.TUPLE) parts else ComponentRecord(t.names.indices.associate { t.names[it] to parts[it] })
            }
            Kind.VARIANT, Kind.RESULT, Kind.OPTION -> {
                val end = cursor + t.layout(pointer).flat.size
                val i = bits(ptr, discriminant(t.cases.size)).toInt()
                val type = t.cases.getOrNull(i) ?: trap("invalid variant discriminant $i")
                val payload = read(type, ptr?.plus(t.layout(pointer).offsets[0]))
                if (ptr == null) cursor = end
                return ComponentVariant(t.caseNames[i], payload)
            }
            Kind.STRING, Kind.LIST, Kind.MAP -> {
                val address = pointer.unpack(bits(ptr, pointer.size))
                val raw = pointer.unpack(bits(ptr?.plus(pointer.size), pointer.size))
                if (t.kind == Kind.STRING) return storage.string(address, raw)
                val length = raw.canonicalCount()
                val element = t.element()
                val size = element.layout(pointer).size
                val data = element.kind == Kind.U8
                storage.check(address, element.layout(pointer).alignment, storage.charge(length, size, items = !data))
                if (data) return storage.memory.load(address, length)
                if (t.kind == Kind.MAP) {
                    val result = linkedMapOf<Any?, Any?>()
                    for (i in 0..<length) {
                        val pair = read(element, address + i * size) as List<*>
                        result[pair[0]] = pair[1]
                    }
                    return result
                }
                return List(length) { i -> read(element, address + i * size) }
            }
            else -> Unit
        }
        val value = bits(ptr, t.layout(pointer).size)
        val i = value.toInt()
        return when (t.kind) {
            Kind.BOOL -> i != 0
            Kind.S8 -> i.toByte().toInt()
            Kind.U8 -> i and 255
            Kind.S16 -> i.toShort().toInt()
            Kind.U16 -> i and 65535
            Kind.U32, Kind.S32 -> i
            Kind.U64, Kind.S64 -> value
            Kind.F32 -> Float.fromBits(i).let { if (it.isNaN()) Float.NaN else it }
            Kind.F64 -> Double.fromBits(value).let { if (it.isNaN()) Double.NaN else it }
            Kind.CHAR -> scalar(i)
            Kind.FLAGS -> t.names.filterIndexedTo(mutableSetOf()) { n, _ -> i and (1 shl n) != 0 }
            Kind.ENUM -> t.names.getOrNull(i) ?: trap("invalid enum discriminant $i")
            Kind.OWN, Kind.BORROW -> scope.lift(t, i)
            Kind.FUTURE, Kind.STREAM -> scope.liftChannel(t, i)
        }
    }

    suspend fun lower(t: Wire, value: Any?, maxFlat: Int, out: Long? = null): List<Value> {
        val layout = t.layout(pointer)
        if (layout.flat.size > maxFlat) {
            val ptr = out ?: storage.allocate(layout.alignment, layout.size)
            store(t, value, ptr)
            return if (out != null) emptyList() else listOf(pointer.type.value(ptr))
        }
        outputs.clear()
        write(t, value, null)
        return layout.flat.mapIndexed { i, type -> type.value(outputs[i]) }
    }

    suspend fun store(t: Wire, value: Any?, ptr: Long) {
        storage.check(ptr, t.layout(pointer).alignment, t.layout(pointer).size)
        write(t, value, ptr)
    }

    private fun put(ptr: Long?, width: Int, value: Long) {
        if (ptr == null) outputs.add(if (width <= 4) value.toInt().address() else value)
        else storage.write(ptr, width, value)
    }

    private suspend fun write(t: Wire, v: Any?, ptr: Long?) {
        when (t.kind) {
            Kind.UNIT -> if (v !== Unit) mismatch(t)
            Kind.RECORD -> {
                val fields = (v as? ComponentRecord)?.fields ?: mismatch(t)
                if (fields.size != t.names.size) mismatch(t)
                for ((i, part) in t.parts.withIndex()) {
                    val field = t.names[i]
                    if (field !in fields) trap("missing field '$field'")
                    write(part, fields[field], ptr?.plus(t.layout(pointer).offsets[i]))
                }
            }
            Kind.TUPLE -> {
                if (v !is List<*> || v.size != t.parts.size) mismatch(t)
                for ((i, part) in t.parts.withIndex()) write(part, v[i], ptr?.plus(t.layout(pointer).offsets[i]))
            }
            Kind.VARIANT, Kind.RESULT, Kind.OPTION -> {
                if (v !is ComponentVariant) mismatch(t)
                val i = t.caseNames.indexOf(v.case)
                if (i < 0) trap("unknown variant case '${v.case}'")
                val end = outputs.size + t.layout(pointer).flat.size
                put(ptr, discriminant(t.cases.size), i.toLong())
                write(t.cases[i], v.value, ptr?.plus(t.layout(pointer).offsets[0]))
                if (ptr == null) while (outputs.size < end) outputs.add(0L)
            }
            Kind.STRING, Kind.LIST, Kind.MAP -> {
                val (address, length) = if (t.kind == Kind.STRING) storage.putString(v as? String ?: mismatch(t))
                    else putList(t, v)
                put(ptr, pointer.size, address)
                put(ptr?.plus(pointer.size), pointer.size, length)
            }
            else -> put(ptr, t.layout(pointer).size, lowerScalar(t, v))
        }
    }

    private suspend fun putList(t: Wire, v: Any?): Pair<Long, Long> {
        val element = t.element()
        val data = element.kind == Kind.U8
        val count = when {
            data && v is ByteArray -> v.size
            t.kind == Kind.MAP && v is Map<*, *> -> v.size
            !data && t.kind == Kind.LIST && v is List<*> -> v.size
            else -> mismatch(t)
        }
        val stride = element.layout(pointer).size
        val size = storage.charge(count, stride, items = !data)
        val ptr = storage.allocate(element.layout(pointer).alignment, size)
        when (v) {
            is ByteArray -> storage.memory.store(ptr, v)
            is List<*> -> for (i in v.indices) write(element, v[i], ptr + stride * i)
            is Map<*, *> -> for ((i, pair) in v.entries.withIndex()) {
                write(element, listOf(pair.key, pair.value), ptr + stride * i)
            }
        }
        return ptr to count.toLong()
    }

    private fun lowerScalar(t: Wire, v: Any?): Long = when (t.kind) {
        Kind.OWN, Kind.BORROW -> scope.lower(t, v as? ComponentResource ?: mismatch(t)).address()
        Kind.FUTURE, Kind.STREAM -> scope.lowerChannel(t, v as? ComponentResource ?: mismatch(t)).address()
        else -> scalarBits(t, v)
    }
}

internal fun scalarBits(t: Wire, v: Any?): Long {
    fun int(min: Int, max: Int): Long {
        if (v !is Int || v !in min..max) mismatch(t)
        return v.address()
    }
    return when (t.kind) {
        Kind.BOOL -> if (v as? Boolean ?: mismatch(t)) 1 else 0
        Kind.U8 -> int(0, 255)
        Kind.S8 -> int(-128, 127)
        Kind.U16 -> int(0, 65535)
        Kind.S16 -> int(-32768, 32767)
        Kind.CHAR -> scalar(v as? Int ?: mismatch(t)).address()
        Kind.S32, Kind.U32 -> (v as? Int ?: mismatch(t)).address()
        Kind.S64, Kind.U64 -> v as? Long ?: mismatch(t)
        Kind.F32 -> (v as? Float ?: mismatch(t)).toBits().address()
        Kind.F64 -> (v as? Double ?: mismatch(t)).toBits()
        Kind.ENUM -> t.names.indexOf(v as? String ?: mismatch(t)).takeIf { it >= 0 }?.toLong() ?: mismatch(t)
        Kind.FLAGS -> {
            if (v !is Set<*>) mismatch(t)
            var mask = 0
            for (name in v) {
                val i = t.names.indexOf(name as? String ?: mismatch(t))
                if (i < 0) trap("unknown flag '$name'")
                mask = mask or (1 shl i)
            }
            mask.address()
        }
        else -> error("invalid scalar type")
    }
}

private fun Wire.element(): Wire = if (kind == Kind.MAP) Wire(Kind.TUPLE, parts) else parts.single()
internal fun mismatch(type: Wire): Nothing = trap("invalid host value for ${type.kind}")
