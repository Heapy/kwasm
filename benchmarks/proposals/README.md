# Core extensions

Run each [pinned proposal corpus](../../wasm-tck/README.md) separately
from Core 3.0. Check the command count after conversion. A successful
conversion alone says nothing about execution. Inspect each host's
`GeneratedSpecCorpus` report for pass, exclusion and opcode counts.

The [verified host reports](results/conformance.csv) cover 38 scripts at
eight upstream commits. JVM, macOS ARM64, the iOS ARM64 simulator, Linux
ARM64 and Linux x64 under QEMU each passed 2,009 commands in ordinary,
stepped and deterministic modes with validated stack checks. The JVM
also recomposed 226 modules from text. The six suites with compiled
paths made 1,112 entries in JVM bytecode and 1,174 in Kotlin AOT per host.
These counts include ordinary functions in the same modules. They cannot
establish native lowering of every proposal instruction.

The [bundled run](../../wasm-tck/README.md#proposal-corpora) generated
125 functions for 78 of 282 distinct module and profile pairs. It made
130 function installations per host because some modules run repeatedly.
Every suite had the same Kotlin AOT counts on all five targets. The
original separate JVM and macOS builds produced identical rows.
Rounding and relaxed dead-code validation had zero JVM bytecode entries.
Both verified fallback and skipped Kotlin AOT. Blank columns denote modes
that were not run on that host.

## Compact Import Section

```sh
study=benchmarks/proposals/compact.py
work=build/compact-imports
python3 "$study" inputs "$work" --inputs "$guests" --tools "$wasm_tools"
python3 "$study" build "$work" --original "$before_compact"
python3 "$study" run "$work" --java "$JAVA_HOME/bin/java" --rounds 4
```

Use the [module study inputs](../module-study/README.md) and a clean source
tree from before the extension. The driver is identical except for creating
the feature flag in the new build. The three real guests have few imports.
The generated fixture models 8,192 distinct UI bindings with two signatures
in alternating runs of 32. Only the import section changes. The transformer
groups consecutive imports, preserving all indices. Every binary must pass
`wasm-tools validate --features compact-imports` (1.264.0). The input manifest
records hashes, sizes and counts.

| Module | Imports | Unchanged bytes | Shared module | Shared module and type |
| --- | ---: | ---: | ---: | ---: |
| Bindings | 8,192 | 278,555 | 81,974 | 72,987 |
| Kotlin/WASI | 8 | 2,372,592 | 2,372,463 | 2,372,555 |
| Compiler and UI | 2 | 1,522,058 | 1,522,060 | 1,522,060 |
| CLI | 5 | 155,549 | 155,456 | 155,473 |

The first two arms use the ordinary binary on the original runtime and
on the new runtime with the feature disabled. The enabled arm uses the
same bytes. The last two arms change the encoding with the flag enabled.
Each process checks every decoded binding against the first decode. A
checksum covers the ordered bindings across processes and hosts.
Use the paired change against `off` for the encoding decision and compare
`off` to `original` for regressions. Time the entire `Module.decode`,
including validation. Separate first decode, warmup and seven measured
decodes from whole-process CPU, instructions and peak RSS. The dedicated
allocation runs measure JVM thread bytes or Native objects after subtracting
the empty probe. Discard Native samples interrupted by collection.

Preserve the original bytes for ordinary modules. A writer can choose the
smallest encoding per consecutive group by computing the actual encoded
length, including the marker and vector lengths. Short groups can grow.
The runtime expands the binary once at decode. Binding and invocation use
the same flat import array on every tier.

### Measurements on Apple M4 Max

The [input manifest](results/compact-inputs.json) and [paired results](results/decode.csv)
cover four fresh process pairs per comparison on macOS ARM64, Kotlin 2.5.0
and Liberica 17.0.21.1+5. Allocation runs used two pairs. The first Native probe
of the dense fixture lost all seven samples to GC. The diagnostic build
holds a 64 MiB minimum only during sampling. The driver validates the
runtime source digest before reusing time trials with `--native-alloc-build`.

| 8,192 bindings vs ordinary, disabled | Host | Warm decode change, 95% CI | Process instructions, 95% CI | Allocation per decode |
| --- | --- | ---: | ---: | ---: |
| Shared module | JVM | −7.3% [−57.6, +103.1] | −2.1% [−2.5, −1.7] | 1,705,952 bytes |
| Shared module and type | JVM | −20.7% [−53.2, +34.6] | −4.0% [−4.3, −3.7] | 1,600,544 bytes |
| Shared module | Native | −53.6% [−78.4, −0.0] | −30.8% [−32.3, −29.2] | 57,533 objects |
| Shared module and type | Native | −27.4% [−65.0, +50.6] | −34.1% [−34.7, −33.4] | 50,362 objects |

The ordinary fixture used 2,754,336 JVM bytes and 73,914 Native objects per
decode. Grouping by module and type cuts file size by 73.8% and allocations
by 41.9% and 31.9% respectively. Disabling the extension cost 64 bytes on
the JVM and two objects on Native relative to the old runtime. Process
instructions changed by +0.82% [+0.59, +1.06] on the JVM and −0.6%
[−7.9, +7.1] on Native. External load varied during this run. The wide time
intervals leave the ranking of the compact encodings open.

Kotlin/WASI and the compiler/UI guest have no clear decode-time benefit.
The CLI has five imports. Grouping them by module and type saved 76 bytes,
with an apparent warm-time reduction on both hosts but less than 1% change
in process instructions. The ordinary controls varied by more than those
instruction differences. Keep `compactImports` opt-in and avoid rewriting
existing inputs by default.

[Eight new process pairs](results/cli-confirm.csv) per host and encoding
did not reproduce the apparent CLI speedup. With the type form relative
to the new ordinary decoder, warm time was +3.9% [−23.1%, +40.2%] on
JVM and +10.1% [−33.8%, +82.9%] on Native. Process instructions were
unchanged on JVM and −1.5% [−2.9%, −0.2%] on Native. Use `run` with
`--series cli-confirm --cases cli --rounds 8` and the same builds.

## Draft language features

See the [feature matrix](../../kwasm-spec.md#32-feature-matrix) for the
exact proposal revisions. Each Core option defaults to false. Run the
[pinned proposal TCK](../../wasm-tck/README.md#proposal-corpora) with a
single proposal name per invocation. Use the same feature flags after
restoring a snapshot. WAT support is a test tool.

### Validation and numeric data

The dead-code rule applies within the current syntactic frame. A nested
block starts a new frame and checks its declared parameters even when
the outer frame has an unconditional transfer. Reachability for register
stack maps is tracked independently. The [paired inputs](../../wasm-tck/src/commonTest/kotlin/io/heapy/kwasm/tck/CorpusExecution.kt)
test the strict profile first, on the same 111 binaries. Core 3.0 accepts
one (case 88 uses polymorphic operands). Relaxed validation accepts 43
more. A dead branch in a void block cannot supply its parent's result.

`WatComposer.compose(source, numericData = true)` expands numeric data
before calculating an inline memory's page count. [Byte fixtures](../../wasm-wat/test/wasm/wat/WatNumericDataTest.kt)
cover active, passive and inline data, signed and unsigned boundaries,
NaN payloads and mixed strings and vectors. wasm-tools 1.264.0 parses
a leading parenthesized numeric item as an offset in a passive segment.
Prepend `""` for that comparison. kwasm accepts both spellings.

### Binary16

The [overview](https://github.com/WebAssembly/fp16/blob/c29bdf39fc848b4f6f3eeb42e4be8c027f7f0d8a/proposals/half-precision/Overview.md) and the [lowering](https://github.com/WebAssembly/fp16/blob/c29bdf39fc848b4f6f3eeb42e4be8c027f7f0d8a/proposals/half-precision/Lowering.md)
disagree about midpoint rounding. kwasm uses nearest-even, matching V8
13.6.233.17 in Node 24.24.0, including underflow and overflow. Arithmetic
NaNs use the canonical payload. Absolute value, negation and pseudo-min/max
preserve operand bits. The two non-saturating conversions at `0x14c` and
`0x14d` lack a defined out-of-range behavior and V8 rejects those encodings.
Keep them unavailable until [issue 5](https://github.com/WebAssembly/fp16/issues/5)
is resolved. The saturating forms are supported.

[Core tests](../../wasm-core/test/wasm/core/HalfPrecisionTest.kt) cover all
65,536 inputs and both sides of 63,488 signed midpoints. The [guest tests](../../wasm-tck/src/commonTest/kotlin/io/heapy/kwasm/tck/HalfPrecisionTest.kt)
use the raw results of 35 instructions. Recreate the reference on both V8 tiers.

```bash
node --experimental-wasm-fp16 --liftoff-only benchmarks/proposals/fp16.cjs
node --experimental-wasm-fp16 --no-liftoff benchmarks/proposals/fp16.cjs
```

### Rounding variants

`rounding-mode-control` provides 60 scalar operations. Arithmetic determines
the sign of the residual and corrects by at most one representable step.
Integer conversion rounds discarded bits directly. The draft's exact-zero
rule for sums selects negative zero for floor and positive zero otherwise.
No floating-point mode changes cross into a host call.

Run the pinned suite first. Its 85 assertions also check the independent
[exact rational oracle](rounding.py). Generate a second corpus with signed
zeros, subnormals, midpoints, overflow and reproducible random finite inputs.
The oracle uses integer square root for square-root bounds.

```bash
study=benchmarks/proposals
extra="$PWD/build/proposals/rounding-extra"
python3 "$study/rounding.py" wasm-tck/build/generated/tck/rounding-variants.json "$extra/extended.wast"
./gradlew -Pkwasm.validatedStackChecks=true -Pkwasm.tck.proposal=rounding-mode-control \
  -Pkwasm.tck.wastDir="$extra" -Pkwasm.tck.wasmTools="$WASM_TOOLS" \
  :tck:jvmTest :tck:macosArm64Test
```

### Multibyte array access

[Generate](array_access.py) seven numeric array types and compare each of 45
scalar and SIMD operations to ordinary linear memory. Each store checks
the resulting elements through `array.get`, including after a trapping store.
The module generator validates the bytes with wasm-tools 1.264.0. The assertions
are local differential tests. They do not count toward the upstream corpus.

```bash
extra="$PWD/build/proposals/multibyte-array-access"
python3 benchmarks/proposals/array_access.py "$extra" --tools "$WASM_TOOLS"
./gradlew -Pkwasm.validatedStackChecks=true -Pkwasm.tck.proposal=multibyte-array-access \
  -Pkwasm.tck.wastDir="$extra" -Pkwasm.tck.wasmTools="$WASM_TOOLS" \
  :tck:jvmTest :tck:macosArm64Test
```

### Acquire-release atomics

The IR retains the explicit order of a load, store, fence or read-modify-write.
The [cooperative executor](../threads/README.md) provides sequential consistency
for both ordering choices. The [publication test](../../wasm-tck/src/commonTest/kotlin/io/heapy/kwasm/tck/AcquireReleaseTest.kt)
changes the starting thread and quantum. It cannot characterize hardware
reordering between concurrent host threads. No parallel mode is enabled.
The WAT order follows the pinned draft, before the offset. Shared GC arrays
remain outside the supported profile.

### Compilation priorities

[Survey](results/hints.csv) the unmodified module-study inputs and the two
Preview 1 guest directories. The 78 distinct inputs total 105,167,736 bytes
with 549 custom sections. None contains `metadata.code.compilation_priority`,
`metadata.code.instr_freq` or `metadata.code.call_targets`. The runtime
retains these as opaque bytes. There is no reason to extend the execution
profile or retain byte offsets for speculative targets in these inputs.

[Priorities.kt](../module-study/src/jvmGenerator/kotlin/io/heapy/kwasm/study/Priorities.kt)
reads a single section only when the offline study requests `priority`.
The optimistic fixture orders the training profile by entries plus backedges,
assigns optimization buckets from the rounded negative base-2 logarithm
of each share, and keeps the original rank as the compilation priority.
Unlisted functions and `run_once` (127) are cold. Truncating the final
value must discard the entire selection. The module remains valid.

```bash
study=benchmarks/proposals
python3 "$study/compilation_hints.py" audit.csv "$inputs" "$rust_p1" "$c_p1"
python3 "$study/priority_study.py" build/priorities --prepare "$inputs" \
  --build original valid truncated --check priorities.csv
```

Use the [module study](../module-study/README.md) training step to supply
`guest.profile`. Only the correctness tests receive modified binaries.
The verifier compares generated Kotlin bytes after normalizing the module
digest and registry name. It checks every result, fuel total and actual
compiled entry against the matching unmodified input at a 16 KiB budget.

[All 48 comparisons](results/priorities.csv) passed on JVM and macOS
ARM64 combined. The intact fixture generated the same normalized source
as the offline profile. Missing or truncated hints reproduced the plain
Kotlin generator. On the compiler input this meant 16,009 vs 1,402 compiled
entries, while both executions spent 1,608,280 fuel units. The hinted
module made 476 compiled entries on scroll and none on layout. The
[unmodified guest measurements](../module-study/MODULES.md#profile-selection)
show why entry count alone cannot justify a default. Keep the priority
decoder in the study tooling.
