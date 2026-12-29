package io.heapy.kwasm.wasi.components

internal fun Host.preview3Files(b: WasiBindings) {
    P3FilesystemPreopens(b).getDirectories { directories() }
    P3FilesystemTypes(b).apply {
        sharedFiles(this)
        descriptorReadDirectory { directoryEntries(it as Descriptor) }
        descriptorReadViaStream { d, offset -> fileInput(d as Descriptor, offset) }
        descriptorWriteViaStream { d, data, offset -> fileOutput(d as Descriptor, data, offset) }
        descriptorAppendViaStream { d, data -> fileOutput(d as Descriptor, data, null) }
    }
}
