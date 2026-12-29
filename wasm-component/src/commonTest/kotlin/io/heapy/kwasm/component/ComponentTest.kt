package io.heapy.kwasm.component

import io.heapy.kwasm.Store
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ComponentTest {
    private val header = "0061736d0d000100".hexToByteArray()

    @Test
    fun exclusiveFormatDetectionAndBoundedSections() {
        val core = "0061736d01000000".hexToByteArray()
        assertEquals(WasmFormat.Core, WasmFormat.detect(core))
        assertEquals(WasmFormat.Component, WasmFormat.detect(header))
        for (size in 0..7) {
            assertFailsWith<WasmDecodeException> { WasmFormat.detect(header.copyOf(size)) }
        }
        assertFailsWith<WasmDecodeException> { WasmFormat.detect("0061736d0e000100".hexToByteArray()) }
        assertFailsWith<WasmDecodeException> { Component.decode(core) }
        assertFailsWith<WasmDecodeException> { Module.decode(header) }
        val emptySection = byteArrayOf(7, 1, 0)
        val repeated = header + emptySection + emptySection
        val valid = Component.decode(repeated)
        repeated.fill(-1)
        assertContentEquals(header + emptySection + emptySection, valid.encodedBytes())
        for (suffix in listOf(
            "01", "0408", "090100", "0701ff", "070600", "07020000", "0705ffffffff07",
            "08050100000700", "06050103000000", "0703017000", "0703017001", "000302c0af",
        )) assertFailsWith<KwasmException>(suffix) { Component.decode(header + suffix.hexToByteArray()) }
        assertFailsWith<KwasmException> { Component.decode(header + byteArrayOf(1, 10) + core + byteArrayOf(12, 0)) }
        assertFailsWith<KwasmException> { Component.decode(header, ComponentLimits(maxBytes = 7)) }
        assertFailsWith<KwasmException> { Component.decode(fixture("strings"), ComponentLimits(maxDeclarations = 3)) }
        assertFailsWith<KwasmException> { Component.decode(fixture("nested"), ComponentLimits(maxDepth = 1)) }
        assertFailsWith<KwasmException> { Component.decode(fixture("link"), ComponentLimits(maxStringBytes = 2)) }
    }

    @Test
    fun staticFailuresAreRejectedAtDecode() {
        for (name in listOf(
            "duplicate", "destructor", "type", "map-key", "map-value", "implements", "realloc", "realloc64", "narrow64",
            "table", "table64", "context-mix", "private-resource", "private-instance", "outer-resource", "reexport-resource",
            "private-record", "more-async", "cancel-async", "copy-sync",
        )) {
            assertFailsWith<KwasmException>(name) { Component.decode(fixture("$name.bad")) }
        }
    }

    @Test
    fun exportedResourcesKeepTheirIdentityInsideAnInterface() = runBlocking {
        Component.decode(fixture("outer-abstract"))
        val instance = ComponentLinker().instantiate(Component.decode(fixture("public-instance")))
        try {
            val value = instance.call("tokens", "mint", listOf(42)) as GuestResource
            assertEquals(42, value.representation)
            value.drop()
        } finally {
            instance.close()
            instance.store.cancel()
        }
    }

    @Test
    fun standaloneTypeImportsAreCheckedBeforeTheFirstHostCall() = runBlocking {
        var issued = 0
        var dropped = 0
        val component = Component.decode(fixture("host-resource"))
        fun linker(name: String) = ComponentLinker().defineType("token", name)
            .defineFunction("issue", "()->own(token)") {
                issued++
                object : ComponentResource {
                    override suspend fun drop() { dropped++ }
                }
            }
        assertFailsWith<ComponentLinkException> { linker("other").instantiate(component) }
        assertEquals(0, issued)
        val instance = linker("token").instantiate(component)
        try {
            instance.call("run")
        } finally {
            instance.close()
            instance.store.cancel()
        }
        assertEquals(1, issued)
        assertEquals(1, dropped)
    }

    @Test
    fun outerAliasesNestedInstancesAndExpansionBudget() = runBlocking {
        val bytes = fixture("nested")
        val small = Component.decode(bytes, ComponentLimits(maxInstances = 3))
        assertFailsWith<ComponentLinkException> { ComponentLinker().instantiate(small) }
        val component = Component.decode(bytes)
        val i = ComponentLinker().instantiate(component)
        assertEquals(42, i.call("first", "add", listOf(10, 32)))
        assertEquals(12, i.call("second", "add", listOf(8, 4)))
        assertFailsWith<ComponentLinkException> { i.call("first", "other") }
        i.close()
        assertFailsWith<IllegalStateException> { i.call("first", "add", listOf(1, 2)) }
        i.store.cancel()
    }

    @Test
    fun importPreflightPrecedesStartAndPatchFallbackIsExplicit() = runBlocking {
        var starts = 0
        val c = Component.decode(fixture("link"))
        val older = "wasi:cli/environment@0.2.4"
        val current = "wasi:cli/environment@0.2.12"
        val next = "wasi:cli/environment@0.3.0"
        val linker = ComponentLinker()
            .defineFunction("tick", "()->_") {
                starts++
                Unit
            }
            .defineInterface(current) { function("get-arguments", "()->list(string)") { emptyList<String>() } }
            .defineInterface(next) { function("get-arguments", "()->list(string)") { listOf("v3") } }
        assertFailsWith<ComponentLinkException> { linker.allowPatch(older, next) }
        val missing = assertFailsWith<ComponentLinkException> { linker.instantiate(c) }
        assertContains(missing.message.orEmpty(), older)
        assertEquals(0, starts)
        linker.allowPatch(older, current)
        assertFailsWith<ComponentLinkException> { linker.defineInterface(current) }
        val i = linker.instantiate(c)
        assertEquals(1, starts)
        i.close()
        i.store.cancel()
        linker.defineInterface(older) { function("get-arguments", "()->list(u8)") { byteArrayOf() } }
        val mismatch = assertFailsWith<ComponentLinkException> { linker.instantiate(c) }
        assertContains(mismatch.message.orEmpty(), "$older#get-arguments")
        assertEquals(1, starts)
    }

    @Test
    fun independentVersionsAndNameAttributes() = runBlocking {
        val c = Component.decode(fixture("attributes"))
        val iface = "test:data/source@0.3.0"
        assertEquals(ComponentName("primary", iface, "source 1"), c.importName("primary"))
        assertEquals(ComponentName("secondary", iface, "sink 2"), c.exportName("secondary"))
        val i = ComponentLinker().defineInterface(iface) {
            function("read", "()->u32") { 45 }
        }.instantiate(c)
        assertEquals(45, i.call("secondary", "read"))
        i.close()
        i.store.cancel()
    }

    @Test
    fun stringsSurviveGrowthAndPostReturnOnlyRunsAfterSuccess() = runBlocking {
        val i = ComponentLinker().instantiate(Component.decode(fixture("strings")))
        for (encoding in listOf("utf", "wide", "compact")) {
            for (s in listOf("", "Café", "Ж😀\u0000")) assertEquals(s, i.call(encoding, arguments = listOf(s)))
        }
        assertFailsWith<ComponentTrap> { i.call("compact", arguments = listOf("\uD800")) }
        assertFailsWith<ComponentTrap> { i.call("misaligned") }
        assertFailsWith<WasmTrap> { i.call("past-end") }
        assertEquals(9, i.call("count"))
        i.close()
        i.store.cancel()
    }

    @Test
    fun duplicateKeysRetainLastValue() = runBlocking {
        val i = ComponentLinker().instantiate(Component.decode(fixture("maps")))
        assertEquals(mapOf(1 to 4, 2 to 3), i.call("read"))
        i.close()
        i.store.cancel()
    }

    @Test
    fun ownedValuesHaveNominalIdentityAndOneDestructor() = runBlocking {
        val component = Component.decode(fixture("resources"))
        val a = ComponentLinker().instantiate(component)
        val b = ComponentLinker().instantiate(component, Store())
        val first = a.call("make", arguments = listOf(5)) as ComponentResource
        assertFailsWith<ComponentTrap> { b.call("use", arguments = listOf(first)) }
        assertEquals(5, a.call("use", arguments = listOf(first)))
        assertFailsWith<ComponentTrap> { a.call("use", arguments = listOf(first)) }
        val second = a.call("make", arguments = listOf(7))
        assertFailsWith<ComponentTrap> { a.call("twice", arguments = listOf(second)) }
        val third = a.call("make", arguments = listOf(9)) as ComponentResource
        third.drop()
        assertFailsWith<ComponentTrap> { third.drop() }
        assertEquals(21, a.call("count"))
        assertEquals(0, b.call("count"))
        for (i in listOf(a, b)) {
            i.close()
            i.store.cancel()
        }
    }
}
