package io.heapy.kwasm

import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.sha256
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotSame

class ModuleDigestJvmTest {
    @Test
    fun fullBlocksAndBothPaddingPathsAgreeWithTheJdk() {
        for (size in listOf(0, 1, 55, 56, 63, 64, 65, 119, 120, 127, 128, 129, 1_000_000)) {
            val input = ByteArray(size) { (it * 127 + 11).toByte() }
            val expected = MessageDigest.getInstance("SHA-256").digest(input)
            assertContentEquals(expected, sha256(input), "length $size")
        }
    }

    @Test
    fun concurrentCallersCannotMutateTheSharedDigest() {
        val bytes = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0, 0, 4, 1, 0x78, 4, 5)
        val expected = MessageDigest.getInstance("SHA-256").digest(bytes)
        val module = Module.decode(bytes)
        bytes.fill(0)
        module.encodedBytes().fill(0)

        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(4)
        try {
            val readers = List(4) {
                workers.submit {
                    start.await()
                    repeat(128) {
                        val digest = module.encodedSha256()
                        assertContentEquals(expected, digest)
                        digest.fill(0)
                    }
                }
            }
            start.countDown()
            readers.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
        assertNotSame(module.encodedSha256(), module.encodedSha256())
        assertContentEquals(expected, module.encodedSha256())
    }
}
