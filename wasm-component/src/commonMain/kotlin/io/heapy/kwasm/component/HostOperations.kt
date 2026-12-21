package io.heapy.kwasm.component

import io.heapy.kwasm.ExperimentalKwasmApi
import kotlinx.coroutines.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ComponentContext(val scheduler: Scheduler) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ComponentContext>
}

/**
 * Start consuming a transferred stream immediately. A write can make progress
 * before the guest starts reading the result future. The graph owns the job.
 */
@ExperimentalKwasmApi
public suspend fun componentFuture(block: suspend () -> Any?): ComponentFuture {
    val context = currentCoroutineContext()
    val scheduler = context[ComponentContext]?.scheduler
    val scope = CoroutineScope(if (scheduler == null) context else context + scheduler.lifetime)
    val deferred = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
    return object : ComponentFuture {
        override suspend fun await(): Any? = deferred.await()
        override suspend fun drop() { deferred.cancel() }
    }
}
