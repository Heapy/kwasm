package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExecutionStackTest {
    private fun program(n: Int): Module = ModuleBuilder().apply {
        types += FuncType(emptyList(), listOf(ValType.I32))
        functions += Function(0, emptyList(), listOf(Instr.I32Const(n)))
    }.build(ByteArray(0)).also(ModuleValidator::validate)

    private fun ExecutionStack.push(instance: Instance): GuestCallFrame {
        val root = acquireControl(ControlKind.Function, instance.module.functions[0].body, 0, 0, 0, 1, 1)
        return acquireFrame(instance, 0, instance.functionType(0), 0, 0, 0, root).also { frames.addLast(it) }
    }

    @Test
    fun pooledFramesReleaseTheirOwnerTypeHandlersAndValuesBeforeReuse() {
        val store = Store()
        val first = Instance(store, program(1), ResolvedImports())
        val next = Instance(store, program(2), ResolvedImports())
        val stack = store.stack
        val frame = stack.push(first)
        val root = frame.controls.last()
        val ref = Value.Ref.Func(0, first)
        root.exceptionHandler = Instr.TryTable(BlockType.Empty, emptyList(), emptyList())
        root.caughtException = GuestException(TagInstance(FuncType(emptyList(), emptyList())), emptyList())
        stack.locals.addLast(ref)
        stack.values.addLast(ref)
        stack.clear()

        assertTrue(stack.frames.isEmpty() && stack.values.isEmpty() && stack.locals.isEmpty())
        assertFailsWith<IllegalStateException> { frame.instance }
        assertFailsWith<IllegalStateException> { frame.type }
        assertNull(frame.functionName)
        assertTrue(frame.controls.isEmpty() && root.body.isEmpty())
        assertSame(EMPTY_BODY_PLAN, root.bodyPlan)
        assertNull(root.caughtException)
        assertNull(root.exceptionHandler)
        val reused = stack.push(next)
        assertSame(frame, reused)
        assertSame(next, reused.instance)
        assertSame(next.functionType(0), reused.type)
        assertSame(root, reused.controls.last())
        assertEquals(2, root.bodyPlan.ir!![0].immediate)
        stack.clear()
        store.cancel()
    }

    @Test
    fun exceptionallyDeepControlStacksDoNotRemainInTheFramePool() {
        val instance = Instance(program(42))
        val stack = instance.store.stack
        val frame = stack.push(instance)
        repeat(1024) {
            frame.controls.addLast(stack.acquireControl(ControlKind.Block, emptyList(), 0, 0, 0, 0, 0))
        }
        stack.clear()
        assertNotSame(frame, stack.push(instance))
        stack.clear()
        instance.store.cancel()
    }
}
