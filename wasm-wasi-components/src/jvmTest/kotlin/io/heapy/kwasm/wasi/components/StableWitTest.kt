package io.heapy.kwasm.wasi.components

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Compare installed handlers and guest entry points, not just generated Kotlin declarations. */
class StableWitTest {
    private val wit = File(System.getProperty("kwasm.stableWit")).readLines()

    private fun surface(services: WasiComponents, version: String): Set<String> = buildSet {
        val registry = services.bindings()
        for ((iface, types) in registry.types) {
            add("interface $iface")
            for ((type, shape) in types) add("type $iface#$type $shape")
        }
        for ((iface, members) in registry.interfaces) {
            add("interface $iface")
            for ((name, fn) in members) add("func $iface#$name ${fn.signature}")
        }
        val command = "wasi:cli/run@$version"
        add("interface $command")
        add("func $command#run ${services.commandSignature(command)}")
    }

    private fun compare(required: List<String>, installed: Set<String>) {
        val expected = required.toSet()
        assertEquals(required.size, expected.size, "duplicate WIT entry")
        assertTrue(expected.size > 100)
        assertEquals(emptySet(), expected - installed, "missing or changed contracts")
        assertEquals(emptySet(), installed - expected, "undeclared contracts")
    }

    @Test
    fun stablePreview3() {
        val expected = wit.filter { !it.startsWith("world ") && "@0.3.3" in it }
        assertEquals(25, expected.count { it.startsWith("interface ") })
        assertEquals(66, expected.count { it.startsWith("type ") })
        assertEquals(127, expected.count { it.startsWith("func ") })
        compare(expected, surface(WasiComponents(preview2 = false), "0.3.3"))
    }

    @Test
    fun selectedPreview2() {
        val descriptors = setOf(
            "filesystem-error-code", "[method]descriptor.get-type", "[method]descriptor.stat",
            "[method]descriptor.read-via-stream", "[method]descriptor.write-via-stream",
            "[method]descriptor.append-via-stream",
        )
        val expected = wit.filter {
            !it.startsWith("world ") && "@0.2.12" in it && " wasi:sockets/" !in it &&
                (!it.startsWith("func wasi:filesystem/types@") || it.substringAfter('#').substringBefore(' ') in descriptors)
        }
        assertEquals(102, expected.count { it.startsWith("func ") })
        compare(expected, surface(WasiComponents(preview3 = false), "0.2.12"))
    }
}
