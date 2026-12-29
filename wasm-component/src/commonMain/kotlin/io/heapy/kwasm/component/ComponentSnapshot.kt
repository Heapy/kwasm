package io.heapy.kwasm.component

import io.heapy.kwasm.snapshot.CheckpointReader
import io.heapy.kwasm.snapshot.CheckpointWriter
import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.sha256
import io.heapy.kwasm.snapshot.ComponentCodec
import io.heapy.kwasm.snapshot.SnapshotLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

private const val MAGIC = 0x434d574b
private const val VERSION = 3
private const val DIGEST = 32

private fun ComponentRuntime.fingerprint(limits: SnapshotLimits): ByteArray {
    val writer = CheckpointWriter(limits.maxSnapshotBytes)
    with(writer) {
        text(WASM_RUNTIME_VERSION, limits.maxRuntimeVersionBytes)
        blob(sha256(component.encodedBytes()))
        int(bindings.size)
        for (binding in bindings) {
            text(binding.requested)
            text(binding.provided)
            when (val dependency = binding.value) {
                is Component -> blob(sha256(dependency.encodedBytes()))
                is Module -> blob(dependency.encodedSha256())
                else -> int(0)
            }
        }
        int(activations.size)
        int(instances.size)
        for (instance in instances) blob(instance.module.encodedSha256())
    }
    return sha256(writer.bytes())
}

/** Capture an idle graph or a scheduler parked on portable operations. The source stays live. */
@ExperimentalKwasmApi
public suspend fun ComponentInstance.captureSnapshot(
    hooks: HostSnapshotHooks? = null,
    limits: SnapshotLimits = SnapshotLimits(),
): ByteArray {
    if (closed || currentCoroutineContext()[ComponentContext]?.scheduler === runtime.scheduler) {
        invalidState("capture requires an open component and an external caller")
    }
    return store.withComponentCapture(runtime.instances) { state ->
        val codec = ComponentCodec(runtime.instances, store, limits)
        val out = CheckpointWriter(limits.maxSnapshotBytes - DIGEST)
        val root = runtime.scheduler.suspendedRoot
        with(out) {
            int(MAGIC)
            int(VERSION)
            blob(runtime.fingerprint(limits))
            long(state.fuel)
            int(state.countdown)
            flag(root != null)
            val participants = runtime.participants
            if (participants.size > limits.maxHostParticipants) invalidState("too many component snapshot participants")
            int(participants.size)
            for ((id, host) in participants) {
                text(id, limits.maxHostParticipantIdBytes)
                blob(host.capture(hooks), limits.maxHostParticipantStateBytes)
            }
            for (index in runtime.instances.indices) {
                codec.checkStorage(index)
                blob(codec.encode(index, state.storage(index)))
            }
            int(state.suspended.size)
            state.suspended.forEachIndexed { index, guest ->
                address(runtime, guest.address)
                val owner = runtime.instances.id(guest.owner)
                int(owner)
                blob(codec.encode(owner, state.stack(index)))
            }
            GraphWriter(runtime, this, limits, hooks).save(root, state.suspended)
        }
        val payload = out.bytes()
        payload + sha256(payload)
    }
}

/** Re-link in a private store. No initializer, guest code or external write may run during validation. */
@ExperimentalKwasmApi
public suspend fun ComponentLinker.restore(
    component: Component,
    bytes: ByteArray,
    config: StoreConfig = StoreConfig(canonicalizeNaNs = true),
    hooks: HostSnapshotHooks? = null,
    limits: SnapshotLimits = SnapshotLimits(),
): ComponentInstance {
    if (bytes.size.toLong() > limits.maxSnapshotBytes || bytes.size < DIGEST + 8) malformedState("invalid component snapshot size")
    val end = bytes.size - DIGEST
    val payload = bytes.copyOf(end)
    if (!sha256(payload).contentEquals(bytes.copyOfRange(end, bytes.size))) malformedState("component checksum mismatch")
    val input = CheckpointReader(payload)
    input.expect(MAGIC)
    input.expect(VERSION)
    val store = Store(config)
    val acquired = mutableListOf<ComponentResource>()
    try {
        val instance = link(component, store)
        val runtime = instance.runtime
        runtime.execute { runtime.initialize(restoring = true) }
        input.expect(runtime.fingerprint(limits), "component, dependency or import binding")
        val codec = ComponentCodec(runtime.instances, store, limits)
        val fuel = input.long()
        val countdown = input.int()
        val active = input.flag()
        if (runtime.participants.size > limits.maxHostParticipants) invalidState("too many component snapshot participants")
        input.expect(runtime.participants.size)
        val states = runtime.participants.map { (id, host) ->
            if (input.text(limits.maxHostParticipantIdBytes) != id) invalidState("different host participant $id")
            host to input.blob(limits.maxHostParticipantStateBytes)
        }
        val members = runtime.instances.indices.map { codec.decode(it, input.blob()) }
        val stacks = List(input.count(runtime.limits.maxTasks, 16)) {
            val address = input.address(runtime)
            val owner = input.index(runtime.instances.size)
            ComponentStack(address, runtime.instances[owner], codec.decode(owner, input.blob()))
        }
        val saved = store.restoreComponent(runtime.instances, members, stacks, fuel, countdown, active, codec.owners)
        GraphReader(runtime, input, limits, hooks, acquired).load(active, saved)
        input.end()
        val prepared = states.map { (host, data) -> host.prepareRestore(data, hooks) }
        prepared.forEach { it.commit() }
        return instance
    } catch (failure: Throwable) {
        store.cancel()
        withContext(NonCancellable) {
            for (resource in acquired.asReversed()) {
                try {
                    resource.drop()
                } catch (other: Throwable) {
                    failure.addSuppressed(other)
                }
            }
        }
        when (failure) {
            is SnapshotException, is CancellationException, is ComponentLinkException -> throw failure
            is Exception -> throw SnapshotFormatException("invalid component state", failure)
            else -> throw failure
        }
    }
}

internal fun <T> List<T>.id(value: T): Int = indexOf(value).also {
    if (it < 0) invalidState("object outside captured component graph")
}

internal fun CheckpointWriter.address(runtime: ComponentRuntime, value: GuestFunctionAddress) {
    int(runtime.instances.id(value.instance))
    int(value.functionIndex)
}

internal fun CheckpointReader.address(runtime: ComponentRuntime): GuestFunctionAddress {
    val owner = runtime.instances[index(runtime.instances.size)]
    val result = owner.functionAddress(index(owner.functionCount))
    if (result.instance !== owner) malformedState("non-terminal function address")
    return result
}
