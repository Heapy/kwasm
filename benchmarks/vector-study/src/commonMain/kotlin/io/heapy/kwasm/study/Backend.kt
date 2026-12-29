package io.heapy.kwasm.study

import io.heapy.kwasm.Store
import io.heapy.kwasm.ir.VectorCompiler
import io.heapy.kwasm.ir.VectorInterrupt
import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.ir.VectorLoopCompiler
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorLoopSpec
import io.heapy.kwasm.kotlinVectorLoops
import kotlin.time.measureTime

internal class Pins {
    var foreignCalls = 0
    var guest = 0
    var flag = 0
}

/** One bounded, thread-confined cache per study process. Close after all stores stop. */
internal abstract class CachedBackend<S : VectorLoopSpec, K : Any>(val name: String) : AutoCloseable {
    private val cache = mutableMapOf<S, K>()
    var pins: Pins? = null
    val single: K get() = cache.values.single()
    val compiled: Int get() = cache.size
    var hits = 0
        private set
    var nanos = 0L
        private set
    var bytes = 0L
        protected set

    fun compile(spec: S): K? {
        cache[spec]?.let {
            hits++
            return it
        }
        if (cache.size == 32) return null
        val kernel: K?
        nanos += measureTime { kernel = emit(spec) }.inWholeNanoseconds
        if (kernel != null) cache[spec] = kernel
        return kernel
    }

    protected abstract fun emit(spec: S): K?
    abstract fun install(store: Store)

    override fun close() {
        cache.clear()
    }
}

internal abstract class Backend(name: String) : CachedBackend<VectorKernelSpec, VectorKernel>(name), VectorCompiler {
    override fun install(store: Store) = store.installVectorCompiler(this)
}

internal abstract class LoopBackend(name: String) :
    CachedBackend<VectorLoopSpec, VectorLoopKernel>(name), VectorLoopCompiler {
    open fun interrupt(): VectorInterrupt? = null
    override fun install(store: Store) = store.installVectorLoops(this, interrupt = interrupt())
}

internal fun loopModes(): List<String> = listOf("loop-kotlin") + platformLoops()

internal fun loopBackend(name: String): LoopBackend = if (name == "loop-kotlin") object : LoopBackend(name) {
    override fun emit(spec: VectorLoopSpec): VectorLoopKernel? = kotlinVectorLoops.compile(spec)
} else platformLoop(name)

internal expect fun platformLoops(): List<String>
internal expect fun platformLoop(name: String): LoopBackend
internal expect fun platformBackends(): List<String>
internal expect fun platformBackend(name: String): Backend
internal expect fun allocatedBytes(body: () -> Unit): Long

internal fun backend(name: String): Backend =
    if (name == "scalar") ScalarBackend() else platformBackend(name)

/** Same memory guard and dispatch as the accelerated paths, with scalar Kotlin arithmetic. */
private class ScalarBackend : Backend("scalar") {
    override fun emit(spec: VectorKernelSpec): VectorKernel = VectorKernel { bytes, p ->
        val x = p + spec.left
        val y = p + spec.right
        val z = p + spec.output
        val code = spec.operation.subOpcode
        val a = combine(code, bytes.word(x), bytes.word(y))
        val b = combine(code, bytes.word(x + 4), bytes.word(y + 4))
        val c = combine(code, bytes.word(x + 8), bytes.word(y + 8))
        val d = combine(code, bytes.word(x + 12), bytes.word(y + 12))
        bytes.put(z, a)
        bytes.put(z + 4, b)
        bytes.put(z + 8, c)
        bytes.put(z + 12, d)
    }

    private fun combine(code: Int, x: Int, y: Int): Int = when (code) {
        0xae -> x + y
        0xb1 -> x - y
        0xb5 -> x * y
        else -> error("unsupported i32x4 operation")
    }

    private fun ByteArray.word(i: Int): Int =
        (this[i].toInt() and 255) or ((this[i + 1].toInt() and 255) shl 8) or
            ((this[i + 2].toInt() and 255) shl 16) or (this[i + 3].toInt() shl 24)

    private fun ByteArray.put(i: Int, value: Int) {
        this[i] = value.toByte()
        this[i + 1] = (value ushr 8).toByte()
        this[i + 2] = (value ushr 16).toByte()
        this[i + 3] = (value ushr 24).toByte()
    }
}
