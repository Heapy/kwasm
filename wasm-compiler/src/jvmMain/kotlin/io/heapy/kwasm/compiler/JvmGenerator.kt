package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompilationSpec
import io.heapy.kwasm.CompiledCode
import io.heapy.kwasm.CompiledLayout
import io.heapy.kwasm.CompiledRegion
import io.heapy.kwasm.InternalKwasmApi
import java.lang.invoke.MethodHandles
import org.objectweb.asm.ClassTooLargeException
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodTooLargeException
import org.objectweb.asm.Opcodes.*

/** A class file can be packaged as-is or defined as an unloadable hidden class. */
@InternalKwasmApi
public class JvmRegion internal constructor(
    public val layout: CompiledLayout,
    public val binaryName: String,
    public val bytes: ByteArray,
) {
    public fun defineHidden(): CompiledRegion {
        val type = MethodHandles.lookup().defineHiddenClass(bytes, true).lookupClass()
        return CompiledRegion(layout, type.asSubclass(CompiledCode::class.java).getDeclaredConstructor().newInstance())
    }
}

@InternalKwasmApi
public class JvmGenerator(
    canonicalizeNaNs: Boolean = false,
    closedLoopsOnly: Boolean = false,
) : CodeGenerator<JvmRegion> {
    override val modulePasses: ModulePasses = ModulePasses.None.copy(loopsOnly = closedLoopsOnly)
    override val passes: LoopPasses = LoopPasses.None
    override val spec: CompilationSpec = CompilationSpec(
        backend = "jvm-class", target = "jvm17", canonicalizeNaNs = canonicalizeNaNs,
        options = "baseline" + modulePasses.options(),
    )

    override fun emit(plan: RegionPlan): Compilation<JvmRegion> {
        val layout = plan.layout
        if (layout.cost == 0) return Compilation.Declined(Refusal.UnsupportedBody)
        val name = "io/heapy/kwasm/compiler/Wasm_${plan.key.id.moduleSha256}_${layout.function}_${layout.root}"
        val writer = ClassWriter(ClassWriter.COMPUTE_FRAMES)
        writer.visit(V17, ACC_FINAL or ACC_SUPER or ACC_PUBLIC, name, null, "java/lang/Object",
            arrayOf("io/heapy/kwasm/CompiledCode"))
        writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        val run = writer.visitMethod(ACC_PUBLIC or ACC_FINAL, "run", "(Lio/heapy/kwasm/CompiledFrame;I)I", null, null)
        JvmBody(plan, run).generate()
        writer.visitEnd()
        val data = try {
            writer.toByteArray()
        } catch (_: MethodTooLargeException) {
            return Compilation.Declined(Refusal.CodeSize)
        } catch (_: ClassTooLargeException) {
            return Compilation.Declined(Refusal.CodeSize)
        }
        return Compilation.Emitted(JvmRegion(layout, name.replace('/', '.'), data), data.size)
    }
}
