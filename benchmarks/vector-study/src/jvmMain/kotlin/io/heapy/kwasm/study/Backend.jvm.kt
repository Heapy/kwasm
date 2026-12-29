package io.heapy.kwasm.study

import com.sun.management.ThreadMXBean
import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorLoopSpec
import io.heapy.kwasm.vector.VectorOps
import io.heapy.kwasm.vector.platformVectorLoops
import java.lang.invoke.MethodHandles
import java.lang.management.ManagementFactory
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*

internal actual fun platformBackends(): List<String> = listOf("vector", "generated")

internal actual fun platformBackend(name: String): Backend = when (name) {
    "vector" -> object : Backend(name) {
        override fun emit(spec: VectorKernelSpec): VectorKernel = VectorOps(spec)
    }
    "generated" -> BytecodeBackend()
    else -> error("unknown JVM backend $name")
}

internal actual fun allocatedBytes(body: () -> Unit): Long {
    val bean = ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)
    check(bean.isThreadAllocatedMemorySupported)
    if (!bean.isThreadAllocatedMemoryEnabled) bean.isThreadAllocatedMemoryEnabled = true
    val id = Thread.currentThread().id
    val before = bean.getThreadAllocatedBytes(id)
    body()
    return bean.getThreadAllocatedBytes(id) - before
}

/** One hidden, unloadable class per distinct SSA expression. Only the displacements are guest data. */
private class BytecodeBackend : Backend("generated") {
    override fun emit(spec: VectorKernelSpec): VectorKernel? {
        val op = when (spec.operation.subOpcode) {
            0xae -> "add"
            0xb1 -> "sub"
            0xb5 -> "mul"
            else -> return null
        }
        val pkg = "io/heapy/kwasm/study"
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(V17, ACC_FINAL or ACC_SUPER, "$pkg/Kernel", null, "java/lang/Object",
            arrayOf("io/heapy/kwasm/ir/VectorKernel"))
        writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        writer.visitMethod(ACC_PUBLIC or ACC_FINAL, "run", "([BI)V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 1)
            for (offset in intArrayOf(spec.left, spec.right, spec.output)) {
                visitVarInsn(ILOAD, 2)
                if (offset != 0) {
                    visitLdcInsn(offset)
                    visitInsn(IADD)
                }
            }
            visitMethodInsn(INVOKESTATIC, "io/heapy/kwasm/vector/VectorOps", op, "([BIII)V", false)
            visitInsn(RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        writer.visitEnd()
        val data = writer.toByteArray()
        bytes += data.size
        val type = MethodHandles.lookup().defineHiddenClass(data, true).lookupClass()
        return type.getDeclaredConstructor().newInstance() as VectorKernel
    }
}

internal actual fun platformLoops(): List<String> = listOf("loop-vector")

internal actual fun platformLoop(name: String): LoopBackend {
    require(name == "loop-vector")
    return object : LoopBackend(name) {
        private val compiler = platformVectorLoops()
        override fun emit(spec: VectorLoopSpec): VectorLoopKernel? = compiler.compile(spec)
    }
}
