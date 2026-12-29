package io.heapy.kwasm.compiler

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module

private class Body(val code: List<Instr>, val path: Step?)

// Materialize the path only at a loop. A deeply nested block chain takes linear work.
private class Step(val parent: Step?, val pc: Int) {
    fun child(pc: Int) = Step(this, pc)
    fun indices(): List<Int> = buildList {
        var step = this@Step
        while (true) {
            val parent = step.parent ?: break
            add(step.pc)
            step = parent
        }
        reverse()
    }
}

/**
 * Visit each syntactic loop once. [visit] receives the absolute function index
 * and the path accepted by [KwasmCompiler.compileRegion]. A try body's path
 * follows its opcode. Legacy catch arms have no unambiguous path and return null.
 * With [generator], skip frames it cannot use before walking their bodies or reserving any VM entry.
 */
@InternalKwasmApi
public fun Module.visitLoops(generator: CodeGenerator<*>? = null, visit: (Int, List<Int>?) -> Unit) {
    val root = Step(null, 0)
    val pending = ArrayDeque<Body>()
    for ((local, function) in functions.withIndex()) {
        val index = local + importedFunctionCount
        if (generator != null && !generator.acceptsLocals(functionType(index).params, function.locals)) continue
        pending.add(Body(function.body, root))
        while (pending.isNotEmpty()) {
            val parent = pending.removeLast()
            for ((pc, op) in parent.code.withIndex()) when (op) {
                is Instr.Block -> pending.add(Body(op.body, parent.path?.child(pc)))
                is Instr.Loop -> {
                    val path = parent.path?.child(pc)
                    visit(index, path?.indices())
                    pending.add(Body(op.body, path))
                }
                is Instr.If -> {
                    pending.add(Body(op.thenBody, parent.path?.child(pc)))
                    pending.add(Body(op.elseBody, parent.path?.child(pc.inv())))
                }
                is Instr.ExceptionBlock -> {
                    pending.add(Body(op.body, parent.path?.child(pc)))
                    if (op is Instr.LegacyTry) {
                        for (clause in op.catches) pending.add(Body(clause.body, null))
                        op.catchAll?.let { pending.add(Body(it, null)) }
                    }
                }
                else -> Unit
            }
        }
    }
}
