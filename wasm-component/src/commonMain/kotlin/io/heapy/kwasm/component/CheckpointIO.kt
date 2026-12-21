package io.heapy.kwasm.component

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException

internal fun invalidState(reason: String): Nothing = throw SnapshotStateException(reason)
internal fun malformedState(reason: String): Nothing = throw SnapshotFormatException(reason)

@InternalKwasmApi
public class CheckpointWriter(maximum: Long) {
    private val bound = minOf(Int.MAX_VALUE.toLong(), maximum)
    private var data = ByteArray(128)
    private var position = 0

    private fun reserve(length: Int) {
        if (length > bound - position) invalidState("component snapshot exceeds byte limit")
        val end = position + length
        if (end > data.size) data = data.copyOf(minOf(bound, maxOf(end.toLong(), 2L * data.size)).toInt())
    }

    public fun int(value: Int) {
        reserve(4)
        repeat(4) { data[position++] = (value ushr (8 * it)).toByte() }
    }

    public fun long(value: Long) {
        int(value.toInt())
        int((value ushr 32).toInt())
    }

    public fun flag(value: Boolean): Unit = int(if (value) 1 else 0)

    public fun blob(bytes: ByteArray, maximum: Int = Int.MAX_VALUE) {
        if (bytes.size > maximum) invalidState("component snapshot payload exceeds $maximum bytes")
        int(bytes.size)
        reserve(bytes.size)
        bytes.copyInto(data, position)
        position += bytes.size
    }

    public fun text(value: String, maximum: Int = Int.MAX_VALUE): Unit = blob(value.encodeToByteArray(), maximum)
    public fun bytes(): ByteArray = data.copyOf(position)
}

@InternalKwasmApi
public class CheckpointReader(private val data: ByteArray) {
    private var position = 0
    private val remaining get() = data.size - position

    public fun int(): Int {
        if (remaining < 4) malformedState("truncated component snapshot")
        var value = 0
        repeat(4) { value = value or ((data[position++].toInt() and 255) shl (8 * it)) }
        return value
    }

    public fun long(): Long = (int().toLong() and 0xffffffffL) or (int().toLong() shl 32)

    public fun flag(): Boolean = index(2) != 0

    public fun index(size: Int): Int = int().also {
        if (it !in 0 until size) malformedState("invalid component snapshot index $it for size $size")
    }

    public fun count(maximum: Int, minimumWidth: Int = 4): Int = int().also {
        if (it !in 0..maximum || it > remaining / minimumWidth) malformedState("invalid component snapshot count $it")
    }

    public fun blob(maximum: Int = Int.MAX_VALUE): ByteArray {
        val n = count(maximum, 1)
        return data.copyOfRange(position, position + n).also { position += n }
    }

    public fun text(maximum: Int = Int.MAX_VALUE): String =
        blob(maximum).decodeToString(throwOnInvalidSequence = true)

    public fun expect(value: Int) {
        if (int() != value) malformedState("unexpected component snapshot field")
    }

    public fun expect(value: ByteArray, label: String) {
        if (!blob(value.size).contentEquals(value)) invalidState("different $label")
    }

    public fun end() {
        if (remaining != 0) malformedState("unexpected bytes after component snapshot")
    }
}
