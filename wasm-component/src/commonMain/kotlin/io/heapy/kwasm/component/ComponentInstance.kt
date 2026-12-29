package io.heapy.kwasm.component

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.HostIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** An instantiated graph is confined to its store. Host resources are scoped to this graph. */
@ExperimentalKwasmApi
public class ComponentInstance internal constructor(
    internal val runtime: ComponentRuntime,
    private val exports: Namespace,
) {
    public val component: Component get() = runtime.component
    public val store: Store get() = runtime.store
    internal var closed = false
        private set

    internal suspend fun initialize() {
        try {
            runtime.execute { runtime.initialize() }
        } catch (failure: Throwable) {
            closed = true
            runtime.disposeAfter(failure)
            throw failure
        }
    }

    /** Select exactly one declared export. A failed call never retries another version. */
    public suspend fun call(
        export: String,
        member: String? = null,
        arguments: List<Any?> = emptyList(),
    ): Any? {
        check(!closed) { "component instance is closed" }
        if (runtime.scheduler.restored != null) throw SnapshotStateException("resume the restored component first")
        val value = exports[export]
        val entry = if (member == null) value else (value as? Namespace)?.get(member)
        if (entry !is ComponentFunction) linkError("expected exported function '$export'${member?.let { "#$it" }.orEmpty()}")
        return runtime.execute { entry.call(arguments) }
    }

    /** Transfer an exported value to the host once, including ownership of any contained resources. */
    public suspend fun takeValue(export: String, member: String? = null): Any {
        check(!closed) { "component instance is closed" }
        if (runtime.scheduler.restored != null) throw SnapshotStateException("resume the restored component first")
        val value = exports[export]
        val entry = if (member == null) value else (value as? Namespace)?.get(member)
        if (entry !is ValueSlot) linkError("expected exported value '$export'")
        return runtime.execute { entry.take() }
    }

    /**
     * Run outstanding work after an async export has returned its result. This executes guest code
     * and may suspend. Close or consume any returned channels needed by the producer first.
     */
    public suspend fun awaitIdle() {
        check(!closed) { "component instance is closed" }
        val scheduler = runtime.scheduler
        if (scheduler.restored != null) throw SnapshotStateException("resume the restored component first")
        runtime.execute {
            scheduler.collect()
            scheduler.drive { scheduler.threads.isEmpty() && scheduler.jobs == 0 }
        }
    }

    /** Continue a transferred invocation without re-entering the exported function. */
    public suspend fun resume(): Any? {
        check(!closed) { "component instance is closed" }
        return runtime.execute { runtime.scheduler.resume() }
    }

    /** Request cooperative cancellation. Delivery is at queued entry or a callback, never a stackful wait. */
    public fun requestCancellation(): Boolean = runtime.scheduler.requestCancellation()

    public suspend fun close() {
        if (closed) return
        store.requireHostShutdownAllowed()
        closed = true
        withContext(NonCancellable) {
            if (store.poisoned || !store.job.isActive) runtime.dispose() else runtime.execute { runtime.dispose() }
        }
    }
}

internal class Namespace(val fields: Map<String, Any>) {
    operator fun get(name: String): Any = fields[name] ?: linkError("unknown export '$name'")
}

internal class Closure(val plan: Plan, val parent: Activation?)
internal class CoreSlot {
    lateinit var value: ExternalValue
}

internal class Binding(val requested: String, val provided: String, val value: Any)

internal class ComponentRuntime(
    val component: Component,
    val store: Store,
    val participants: Map<String, HostSnapshotParticipant> = emptyMap(),
    val sinks: Map<String, ComponentByteSink> = emptyMap(),
) {
    val bindings = mutableListOf<Binding>()
    val values = mutableListOf<ValueSlot>()
    val limits = component.limits
    val scheduler = Scheduler(this)
    val owners = mutableMapOf<HostIdentity, Handle>()
    private var liveHandles = 0

    /** All activations share the quota. Only one handle can own an object across the graph. */
    fun acquire(handle: Handle, restoring: Boolean = false) {
        fun reject(message: String): Nothing = if (restoring) malformedState(message) else trap(message)
        if (liveHandles >= limits.maxHandles) reject("component handle limit exceeded")
        if (handle.borrow == null) {
            val key = HostIdentity(handle.value)
            if (key in owners) reject("resource already has an owner")
            owners[key] = handle
        } else if (restoring) invalidState("cannot restore a borrowed handle")
        liveHandles++
    }

    fun release(handle: Handle) {
        if (handle.borrow == null) check(owners.remove(HostIdentity(handle.value)) === handle)
        check(liveHandles > 0)
        liveHandles--
    }

    val activations = mutableListOf<Activation>()
    val instances = mutableListOf<Instance>()
    private val initializers = mutableListOf<suspend (Boolean) -> Unit>()
    private var remaining = limits.maxDeclarations
    private var instanceCount = 0
    private var current: GuestExecution? = null
    val executing: Boolean get() = current != null
    val execution: GuestExecution get() = current ?: trap("inactive component")

    suspend fun <T> execute(block: suspend () -> T): T = try {
        store.withGuestExecution(limits.maxTasks) {
            current = it
            try {
                withContext(ComponentContext(scheduler)) { block() }
            } finally {
                current = null
            }
        }
    } catch (cancelled: CancellationException) {
        // Host tasks outlive individual guest calls. Join them after releasing
        // the execution gate so their cancellation handlers can run.
        if (store.poisoned) disposeAfter(cancelled)
        throw cancelled
    }

    fun prepare(closure: Closure, args: Map<String, Any>, depth: Int = 0): Namespace {
        if (depth >= limits.maxDepth) linkError("component instantiation depth exceeded")
        val plan = closure.plan
        if (plan.steps.size > remaining) linkError("expanded component declaration limit exceeded")
        remaining -= plan.steps.size
        val frame = Activation(this, closure.parent, plan)
        activations.add(frame)
        for ((ref, def) in plan.steps) {
            val value = when (def) {
                is Definition.Literal -> ValueSlot(this, ref.shape as Wire, frame, def.bytes)
                is Definition.Start -> {
                    val function = frame[def.function] as ComponentFunction
                    val inputs = def.args.map { (frame[it] as ValueSlot).claim() }
                    val result = (ref.shape as Wire).takeUnless { it.kind == Kind.UNIT }?.let { ValueSlot(this, it, frame) }
                    initializers += { restoring ->
                        if (!restoring) {
                            val returned = function.call(inputs.map { it.take() })
                            if (result != null) result.assign(returned)
                            else if (returned !== Unit) mismatch(Wire.unit)
                        }
                    }
                    result ?: Unit
                }
                is Definition.CoreModule -> def.module
                is Definition.Nested -> Closure(def.plan, frame)
                is Definition.Import -> args[def.name] ?: linkError("missing import '${def.name}'")
                is Definition.Type -> if (def.shape is Resource) frame.resource(def.shape) else def.shape
                is Definition.Alias -> (frame[def.source] as Namespace)[def.field]
                is Definition.Forward -> frame[def.source]
                is Definition.Inline -> Namespace(def.members.mapValues { frame[it.value] })
                is Definition.Instantiate -> {
                    if (++instanceCount > limits.maxInstances) linkError("expanded instance limit exceeded")
                    val bindings = def.args.mapValues { frame[it.value] }
                    when (val target = frame[def.source]) {
                        is Module -> prepareCore(target, bindings)
                        is Closure -> prepare(target, bindings, depth + 1)
                        else -> linkError("invalid instance source")
                    }
                }
                is Lift -> Lifted(frame, def)
                is Lower, is Builtin -> {
                    val function = HostFunction { values ->
                        when (def) {
                            is Lower -> frame.lower(def, values)
                            is Builtin -> frame.builtin(def, values)
                        }
                    }
                    val host = HostImport(ref.funcType, function)
                    frame.direct[host] = function
                    CoreSlot().also { it.value = ExternalValue.Function(host) }
                }
            }
            frame.bind(ref, value)
        }
        return Namespace(plan.exports.mapValues { frame[it.value] })
    }

    private fun prepareCore(module: Module, args: Map<String, Any>): Namespace {
        if (module.exports.size > remaining) linkError("expanded Core export limit exceeded")
        remaining -= module.exports.size
        val cells = module.exports.associate { it.name to CoreSlot() }
        initializers += { restoring ->
            val linker = Linker()
            for ((name, value) in args) {
                for ((field, slot) in (value as Namespace).fields) {
                    linker.define(name, field, (slot as CoreSlot).value)
                }
            }
            val instance = if (restoring) linker.instantiateForComponentRestore(module, store) else linker.instantiate(module, store)
            instances.add(instance)
            for (export in module.exports) cells.getValue(export.name).value = instance.externalValue(export.desc)
            if (!restoring) module.startFunction?.let { execution.call(instance.functionAddress(it), emptyList()) }
        }
        return Namespace(cells)
    }

    suspend fun initialize(restoring: Boolean = false) {
        for (initialize in initializers) initialize(restoring)
        initializers.clear()
    }

    suspend fun disposeAfter(failure: Throwable) {
        try {
            withContext(NonCancellable) { dispose() }
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
    }

    suspend fun dispose() {
        scheduler.dispose()
        var failure: Throwable? = null
        for (value in values.asReversed()) {
            try {
                value.dispose()
            } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        for (frame in activations.asReversed()) {
            try {
                frame.handles.close()
            } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        failure?.let { throw it }
    }
}

/** Lexical scope and nominal type identities of one component instantiation. */
internal class Activation(val runtime: ComponentRuntime, private val parent: Activation?, val plan: Plan) {
    private val values = mutableMapOf<Ref, Any>()
    private val resources = mutableMapOf<Resource, ResourceType>()
    val direct = mutableMapOf<HostImport, HostFunction>()
    val handles = HandleTable(runtime)
    var mayLeave = true
    var pressure = 0
    var exclusive: GuestThread? = null
    val threads = mutableMapOf<Int, GuestThread>()
    var scratchContext = LongArray(2)

    fun newThread(thread: GuestThread): Int {
        if (threads.size >= runtime.limits.maxTasks) trap("too many component threads")
        var index = 1
        while (index in threads) index++
        threads[index] = thread
        return index
    }

    fun bind(ref: Ref, value: Any) {
        values[ref] = value
        learn(ref.shape, value)
    }

    private fun learn(type: Shape, value: Any) {
        if (type is Resource && value is ResourceType) {
            val previous = resources.put(type, value)
            if (previous != null && previous !== value) linkError("conflicting resource identity for ${type.qualified}")
        } else if (type is Interface && value is Namespace) {
            for ((field, port) in type.fields) {
                if (port.sort == Sort.TYPE || port.sort == Sort.INSTANCE) learn(port.shape, value[field])
            }
        }
    }

    private fun find(type: Resource): ResourceType? = resources[type] ?: parent?.find(type)

    fun resource(type: Resource): ResourceType = find(type) ?: ResourceType(if (type.local) this else null, type.destructor).also {
        resources[type] = it
    }

    operator fun get(ref: Ref): Any = values[ref] ?: parent?.get(ref) ?: linkError("unbound ${ref.sort}")
    fun core(ref: Ref): ExternalValue = (get(ref) as CoreSlot).value

    suspend fun invoke(ref: Ref, args: List<Value>): List<Value> =
        when (val binding = (core(ref) as ExternalValue.Function).binding) {
            is GuestFunctionAddress -> runtime.execution.call(binding, args)
            is HostImport -> direct.getValue(binding).call(args)
        }

    suspend inline fun <T> guarded(block: () -> T): T {
        if (!mayLeave) trap("reentrant call during canonical transfer")
        mayLeave = false
        scratchContext.fill(0)
        try {
            return block()
        } finally {
            mayLeave = true
        }
    }
}
