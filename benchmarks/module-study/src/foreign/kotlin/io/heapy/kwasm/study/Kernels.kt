@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.study

import io.heapy.kwasm.CompiledFrame
import io.heapy.kwasm.CountedKernel
import io.heapy.kwasm.ir.VectorInterrupt
import io.heapy.kwasm.study.foreign.kw_run
import io.heapy.kwasm.study.foreign.kw_signal
import io.heapy.kwasm.study.foreign.kw_static
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned

private class Flag : VectorInterrupt {
    val bytes = ByteArray(1)
    override fun request() = bytes.usePinned { kw_signal(it.addressOf(0), 1) }
}

internal fun nativeKernel(index: Int): CountedKernel = ForeignKernel(checkNotNull(kw_static(index)))

internal class ForeignKernel(private val code: COpaquePointer) : CountedKernel {
    override fun run(frame: CompiledFrame, limit: Int): Int {
        val token = frame.interrupt(::Flag) as Flag
        val bytes = frame.contiguousBytes
        return token.bytes.usePinned { flag ->
            val poll = flag.addressOf(0)
            kw_signal(poll, 0)
            if (frame.pending) return@usePinned 0
            frame.slots.usePinned { slots ->
                val base = slots.addressOf(0)
                if (bytes == null) kw_run(code, base, null, limit, poll)
                else bytes.usePinned { kw_run(code, base, it.addressOf(0), limit, poll) }
            }
        }
    }
}
