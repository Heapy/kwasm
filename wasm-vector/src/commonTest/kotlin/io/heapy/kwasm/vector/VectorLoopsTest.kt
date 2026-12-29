package io.heapy.kwasm.vector

import io.heapy.kwasm.Instance
import io.heapy.kwasm.Rejection
import io.heapy.kwasm.Store
import io.heapy.kwasm.TierEstimate
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class VectorLoopsTest {
    @Test
    fun unavailableTargetsAreRejectedBeforeCompilation() {
        val targets = vectorTargets()
        assertTrue(targets.isNotEmpty())
        val unsupported = VectorTarget.entries - targets.toSet()
        assertTrue(unsupported.isNotEmpty())
        for (target in unsupported) assertFailsWith<IllegalArgumentException> { platformVectorLoops(target) }
    }

    @Test
    fun defaultInstallationHonorsTheStoreBudget(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module (memory 1)
              (func (export "mix") (local i32)
                (loop
                  local.get 0 local.get 0 v128.load offset=1
                  local.get 0 v128.load offset=65 i32x4.add v128.store offset=129
                  local.get 0 i32.const 16 i32.add local.tee 0 i32.const 64 i32.lt_u br_if 0)))
        """.trimIndent()))
        for (budget in listOf(0, 1)) {
            val store = Store()
            try {
                store.enableProfiling()
                store.installPlatformVectorLoops(estimate = { source, index, _ ->
                    check(source === module && index == 0)
                    TierEstimate(2, 1, 1, 1)
                }, cacheLimitBytes = budget)
                val guest = Instance.instantiate(store, module)
                val memory = guest.memories.single()
                repeat(16) {
                    memory.storeI32(1L + 4 * it, Int.MAX_VALUE)
                    memory.storeI32(65L + 4 * it, it + 1)
                }
                guest.invoke("mix")
                repeat(16) { assertEquals(Int.MIN_VALUE + it, memory.loadI32(129L + 4 * it)) }
                val profile = checkNotNull(store.executionProfile())
                assertEquals(budget.toLong(), profile.loops)
                assertEquals(3L, profile.backedges)
                assertEquals(1L - budget, profile.rejections[Rejection.Cache] ?: 0L)
            } finally {
                store.cancel()
            }
        }
    }
}
