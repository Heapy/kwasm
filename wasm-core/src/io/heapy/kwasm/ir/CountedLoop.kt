package io.heapy.kwasm.ir

import io.heapy.kwasm.InternalKwasmApi
import kotlin.math.abs

/**
 * Number of iterations of a post-tested i32 loop. Zero means the generated code
 * must keep the original comparison. Never speculate past wrap or a skipped limit.
 */
@InternalKwasmApi
public fun countedIterations(start: Int, limit: Int, step: Int, comparison: Int): Int {
    if (step == 0) return 0
    val first = start.toUInt().toLong()
    val bound = limit.toUInt().toLong()
    val distance = if (step > 0) bound - first else first - bound
    val stride = abs(step.toLong())
    val count = when {
        comparison == 0x49 && step > 0 || comparison == 0x4b && step < 0 ->
            maxOf(1L, (distance + stride - 1) / stride)
        comparison == 0x47 && distance > 0 && distance % stride == 0L -> distance / stride
        else -> return 0
    }
    val after = first + count * step
    return if (count <= Int.MAX_VALUE && after in 0..0xffff_ffffL) count.toInt() else 0
}

/** [extent] is the largest unsigned displacement plus access width at that induction value. */
@InternalKwasmApi
public fun coversIterations(start: Int, step: Int, count: Int, extent: Long, byteSize: Long): Boolean {
    if (count <= 0 || extent !in 1..0xffff_ffffL) return false
    val first = start.toUInt().toLong()
    val last = first + (count - 1L) * step
    return last >= 0 && last <= 0xffff_ffffL && maxOf(first, last) + extent <= byteSize
}
