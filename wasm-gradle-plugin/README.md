# kwasm Gradle plugin

The plugin wires the selected Kotlin/Wasm guest build, generated bindgen
sources, the embedded host resource, and a tracked reload-manifest task.

```kotlin
plugins {
    id("io.heapy.kwasm")
}

kwasm {
    guestProject.set(":guest")
    devMode.set(true)
}
```

## Kotlin AOT

For mixed execution add `:core` to the host classpath. The plugin runs the
[compiler](../wasm-compiler/README.md) at build time. It uses exactly the same
Wasm file as `embedKwasmGuest`, including an explicit `guestPath` override.

```kotlin
import io.heapy.kwasm.gradle.AotBackend
import io.heapy.kwasm.gradle.Optimization

kwasm {
    guestProject.set(":guest")
    aot {
        enabled.set(true)
        backend.set(AotBackend.KOTLIN)
        optimization.set(Optimization.SPEED)
        canonicalizeNaNs.set(true) // match StoreConfig for snapshots
        fallback.set(true)
    }
}
```

`kwasmAotCompile` reports local function coverage and refusal counts. It
adds `build/generated/kwasm/aot` to JVM `main` or multiplatform `commonMain`.
With AOT disabled (default) the directory is excluded, even if an earlier
build generated sources. To bind a loaded guest before instantiation use

```kotlin
val store = Store(StoreConfig(canonicalizeNaNs = true))
val module = Module.decode(guestBytes)
val matched = io.heapy.kwasm.generated.KwasmAot.install(store, module)
val guest = Instance.instantiate(store, module, imports)
```

A false result leaves this module in the VM. Repeat installation for the
newly decoded module after a development reload. A changed guest needs a
new host build for AOT.

| Optimization | Generated bodies |
| --- | --- |
| `BASELINE` | Eligible integer functions without loop passes |
| `SPEED` (default) | Adds induction, invariant and address-range analysis |
| `MODULE` | Adds reachability, constants, redundant checks, bounded leaf inlining and guarded table and import calls |
| `CLOSED_LOOPS` | Restricts `MODULE` to functions with loops and no remaining call sites that require dispatch |
| `LINKED` | Compile explicit regions with guarded reference reads and one bounded shared child per caller |

For loops that repeatedly update the same integer global, `promoteGlobals.set(true)`
keeps its value in a primitive variable and writes it back on exits. Aliased
imports can force a return to the VM. This option defaults to false.

For profile-guided builds call `store.enableProfiling()` before training.
Write `store.exportCompilationProfile(module)` to a file and supply it with
`profile.set(layout.projectDirectory.file("guest.profile"))` in `aot`.
Only visited functions compete for `codeBudgetBytes`, ordered by entries
plus backedges. The budget counts method source before registry metadata.
For these function profiles a stale guest digest produces a warning and an
unprofiled build. Guest bytes, generator version, options and profile content
participate in the Gradle cache key.

### Linked regions

Use `optimization.set(Optimization.LINKED)` with `fallback.set(true)` for a
host with a measured set of functions or loops. The [caller comparison](../benchmarks/optimizing/REGIONS.md#reusing-the-compiled-caller)
and [layout comparison](../benchmarks/optimizing/REGIONS.md#how-many-layout-calls-amortize-setup)
show why the expected number of invocations matters.

Supply a region profile via the same `profile` property. The source rows
are the exact boundaries to compile. In the training tool, let `chosen`
be the set of [region IDs](../wasm-core/src/wasm/core/RegionProfile.kt)
you want from a complete stepped trace. An empty path denotes a whole
function. A loop uses its path in the decoded body.

```kotlin
val trace = checkNotNull(store.regionProfile())
val roots = trace.regions.filter { it.region in chosen }
require(roots.map { it.region }.toSet() == chosen)
val selected = trace.copy(regions = roots, calls = emptyList())
file.writeText(CompilationProfile.fromRegions(selected).encode())
```

The build rejects missing, empty, overlapping or stale selections.
Eligible regions share the source budget. Refusals stay in the VM.
Install the registry as above. The application needs no training profile
or compiler. For custom linkage see [direct guest calls](../wasm-compiler/README.md#direct-guest-calls).

### Closed integer programs

Set `enabled.set(true)` and `fallback.set(false)` for the
[static subset](../wasm-compiler/README.md#static-host). This mode disables
guest embedding and rejects development reload. Leave the runtime and
compiler off the application classpath. The build lists every uncovered
function or binding and fails if any VM exit remains.

```kotlin
val guest = io.heapy.kwasm.generated.KwasmAot()
val result = guest.invoke("next").single()
val image = guest.snapshot()
```

The example requires a no-argument integer export named `next`. Supply the
same guest bytes to an ordinary snapshot host for restoration. The static
application contains its initialization data and SHA-256 identity.

## Development reload

Run the development lifecycle through Gradle's continuous build mode.

```shell
./gradlew kwasmDevReload --continuous
```

`kwasmDevReload` directly declares the linked `kwasm.guestPath` `.wasm` as an
input. Its dependency graph also contains `embedKwasmGuest` and the selected
guest compilation task, so a guest source change rebuilds the executable while
an artifact change is sufficient to trigger a new publication.

Gradle owns file-system watching, rebuild scheduling, cancellation, and event
coalescing. Its continuous-build quiet period defaults to 250 ms. It can be
changed for a run without altering the plugin model:

```shell
./gradlew kwasmDevReload --continuous \
  -Dorg.gradle.continuous.quietperiod=500
```

Cancel with the normal Gradle mechanisms (Ctrl-C, Ctrl-D in an interactive
continuous build, or a Tooling API cancellation token). The plugin creates no
daemon thread or build service that can survive the build.

## Publication contract

`embedKwasmGuest` copies a stable source snapshot into the generated resource.
If the source metadata changes during the copy, the temporary file is
discarded and the previous resource remains visible. Gradle observes the input
change and a continuous build schedules another iteration after the quiet
period.

After the resource task completes, `kwasmDevReload` atomically replaces the
manifest:

```properties
kwasm-reload-format=1
resource=kwasm/guest.wasm
size=8
sha256=93a44bbb96c751218e4c00d479e4c14356e8780fcc1d0bd1c33a9e1a2136f3e6
```

Consumers should react to the manifest change and then load the resource. The
manifest is written last and is the commit marker for that resource snapshot.
Consumers should verify the declared size and SHA-256 and retry when they do
not match: a later reload can replace the resource after an earlier manifest
was observed but before that resource was opened.
Both files use a uniquely named temporary sibling followed by
`ATOMIC_MOVE`. If the output file system rejects atomic moves, the plugin falls
back to a regular same-directory replacement; strict atomic visibility then
depends on that file system.

Source stability is checked with file identity, size, and last-modified time.
A producer that mutates a file in place while preserving all of that metadata
can evade the check; guest producers should prefer temp-file-plus-rename.

The one-shot task remains cacheable and configuration-cache compatible.
Without `--continuous`, it performs one publication and exits; file watching
and cancellation semantics apply only when Gradle continuous mode is enabled.
