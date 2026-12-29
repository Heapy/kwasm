package io.heapy.kwasm.benchmarks.study

import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.Instance
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.benchmarks.PlatformBinary
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Capture inside the VM tail after several AOT iterations. Accept an image from another host. */
internal suspend fun checkLoopSnapshot(input: String?) = coroutineScope {
    val module = Module.decode(WatComposer.compose(audioModule(true)))
    val total = 3L + 14L * (AUDIO_BYTES / 16)
    val config = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 1 + 14 * 123L + 5,
        fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
    )
    val source = Store(config)
    val target = Store(config)
    try {
        source.enableProfiling()
        source.installVectorLoops()
        val guest = Instance.instantiate(source, module)
        val memory = guest.memories.single()
        for (p in 0 until AUDIO_BYTES step 4) {
            memory.storeI32(p.toLong(), sample(p, 0))
            memory.storeI32(p.toLong() + AUDIO_BYTES, sample(p, 1))
        }
        val call = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("mix") }
        source.awaitSnapshotCapturable()
        check(source.status.value == StoreStatus.WaitingForFuel && source.fuel == 0L)
        check(checkNotNull(source.executionProfile()).iterations > 1)
        val local = KwasmSnapshot.capture(guest)
        val image = input?.let(PlatformBinary::read) ?: local
        check(image.contentEquals(local)) { "different loop snapshot" }
        val copy = KwasmSnapshot.restore(image, module, target)
        check(target.executionProfile() == null && target.registerEntries == 0L)
        target.addFuel(total - config.initialFuel)
        source.addFuel(total - config.initialFuel)
        val result = copy.resume()
        check(call.await() == result && target.fuel == 0L && source.fuel == 0L)
        val last = AUDIO_BYTES - 4
        check(result.single() == Value.I32(sample(last, 0) + sample(last, 1)))
        val restored = copy.memories.single()
        check(memory.borrowBytes().contentEquals(restored.borrowBytes()))
        for (p in 0 until AUDIO_BYTES step 4) {
            check(restored.loadI32(2L * AUDIO_BYTES + p) == sample(p, 0) + sample(p, 1))
        }
        if (input == null) println(image.toHexString()) else println("Verified ${image.size} bytes")
    } finally {
        source.cancel()
        target.cancel()
    }
}
