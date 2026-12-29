package io.heapy.kwasm.cli

import java.io.File
import kotlin.test.Test

class CommandSnapshotTest {
    @Test
    fun runLinkedCommandOnJvm() {
        verifyCommandHost(GUEST)
    }

    @Test
    fun captureLinkedCommandForNative() {
        File(CHECKPOINT).writeBytes(transferCommand(File(GUEST).readBytes()))
    }
}
