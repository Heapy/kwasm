package io.heapy.kwasm.component

import io.heapy.kwasm.binary.ByteReader

/** Values in section 12 and detached start results use the same type-directed encoding. */
internal fun readLiteral(
    type: Wire,
    bytes: ByteArray,
    limits: ComponentLimits,
    resource: (Wire) -> ComponentResource = { invalid("handle in a component literal") },
): Any {
    valid(bytes.size <= limits.maxTransferBytes) { "component value exceeds byte limit" }
    val r = ByteReader(bytes)
    var left = limits.maxElements
    fun count(): Int = r.readSize("component value length", minOf(r.remaining, left)).also { left -= it }
    fun byte(): Int = r.readByte().toInt() and 255
    fun char(): Int {
        val lead = byte()
        if (lead < 128) return lead
        val n = when (lead) {
            in 0xc2..0xdf -> 1
            in 0xe0..0xef -> 2
            in 0xf0..0xf4 -> 3
            else -> invalid("invalid UTF-8 character")
        }
        var value = lead and (63 shr n)
        repeat(n) {
            val part = byte()
            valid(part in 128..191) { "invalid UTF-8 continuation" }
            value = (value shl 6) or (part and 63)
        }
        valid((n != 2 || value >= 0x800) && (n != 3 || value >= 0x10000) &&
            value <= 0x10ffff && value !in 0xd800..0xdfff) { "invalid Unicode scalar" }
        return value
    }

    fun read(t: Wire): Any = when (t.kind) {
        Kind.UNIT -> Unit
        Kind.BOOL -> when (byte()) { 0 -> false; 1 -> true; else -> invalid("invalid component bool") }
        Kind.S8 -> r.readByte().toInt()
        Kind.U8 -> byte()
        Kind.S16 -> {
            val start = r.pos
            r.readS32().also { valid(r.pos - start <= 3 && it in -32768..32767) { "invalid s16" } }
        }
        Kind.U16 -> {
            val start = r.pos
            r.readSize("u16", 65535).also { valid(r.pos - start <= 3) { "invalid u16" } }
        }
        Kind.S32 -> r.readS32()
        Kind.U32 -> r.readU32().toInt()
        Kind.S64 -> r.readS64()
        Kind.U64 -> r.readU64().toLong()
        Kind.F32 -> r.readF32().also { valid(it.toBits() == it.toRawBits()) { "noncanonical f32 NaN" } }
        Kind.F64 -> r.readF64().also { valid(it.toBits() == it.toRawBits()) { "noncanonical f64 NaN" } }
        Kind.CHAR -> char()
        Kind.STRING -> r.readName(limits.maxTransferBytes)
        Kind.ENUM -> t.names[r.readSize("enum", t.names.lastIndex)]
        Kind.FLAGS -> {
            var mask = 0
            repeat((t.names.size + 7) / 8) { mask = mask or (byte() shl (it * 8)) }
            valid(t.names.size == 32 || mask ushr t.names.size == 0) { "invalid flag bits" }
            t.names.filterIndexedTo(mutableSetOf()) { i, _ -> mask and (1 shl i) != 0 }
        }
        Kind.RECORD -> ComponentRecord(t.parts.indices.associate { t.names[it] to read(t.parts[it]) })
        Kind.TUPLE -> t.parts.map(::read)
        Kind.VARIANT, Kind.OPTION, Kind.RESULT -> {
            val i = if (t.kind == Kind.VARIANT) r.readSize("variant", t.parts.lastIndex) else byte()
            valid(i in t.cases.indices) { "invalid component case" }
            ComponentVariant(t.caseNames[i], read(t.cases[i]))
        }
        Kind.LIST -> {
            val child = t.parts.single()
            if (child.kind == Kind.U8) r.readBytes(r.readSize("bytes", limits.maxTransferBytes))
            else List(count()) { read(child) }
        }
        Kind.MAP -> {
            val map = linkedMapOf<Any, Any>()
            repeat(count()) {
                val key = read(t.parts[0])
                valid(map.put(key, read(t.parts[1])) == null) { "duplicate component map key" }
            }
            map
        }
        Kind.OWN, Kind.FUTURE, Kind.STREAM -> {
            valid(byte() == 0) { "invalid component handle marker" }
            resource(t)
        }
        Kind.BORROW -> invalid("borrow in a component value")
    }
    return read(type).also { valid(r.isEof()) { "trailing bytes in component value" } }
}

/** Capture by value. Mutable host lists and byte arrays never become part of a reusable plan. */
internal class ValueWriter(
    private val limits: ComponentLimits,
    private val resource: (Wire, ComponentResource) -> Unit = { _, _ ->
        linkError("reusable host values must not own handles")
    },
) {
    private var bytes = ByteArray(minOf(128, limits.maxTransferBytes))
    private var size = 0
    private var left = limits.maxElements

    fun encode(type: Wire, value: Any?): ByteArray {
        write(type, value)
        return bytes.copyOf(size)
    }

    private fun reserve(n: Int) {
        if (n > limits.maxTransferBytes - size) trap("component value exceeds byte limit")
        if (size + n > bytes.size) bytes = bytes.copyOf(minOf(limits.maxTransferBytes, maxOf(bytes.size * 2, size + n)))
    }

    private fun byte(v: Int) {
        reserve(1)
        bytes[size++] = v.toByte()
    }

    private fun data(value: ByteArray) {
        leb(value.size.toLong())
        reserve(value.size)
        value.copyInto(bytes, size)
        size += value.size
    }

    private fun leb(value: Long, signed: Boolean = false) {
        var rest = value
        while (true) {
            val next = rest.toInt() and 127
            rest = if (signed) rest shr 7 else rest ushr 7
            val end = if (signed && next >= 64) -1L else 0L
            if (rest == end) {
                byte(next)
                return
            }
            byte(next or 128)
        }
    }

    private fun count(n: Int) {
        if (n !in 0..left) trap("component value exceeds element limit")
        left -= n
        leb(n.toLong())
    }

    private fun write(t: Wire, v: Any?) {
        when (t.kind) {
            Kind.UNIT -> if (v !== Unit) mismatch(t)
            Kind.RECORD -> {
                val fields = (v as? ComponentRecord)?.fields ?: mismatch(t)
                if (fields.size != t.names.size) mismatch(t)
                for ((i, name) in t.names.withIndex()) write(t.parts[i], fields[name])
            }
            Kind.TUPLE -> {
                if (v !is List<*> || v.size != t.parts.size) mismatch(t)
                for ((i, part) in t.parts.withIndex()) write(part, v[i])
            }
            Kind.VARIANT, Kind.RESULT, Kind.OPTION -> {
                if (v !is ComponentVariant) mismatch(t)
                val i = t.caseNames.indexOf(v.case)
                if (i < 0) mismatch(t)
                leb(i.toLong())
                write(t.cases[i], v.value)
            }
            Kind.STRING -> {
                if (v !is String || v.length > limits.maxTransferBytes) mismatch(t)
                v.requireScalars()
                data(v.encodeToByteArray())
            }
            Kind.LIST -> {
                val element = t.parts.single()
                if (element.kind == Kind.U8) data(v as? ByteArray ?: mismatch(t))
                else {
                    if (v !is List<*>) mismatch(t)
                    count(v.size)
                    for (item in v) write(element, item)
                }
            }
            Kind.MAP -> {
                if (v !is Map<*, *>) mismatch(t)
                count(v.size)
                for ((k, item) in v) {
                    write(t.parts[0], k)
                    write(t.parts[1], item)
                }
            }
            Kind.OWN, Kind.STREAM, Kind.FUTURE -> {
                if (v !is ComponentResource || t.kind == Kind.STREAM && v !is ComponentStream ||
                    t.kind == Kind.FUTURE && v !is ComponentFuture) mismatch(t)
                resource(t, v)
                byte(0)
            }
            Kind.BORROW -> mismatch(t)
            else -> {
                val raw = scalarBits(t, v)
                when (t.kind) {
                    Kind.S8, Kind.U8, Kind.BOOL -> byte(raw.toInt())
                    Kind.S16, Kind.S32 -> leb(raw.toInt().toLong(), signed = true)
                    Kind.S64 -> leb(raw, signed = true)
                    Kind.F32, Kind.F64 -> repeat(if (t.kind == Kind.F32) 4 else 8) { byte((raw ushr (8 * it)).toInt()) }
                    Kind.FLAGS -> repeat((t.names.size + 7) / 8) { byte((raw ushr (8 * it)).toInt()) }
                    Kind.CHAR -> {
                        val code = raw.toInt()
                        val text = if (code < 65536) code.toChar().toString() else {
                            val pair = code - 65536
                            (0xd800 + (pair shr 10)).toChar().toString() + (0xdc00 + (pair and 1023)).toChar()
                        }
                        for (b in text.encodeToByteArray()) byte(b.toInt())
                    }
                    else -> leb(raw)
                }
            }
        }
    }
}
