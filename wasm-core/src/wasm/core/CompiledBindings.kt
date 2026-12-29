package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.BodyId
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.scalarRoot

internal enum class CompiledOutcome { Unavailable, Completed, Resume }

internal class CompiledBindings(private val store: Store) {
    val frame = CompiledFrame(store)
    private class Entry(
        val region: CompiledRegion, val block: Int, val sites: ManagedSites?, val loops: IntArray?,
    ) {
        val point = region.layout.entries[block]
    }

    private class Request(
        val module: Module,
        val function: Int,
        var remaining: Int,
        val expected: CompilationId,
        val compile: (Int) -> CompiledModule?,
    )

    /** Keep function lookup unboxed even for large modules where most functions stay in the VM. */
    private class Table(val module: Module) {
        private val entries = arrayOfNulls<MutableList<Entry>>(module.functions.size)
        operator fun get(function: Int) = entries[function - module.importedFunctionCount]
        fun select(function: Int): MutableList<Entry> {
            val index = function - module.importedFunctionCount
            return entries[index] ?: mutableListOf<Entry>().also { entries[index] = it }
        }
        fun remove(function: Int) { entries[function - module.importedFunctionCount] = null }
    }

    private val modules = mutableMapOf<Module, Table>()
    private var last: Table? = null
    private fun table(module: Module): Table? {
        val cached = last
        if (cached?.module === module) return cached
        return modules[module].also { last = it }
    }
    private val pending = mutableMapOf<BodyId, Request>()

    fun remove(module: Module) {
        modules.remove(module)
        if (last?.module === module) last = null
        pending.values.removeAll { it.module === module }
    }

    fun arm(
        module: Module, function: Int, id: BodyId, backedges: Int, expected: CompilationId,
        compile: (Int) -> CompiledModule?,
    ): Boolean {
        val entries = modules.getOrPut(module) { Table(module) }.select(function)
        entries.removeAll { it.region.code.retired }
        if (id in pending || entries.any { it.point.body == id.ordinal && it.point.pc == 0 }) return false
        pending[id] = Request(module, function, backedges, expected, compile)
        return true
    }

    fun afterPoll(call: GuestCallFrame, target: GuestControlFrame) {
        if (pending.isEmpty() || target.kind != ControlKind.Loop || target.pc != 0) return
        val id = (target.body as? FrozenInstructions)?.id ?: return
        val request = pending[id] ?: return
        if (call.instance.module !== request.module || call.functionIndex != request.function ||
            --request.remaining != 0
        ) return
        pending.remove(id)
        val functions = modules.getValue(call.instance.module)
        val entries = checkNotNull(functions[call.functionIndex])
        val artifact = request.compile(id.ordinal)
        val region = artifact?.regions?.singleOrNull()
        if (region != null && artifact.id == request.expected && region.layout.root == id.ordinal &&
            region.layout.function == request.function
        ) {
            entries.addRegion(call.instance.module, region)
        } else {
            store.controller.signals.counters?.regions?.unavailable(call, compiled = true, noPlan = true)
            forgetIfUnused(functions, request.function, entries)
        }
    }

    private fun forgetIfUnused(table: Table, function: Int, entries: List<Entry>) {
        if (entries.isEmpty() && pending.values.none { it.module === table.module && it.function == function }) {
            table.remove(function)
        }
    }

    private fun MutableList<Entry>.addRegion(module: Module, region: CompiledRegion) {
        val sites = region.layout.managed?.let { ManagedSites(module, region.layout, it) }
        val layout = region.layout
        val loops = if (layout.path.isEmpty()) null else {
            val path = mutableListOf<Int>()
            requireNotNull(module.scalarRoot(layout.function, layout.path.toList()) { path += it })
            require(path.last() == layout.root)
            path.toIntArray()
        }
        for (block in layout.entries.indices) add(Entry(region, block, sites, loops))
    }

    fun install(module: Module, regions: List<CompiledRegion>) {
        if (regions.isEmpty()) return remove(module)
        val entries = Table(module)
        for (region in regions) {
            val layout = region.layout
            require(layout.function - module.importedFunctionCount in module.functions.indices)
            val list = entries.select(layout.function)
            list.addRegion(module, region)
        }
        remove(module)
        modules[module] = entries
    }

    fun covers(module: Module, function: Int): Boolean = table(module)?.get(function) != null

    /** A compiled loop needs the dispatcher at all its enclosing headers, but not at a sibling. */
    fun reserves(call: GuestCallFrame, control: GuestControlFrame): Boolean {
        val module = call.instance.module
        val entries = table(module)?.get(call.functionIndex) ?: return false
        if (control.kind != ControlKind.Loop || entries.isEmpty()) return true
        if (pending.isNotEmpty() && pending.values.any { it.module === module && it.function == call.functionIndex }) return true
        val id = control.bodyPlan.id?.ordinal ?: return true
        for (i in entries.indices) {
            val entry = entries[i]
            if (entry.block == 0 && (entry.loops == null || id in entry.loops)) return true
        }
        return false
    }

    fun execute(call: GuestCallFrame, control: GuestControlFrame): CompiledOutcome {
        val table = table(call.instance.module) ?: return CompiledOutcome.Unavailable
        val entries = table[call.functionIndex] ?: return CompiledOutcome.Unavailable
        val body = (control.body as? FrozenInstructions)?.id?.ordinal ?: return CompiledOutcome.Unavailable
        for (i in entries.indices) {
            val entry = entries[i]
            val point = entry.point
            if (point.body != body || point.pc != control.pc) continue
            val layout = entry.region.layout
            val depth = call.controls.lastIndex - point.parents.size / 2
            if (depth < 0) continue
            val root = call.controls[depth]
            val bodyId = (root.body as? FrozenInstructions ?: continue).id
            if (bodyId.ordinal != layout.root) continue
            return try {
                run(entry, call, root, depth, table, entries)
            } finally {
                // Publication needs the references. No outcome may keep them alive between invocations.
                if (entry.sites != null) frame.releaseReferences()
            }
        }
        return CompiledOutcome.Unavailable
    }

    private fun run(
        entry: Entry, call: GuestCallFrame, root: GuestControlFrame, depth: Int, table: Table, entries: MutableList<Entry>,
    ): CompiledOutcome {
        val layout = entry.region.layout
        val trace = store.controller.signals.counters?.regions
        val before = frame.instructions
        val result = frame.invoke(entry.region, entry.block, call, root.stackBase, entry.point, entry.sites)
        if (result == CompiledCode.UNAVAILABLE) {
            trace?.compiled(call, depth, 0, result)
            if (entry.region.code.retired) {
                entries.removeAll { it.region.code.retired }
                forgetIfUnused(table, call.functionIndex, entries)
            }
            return CompiledOutcome.Unavailable
        }
        val stack = store.stack
        while (call.controls.lastIndex > depth) stack.releaseLastControl(call)
        root.retryRegisters = false
        val slots = frame.slots
        if (result != 0 || root.kind == ControlKind.Loop) {
            if (entry.sites == null) {
                for (j in 0 until layout.locals) stack.locals.setNumericBits(call.localsBase + j, slots[j])
            } else frame.managed.publishLocals(call)
        }
        stack.values.truncate(root.stackBase)
        val exit = if (result == 0) null else layout.exits[result - 1]
        val types = exit?.stack ?: layout.results
        for (j in types.indices) {
            val bits = slots[layout.locals + j]
            when (types[j]) {
                'i' -> stack.values.addLastI32(bits.toInt())
                'l' -> stack.values.addLastI64(bits)
                'r' -> stack.values.addLast(checkNotNull(frame.managed.references[layout.locals + j]))
                else -> error("unknown compiled operand")
            }
        }
        if (exit == null) {
            trace?.compiled(call, depth, frame.instructions - before, result)
            finishControl(store, call, root)
            return CompiledOutcome.Completed
        }
        restore(call, root, exit)
        val child = frame.procedure
        val site = child?.pending
        if (site != null) {
            child.pending = null
            // The spill contains the original call operands. Move the arguments into the
            // new frame, then overwrite them with the current values of the child's locals.
            call.controls.last().pc++
            call.instance.restoreGuestCall(child.function)
            val callee = stack.frames.last()
            for (i in 0 until callee.localCount) stack.locals.setNumericBits(callee.localsBase + i, child.slots[i])
            for (i in site.stack.indices) {
                val bits = child.slots[callee.localCount + i]
                if (site.stack[i] == 'l') stack.values.addLastI64(bits) else stack.values.addLastI32(bits.toInt())
            }
            restore(callee, callee.controls[0], site)
        }
        trace?.compiled(call, depth, frame.instructions - before, result)
        return CompiledOutcome.Resume
    }

    private fun restore(call: GuestCallFrame, root: GuestControlFrame, exit: CompiledPoint) {
        var control = root
        for (i in exit.parents.indices step 2) {
            val encoded = exit.parents[i]
            val pc = if (encoded < 0) encoded.inv() else encoded
            val instruction = control.body[pc]
            control.pc = pc + 1
            val kind: ControlKind
            val body: List<Instr>
            val type: BlockType
            when (instruction) {
                is Instr.Block -> { kind = ControlKind.Block; body = instruction.body; type = instruction.blockType }
                is Instr.Loop -> { kind = ControlKind.Loop; body = instruction.body; type = instruction.blockType }
                is Instr.If -> {
                    kind = ControlKind.If
                    body = if (encoded < 0) instruction.elseBody else instruction.thenBody
                    type = instruction.blockType
                }
                else -> error("invalid control in compiled recovery map")
            }
            val signature = (type as? BlockType.TypeIndex)?.let { call.instance.module.functionTypeByTypeIndex(it.index) }
            val parameters = signature?.params?.size ?: 0
            val results = signature?.results?.size ?: if (type is BlockType.Single) 1 else 0
            control = store.stack.acquireControl(
                kind, body, 0, root.stackBase + exit.parents[i + 1], parameters, results,
                if (kind == ControlKind.Loop) parameters else results,
            )
            call.controls.addLast(control)
        }
        check((control.body as FrozenInstructions).id.ordinal == exit.body)
        control.pc = exit.pc
    }
}
