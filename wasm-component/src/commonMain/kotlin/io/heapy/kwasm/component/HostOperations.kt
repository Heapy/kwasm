package io.heapy.kwasm.component

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.InternalKwasmApi
import kotlinx.coroutines.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ComponentContext(val scheduler: Scheduler) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ComponentContext>
}

/** Host operations share the component's lifetime and async capacity across guest calls. */
@InternalKwasmApi
public suspend fun <T> componentAsync(block: suspend () -> T): Deferred<T> {
    val context = currentCoroutineContext()
    val scheduler = context[ComponentContext]?.scheduler
    return scheduler?.startHost(block)
        ?: CoroutineScope(context).async(start = CoroutineStart.UNDISPATCHED) { block() }
}

/**
 * Start consuming a transferred stream immediately. A write can make progress
 * before the guest starts reading the result future. The graph owns the job.
 */
@ExperimentalKwasmApi
public suspend fun componentFuture(block: suspend () -> Any?): ComponentFuture {
    val deferred = componentAsync(block)
    return object : ComponentFuture {
        override suspend fun await(): Any? = deferred.await()
        override suspend fun drop() { deferred.cancel() }
    }
}
