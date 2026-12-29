package io.heapy.kwasm.vector

import io.heapy.kwasm.Instance
import io.heapy.kwasm.PauseHandle
import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorSignalPoll
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class NativeInterruptTest {
    @Test
    fun pauseBetweenTheKotlinReadAndTheForeignLoopStopsAtTheFirstBackedge(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module (memory 1)
              (func (export "fill") (local i32)
                (loop
                  local.get 0 v128.const i32x4 1 2 3 4 v128.store
                  local.get 0 i32.const 16 i32.add local.tee 0 i32.const 64 i32.lt_u br_if 0)))
        """.trimIndent()))
        val store = Store()
        try {
            val request = CompletableDeferred<PauseHandle>()
            var calls = 0
            val compiler = platformVectorLoops(trace = { pins, flags, foreign ->
                check(pins == 1 && flags == 1 && foreign == 1)
                calls++
            })
            store.installVectorLoops({ spec ->
                val loop = checkNotNull(compiler.compile(spec))
                VectorLoopKernel { buffer, start, end, poll ->
                    val signals = poll as VectorSignalPoll
                    loop.run(buffer, start, end, object : VectorSignalPoll by signals {
                        override val pending: Boolean
                            get() {
                                val sampled = signals.pending
                                // Only the C poll can observe the request after this sample.
                                if (!request.isCompleted) request.complete(store.requestPause())
                                return sampled
                            }
                    })
                }
            }, interrupt = newVectorInterrupt())
            val instance = Instance.instantiate(store, module)
            val memory = instance.memories.single()
            withTimeout(30_000) {
                val call = async { instance.invoke("fill") }
                val pause = request.await()
                pause.awaitPaused()
                assertEquals(1, calls)
                assertEquals(4, memory.loadI32(12))
                assertEquals(0, memory.loadI32(16))
                pause.resume()
                call.await()
                assertEquals(2, calls)
                repeat(16) { assertEquals(it % 4 + 1, memory.loadI32(4L * it)) }
            }
        } finally {
            store.cancel()
        }
    }
}
