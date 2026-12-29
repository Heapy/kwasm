# kwasm WASI Preview 1

Use this module for Core commands importing `wasi_snapshot_preview1`.
For WASI 0.2 or 0.3 components, see the [component host](../wasm-wasi-components/README.md).
Both paths use `WasiConfig` for arguments, streams, clocks and preopens.

The module provides three explicit filesystem capabilities:

- `InMemoryFileSystem` is available from `commonMain` and implements regular
  files, directories, hard links, symbolic links, stable inode identities, and
  deterministic nonzero timestamps.
- `JvmFileSystem` exposes a JVM host directory, canonicalizes paths, and
  rejects traversal or symlink escape from its preopen root.
- `NativeFileSystem` exposes a Linux or Apple host directory. It resolves each
  guest path component with descriptor-relative `openat(2)` and `O_NOFOLLOW`,
  so concurrent path replacement cannot redirect a lookup outside the preopen.

The no-argument constructors for in-memory files and buffered output use
the backend's full byte array size range. Use
`InMemoryFileSystem.withFileSizeLimit(maxFileBytes = 1_048_576)` for a 1 MiB
limit per file and `BufferWasiOutput.bounded(maxBytes = 65_536)` for a 64 KiB
output limit. Pass the bounded outputs as `standardOutput` and `standardError`
in `WasiConfig`. Use a separate buffer for each stream to keep independent limits.

A guest write, allocation or resize beyond the limit returns `FBIG` without
changing that buffer. For a multi-buffer write, completed vectors still count
as a short write. The host helper `writeFile` rejects oversized input with
`IllegalArgumentException` before creating parents or replacing the file.
The limits bound retained capacity for each buffer. They do not bound file
counts, temporary copies during growth, guest memory or total process memory.

`NativeFileSystem` can create, inspect, and remove a symbolic link, but it
intentionally never follows one, including for a `path_open` request carrying
`LOOKUP_SYMLINK_FOLLOW`. Linux `openat2(2)` can express “follow, but remain
beneath”, but there is no equivalent portable across the supported Apple
targets. Failing closed gives the same confinement guarantee everywhere.

The Preview 1 path family includes directory creation, path filestat and
timestamp updates, hard links, readlink, directory removal, rename, symlink,
and file unlink. Guest `..` components are normalized only while they remain
beneath the granted directory. Absolute guest paths, absolute symlink targets,
and attempts to climb above the capability root fail with `NOTCAPABLE`.
File-creating and file-removing operations reject trailing-slash destinations
with `NOTDIR`.

Native path operations remain descriptor-relative (`*at` APIs) and do not
follow the final link. Native filestat/timestamp requests that would follow a
final symlink fail closed with `NOTCAPABLE`; Native hard-link requests with
`LOOKUP_SYMLINK_FOLLOW` report `NOTSUP`.

## Sockets and signals

The [Preview 1 WITX](https://github.com/WebAssembly/WASI/blob/fae981bae14809d91f9bc2d63852d461f331d161/preview1/witx/wasi_snapshot_preview1.witx)
defines 46 imports. Supply listeners or connected stream or datagram endpoints
in `WasiConfig.sockets` using [WasiSocketGrant](src/commonMain/kotlin/io/heapy/kwasm/wasi/WasiSockets.kt).
The first fd is `3 + preopens.size`. No sockets are supplied by default.
The host owns connection policy and must implement cancellable operations,
non-consuming readiness probes and nonblocking `AGAIN`. A process takes
ownership on construction. Accepted streams inherit only the listener's
remaining inheritable rights. Validate the output address and fd budget
before accepting. One send or receive covers the whole iovec array, including
through `fd_read` and `fd_write`. `poll_oneoff` checks readiness at
millisecond intervals and observes the earliest timer. Close all sockets
before capture. Use a receiver without preopened sockets.

`proc_raise` follows the [WASI default signal actions](https://github.com/WebAssembly/WASI/blob/fae981bae14809d91f9bc2d63852d461f331d161/preview1/witx/typenames.witx).
Terminating signals throw `WasiProcessExit(128 + signal)` at the guest
boundary. Ignored signals and CONT succeed. The four stop signals return
`NOTSUP` because there is no guest process group to resume them. Zero and
unknown numbers return `INVAL`. Host OS signal handlers never run.

## Process lifetime

`WasiPreview1.instantiate` binds one process to one guest. Allocation
listeners may run during initialization. They cannot close or rebind the
process. A failed launch leaves the process available for retry and the
rejected guest holds no storage or heap roots in the store.

Call `WasiPreview1.close()` in the host’s `finally` block, including after
`proc_exit` or a trap. It closes all remaining files and sockets once, even in a cancelled
coroutine, and permanently disables this process’s imports. The host owns the
standard streams and preopens. Close `NativeFileSystem` separately when all
processes using its directory tree have finished.

To abandon work, cancel the store and join the invocation before closing.
This also permits disposal of an unresumed snapshot. An interrupted
`fd_close` stays in the table for cleanup. File handles must tolerate a retry
after cancellation. During restore, keep newly rehydrated files under host
ownership until the descriptor table commits.

Set [`WasiConfig.limits`](src/commonMain/kotlin/io/heapy/kwasm/wasi/WasiConfig.kt)
for each process. The defaults allow 65,536 open descriptors including streams
and preopens, 4 KiB paths, 1,024 vectors or poll subscriptions and 64 MiB per
vector call or `random_get`. A full table returns `MFILE` before creation or
truncation. A request over the transfer budget returns `TOOBIG` before I/O.
Restore checks the receiving host’s limits before acquiring resources.
Use `BufferWasiOutput.bounded` to also limit output retained across calls.

These capabilities constrain path traversal, not the host directory's
contents. Use a minimally privileged directory and an OS process sandbox when
untrusted host users can rename mount points or modify the preopen tree.

Descriptor snapshots retain each fd, kind, rights, flags, position, preopen
name and renumbering. Provide `WasiSnapshotResourceHooks` for streams,
directories and file handles. Restore into a fresh, pristine `WasiPreview1`.
Opening, closing, renumbering or changing rights or flags makes the target
ineligible.

A suspended `fd_close` still owns the handle. For `fd_read`, `fd_write`,
`fd_pread` and `fd_pwrite`, the snapshot preserves the original iovecs and
the completed prefix, even if a read overwrote the iovec table. Restore checks
the actual import binding, descriptor rights, transfer limits and projected memory
size before resource hooks run. Only the in-flight vector is retried before
processing the remaining vectors. The host must make an in-flight operation
safe to replay and rehydrate streams at the captured position.
