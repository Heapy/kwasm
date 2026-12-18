package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType

/** Cross-check slot lowering against the validator before a checked build admits this plan. */
internal fun I32Plan.verifyStackMaps(module: Module, functionIndex: Int) {
    val positions = sites.map { site -> sourcePosition(functionIndex, site.scope.body, site.pc) }
    module.visitStackMaps(positions) { row, map ->
        if (row == 0) {
            check(map.locals.size == locals && map.locals.indices.all {
                map.locals[it] == ValType.I32 && map.isInitialized(it)
            }) { "invalid local slots for function $functionIndex" }
        }
        // A synthetic end row after an unconditional transfer can have a polymorphic stack.
        if (!map.reachable) return@visitStackMaps
        val site = sites[row]
        var scope = site.scope
        var pc = site.pc
        var index = map.controls.lastIndex
        // A standalone loop can start above unrelated operands, including references.
        val base = map.controls[index].height - scope.base
        while (true) {
            check(index >= 0) { "missing enclosing control at row $row of function $functionIndex" }
            val control = map.controls[index]
            check(control.position == sourcePosition(functionIndex, scope.body, pc) &&
                control.height == base + scope.base && control.isLoop == (scope.kind == ControlKind.Loop) &&
                control.parameterCount == 0 && control.resultCount == scope.results &&
                control.labelTypes.size == (if (control.isLoop) 0 else scope.results) &&
                control.labelTypes.all { it == ValType.I32 }
            ) { "invalid control at row $row of function $functionIndex" }
            pc = scope.enteredAt + 1
            scope = scope.parent ?: break
            index--
        }
        check(scope.kind == ControlKind.Loop || (scope.kind == ControlKind.Function && index == 0 && base == 0)) {
            "invalid plan root at row $row of function $functionIndex"
        }
        val condition = savedCondition(row)
        val count = site.height + if (condition >= 0) 1 else 0
        check(condition in -1 until locals && base >= 0 && site.height >= 0 && count <= stride - locals &&
            map.operands.size == base + count &&
            (base until map.operands.size).all { map.operands[it] == ValType.I32 }
        ) { "invalid operands at row $row of function $functionIndex" }
    }
}
