package io.heapy.kwasm.snapshot

import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.RuntimeInstanceSnapshot
import io.heapy.kwasm.RuntimeStoreSnapshot
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SnapshotExternKeysTest {
    private val store = Store(StoreConfig(canonicalizeNaNs = true))
    private val instance = Instance(
        store, Module.decode(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)), ResolvedImports(),
    )

    private class Token(val id: Int) {
        override fun equals(other: Any?): Boolean = error("host equality must not be used")
        override fun hashCode(): Int = error("host hashing must not be used")
    }

    private fun encode(values: List<Value>, hooks: SnapshotHooks): ByteArray {
        val state = RuntimeStoreSnapshot(
            RuntimeInstanceSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
            values, emptyList(), null, 0, 1,
        )
        return SnapshotBinary.encode(instance, store, state, hooks, SnapshotLimits(), preCapturedHostStates = emptyList())
    }

    private class Hooks : SnapshotHooks {
        var hostWrites = 0
        var tokenWrites = 0
        var hostReads = 0
        var tokenReads = 0
        var decline = false
        private val buffer = ByteArray(2)

        // Reuse a single mutable buffer. The two keys collide under contentHashCode.
        private fun key(index: Int): ByteArray? {
            buffer[0] = index.toByte()
            buffer[1] = (31 - index * 31).toByte()
            return if (decline) null else buffer
        }

        private fun read(key: ByteArray): Int? {
            val index = key[0].toInt()
            key.fill(127)
            return if (decline) null else index
        }

        override fun externalizeExternRef(handle: Int): ByteArray? {
            tokenWrites++
            return key(handle)
        }

        override fun rehydrateExternRef(key: ByteArray): Int? {
            tokenReads++
            return read(key)
        }

        override fun externalizeHostExternRef(value: Any): ByteArray? {
            hostWrites++
            return key((value as Token).id)
        }

        override fun rehydrateHostExternRef(key: ByteArray): Any? {
            hostReads++
            return read(key)?.let(::Token)
        }
    }

    @Test
    fun objectIdentityAndKeyContentsAreIndependent() {
        val a = Token(0)
        val b = Token(1)
        val hooks = Hooks()
        val snapshot = encode(
            listOf(
                Value.Ref.Host(a), Value.Ref.Host(b), Value.Ref.AnyExtern(Value.Ref.Host(a)),
                Value.Ref.Host(b), Value.Ref.Extern(1), Value.Ref.Extern(0), Value.Ref.Extern(1),
            ),
            hooks,
        )
        assertEquals(2, hooks.hostWrites)
        assertEquals(2, hooks.tokenWrites)
        val values = SnapshotBinary.decode(snapshot, hooks, SnapshotLimits()).state.valueStack()
        assertEquals(2, hooks.hostReads)
        assertEquals(2, hooks.tokenReads)
        val first = (values[0] as Value.Ref.Host).value as Token
        val second = (values[1] as Value.Ref.Host).value as Token
        assertEquals(0, first.id)
        assertEquals(1, second.id)
        assertTrue(first !== second)
        assertSame(first, ((values[2] as Value.Ref.AnyExtern).external as Value.Ref.Host).value)
        assertSame(second, (values[3] as Value.Ref.Host).value)
        assertEquals(listOf(Value.Ref.Extern(1), Value.Ref.Extern(0), Value.Ref.Extern(1)), values.drop(4))
    }

    @Test
    fun declinedIdentitiesAreDiagnosedAndAttemptedOnlyOnce() {
        val host = Token(0)
        val values = List(48) { if (it % 2 == 0) Value.Ref.Host(host) else Value.Ref.Extern(0) }
        val declined = Hooks().apply { decline = true }
        val write = assertFailsWith<SnapshotStateException> { encode(values, declined) }
        assertEquals(1, declined.hostWrites)
        assertEquals(1, declined.tokenWrites)
        assertContains(write.message.orEmpty(), "did not externalize 2 externref(s)")
        val snapshot = encode(values, Hooks())
        val read = assertFailsWith<SnapshotStateException> {
            SnapshotBinary.decode(snapshot, declined, SnapshotLimits())
        }
        assertEquals(1, declined.hostReads)
        assertEquals(1, declined.tokenReads)
        assertContains(read.message.orEmpty(), "did not rehydrate 2 externref(s)")
        assertContains(read.message.orEmpty(), "value stack slot 0 (key 001f)")
        assertContains(read.message.orEmpty(), "value stack slot 1 (key 001f)")
    }
}
