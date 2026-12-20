# WebAssembly Core 3.0 verification

Tested revision [`9c91a44`](https://github.com/Heapy/kwasm/commit/9c91a44f11de20cbad50bcb572d9910209cacaef)
passed [pinned conformance](https://github.com/Heapy/kwasm/actions/runs/50662942309)
and [CI](https://github.com/Heapy/kwasm/actions/runs/50662946193).
The tables below preserve the counts and file digests after CI artifacts expire.
They describe this revision and corpus. Passing them cannot prove correctness
for every valid program.

## Results

Each Core column counts successful commands on 258 scripts. The first run uses
the default VM, the second uses a unit-cost callback to force the interpreter
to step individual instructions, and the third enables canonical arithmetic
NaNs. All runs had zero failures, exclusions and manifest errors. WASI counts
separate Preview 1 fixtures. The 15 Core runs executed 977,985 commands.
The additional WAT replay and supplemental checks below have separate counts.

| Target and job | Default | Stepped | Deterministic | WASI |
|---|---:|---:|---:|---:|
| [JVM 17 on Linux x64](https://github.com/Heapy/kwasm/actions/runs/50662942309/job/156332720581) | 65,199 | 65,199 | 65,199 | 72 |
| [Linux x64](https://github.com/Heapy/kwasm/actions/runs/50662942309/job/156332720581) | 65,199 | 65,199 | 65,199 | 72 |
| [Linux arm64](https://github.com/Heapy/kwasm/actions/runs/50662942309/job/156337990848) | 65,199 | 65,199 | 65,199 | 72 |
| [macOS arm64](https://github.com/Heapy/kwasm/actions/runs/50662942309/job/156332720322) | 65,199 | 65,199 | 65,199 | 72 |
| [iOS arm64 simulator](https://github.com/Heapy/kwasm/actions/runs/50662942309/job/156332720322) | 65,199 | 65,199 | 65,199 | 72 |

Kotlin 2.5.0, Gradle 9.9.4 and Temurin JDK 17. See the [tool revisions,
checksums and directory inventory](README.md#pinned-scheduled-conformance-gate)
and [reproduction commands](README.md#reproduce-the-pinned-run).
WABT converted 228 scripts, wasm-tools 1.264.0 converted 30. The
[gate](../scripts/verify-pinned-results.py) also checks the following evidence.

- The stepped corpus reached 493 execution opcodes on each platform.
  [RelaxedSimdTest](src/commonTest/kotlin/io/heapy/kwasm/tck/RelaxedSimdTest.kt)
  executes the four conversions only declared in upstream tests. The union
  covers 192 primary instructions, 31 GC, 18 FC and 256 SIMD instructions.
  Structural delimiters do not dispatch. Supplemental tests do not inflate
  the official command counts.
- JVM replay passed 65,199 commands after kwasm composed 2,134 text modules.
  The gate also checked 509 malformed SIMD text assertions and 32 alternative
  result sets. Negative assertions and binary modules still use the converter
  assets. The WAT composer is a test helper with this measured scope.
- Wasmtime 45.0.0 provided independent results for 10,450 fixed-width SIMD
  cases covering all 236 opcodes, including bounds traps and memory contents.

## Transfer evidence

All six byte sequences matched on the five targets. CI restored Apple
captures on JVM, Linux x64 captures on arm64 and the [arm64 captures back
on x64](https://github.com/Heapy/kwasm/actions/runs/50662942309/job/156341580002).
Receivers resume real guest calls and check results, storage and fuel.
The store starts with an empty code cache. The [local transfer check](README.md#transfer-snapshots)
also restored the matching JVM and macOS files in the iOS simulator.

| Capture | Bytes | SHA-256 |
|---|---:|---|
| `portable.bin` | 519 | `3660738282555fb8cffb6add473f5fc068d48618cc8d024a7643fdaaf81eb8df` |
| `vector.bin` | 65,887 | `4a5475c56d6b79e2e3ebf993c9b92bbd5e6d2fadd921fc035b84369e92ad6898` |
| `memory64.bin` | 65,895 | `ca4bd12a38a0327f9ddb09ef0ee55b5d37eaf588eaff1766ff97c33ac39fb28a` |
| `pause.bin` | 372 | `6022490353533f3da202ec599bf2ef9d83a02ccf6468f989d075bea193c6be6b` |
| `fuel.bin` | 372 | `207beda510d5e49a092e43fd5f22d6df20e170eb05b193b76fc948e29bc303e3` |
| `import.bin` | 380 | `6cb1525a0303af61f9efa4fecc9d54e98fdf1e105196ddcdd4ba0cb16117d47e` |

## Semantic audit

The [Core rules](https://webassembly.github.io/spec/core/) define semantics.
The [`wg-3.0` tests and interpreter](https://github.com/WebAssembly/spec/tree/9d36019973201a19f9c9ebb0f10828b2fe2374aa)
fix the comparison inputs. The following checks complement the corpus.

| Rules and implementation | Additional checks |
|---|---|
| [Binary format](https://webassembly.github.io/spec/core/binary/index.html) · [Decoder](../wasm-core/src/io/heapy/kwasm/binary/Decoder.kt) | [LEB128, UTF-8, section order, data count, abstract heap types and high indices](../wasm-core/test/wasm/core/DecoderTest.kt). [Immutable custom sections](../wasm-core/test/wasm/core/ByteReaderTest.kt) and [optional names](../wasm-core/test/wasm/core/NameSectionTest.kt). |
| [Types and matching](https://webassembly.github.io/spec/core/valid/types.html) · [Type relations](../wasm-core/src/io/heapy/kwasm/binary/TypeRelations.kt) | [Recursive groups](../wasm-core/test/wasm/core/RecursiveTypeGroupTest.kt), [different module index spaces and subtype chains](../wasm-core/test/wasm/core/TypeRelationsTest.kt), [limits and table imports](../wasm-core/test/wasm/core/AddressWidthTest.kt). |
| [Validation](https://webassembly.github.io/spec/core/valid/instructions.html) · [Validator](../wasm-core/src/io/heapy/kwasm/binary/Validator.kt) | [Unreachable operands](../wasm-core/test/wasm/core/GcArrayExecutionTest.kt), [non-null locals](../wasm-core/test/wasm/core/LocalInitializationTest.kt), [vector immediates, lanes, branch types and complete memory ranges](src/commonTest/kotlin/io/heapy/kwasm/tck/SimdBoundaryTest.kt). |
| [Instantiation](https://webassembly.github.io/spec/core/exec/modules.html) · [Instance](../wasm-core/src/wasm/core/Instance.kt) | [Validate imports before effects, evaluate element expressions before applying segments and check each active segment atomically](../wasm-core/test/wasm/core/ExecutionTest.kt). [Function aliases](../wasm-core/test/wasm/core/FunctionAliasTest.kt) and [shared globals](../wasm-core/test/wasm/core/RegisterGlobalTest.kt) retain identity. |
| [Numbers](https://webassembly.github.io/spec/core/exec/numerics.html) · [scalar](../wasm-core/src/wasm/core/NumericInstructions.kt) and [vector](../wasm-core/src/wasm/core/SimdInstructions.kt) execution | [Integer corners and float conversions](../wasm-core/test/wasm/core/NumericTest.kt), [raw NaN payloads through recovery](../wasm-snapshot/src/commonTest/kotlin/io/heapy/kwasm/snapshot/SnapshotContinuationTest.kt), [all 256 SIMD instructions versus stepping](../wasm-core/test/wasm/core/VectorRegisterTest.kt). |
| [Execution and traps](https://webassembly.github.io/spec/core/exec/instructions.html) · [Interpreter](../wasm-core/src/wasm/core/Interpreter.kt) | [Branches and loops](../wasm-core/test/wasm/core/I32ControlDifferentialTest.kt), [calls and tail transfers](../wasm-core/test/wasm/core/CallTransferTest.kt), [GC, casts and EH](../wasm-core/test/wasm/core/GcEhExecutionTest.kt), [table operations](../wasm-core/test/wasm/core/TableOperationsTest.kt), [bulk and large memory](../wasm-core/test/wasm/core/LargeMemoryTest.kt), [fault PCs](../wasm-core/test/wasm/core/PlannedTrapAttributionTest.kt). |
| [Register execution](../wasm-core/EXECUTION.md) | [Live scalars and vectors across a successful access](../wasm-core/test/wasm/core/VectorRegisterTest.kt), [replay after a failed guard](../wasm-core/test/wasm/core/VectorFusionTest.kt) and [immediate reentry after restoration](../wasm-core/test/wasm/core/VectorKernelTest.kt). |

For `i32x4.relaxed_dot_i8x16_i7x16_add_s`, the [intermediate width](https://webassembly.github.io/spec/core/exec/numerics.html#op-vextternop)
and [signed dot product](https://webassembly.github.io/spec/core/exec/numerics.html#op-ivrelaxed-dot)
both use choice zero. Each pair wraps at 16 bits before sign extension.
For four products of −128 by −128 and an accumulator of −1, the result is
−65,537. The [pinned OCaml interpreter](https://github.com/WebAssembly/spec/blob/9d36019973201a19f9c9ebb0f10828b2fe2374aa/interpreter/exec/v128.ml#L428-L440)
accumulates directly in 32 bits and returns +65,535. The supplemental
[profile tests](src/commonTest/kotlin/io/heapy/kwasm/tck/RelaxedSimdTest.kt)
cover this case and overflow in either pair separately.

## Local IR checks

At the same runtime revision on Apple silicon, the [IR scan](../benchmarks/tools/ir-check/Check.kt)
matched cached and on-demand SSA fingerprints and verified the register
maps for schedules A–D. JVM and macOS arm64 produced identical output.
The totals below count each eligible body once. The scan covers binary
`module` commands in both SIMD directories and excludes negative assertions.
Running the JVM gate with `-Pkwasm.vectorFusion=false` also passed all
three modes, WAT replay and the Wasmtime comparison.

After the [pinned run](README.md#reproduce-the-pinned-run), use the
[Kotlin 2.5.0 compilers](../benchmarks/REGISTER_STUDY.md) and JDK 17 from
the project root. Set `KOTLINC_NATIVE` to the Native compiler path if needed.

```bash
python3 - <<'PY'
import json, subprocess
from pathlib import Path

root = Path("wasm-tck/build/generated/tck")
modules = [
    path.parent / cmd["filename"]
    for folder in ("relaxed-simd", "simd")
    for path in sorted((root / folder).glob("*.json"))
    for cmd in json.loads(path.read_bytes())["commands"]
    if cmd["type"] == "module" and cmd["filename"].endswith(".wasm")
]
assert len(modules) == 482
out = subprocess.check_output(["bash", "benchmarks/tools/ir-check/run.sh", *modules], text=True)
rows = [dict(field.split("=", 1) for field in line.split()[1:]) for line in out.splitlines()]
assert len(rows) == len(modules)
assert sum(int(row["graphs"]) for row in rows) == 1724
assert sum(int(row["plans"]) for row in rows) == 1654
PY
```

## Scope and limits

- Use the [address-width rules](https://webassembly.github.io/spec/core/valid/types.html#valid-memtype)
  for memory and table limits. The pinned [reference validator](https://github.com/WebAssembly/spec/blob/9d36019973201a19f9c9ebb0f10828b2fe2374aa/interpreter/valid/valid.ml)
  agrees. The old SpecTec text in the tag hard-codes the i32 bounds.
  The harness permits full-width declarations and guards allocations separately.
  Normal [validation](../wasm-core/src/io/heapy/kwasm/binary/Validator.kt)
  defaults to ten million table elements. Runtime storage has a signed
  `Int` table size and a [store-wide memory ceiling](../README.md#store-limits-and-lifecycle)
  of 2⁴⁷ − 1 pages. Host resources and configured budgets can impose lower limits.
- [Android](https://github.com/Heapy/kwasm/actions/runs/50662946193/job/156330619152)
  passed 810 host tests on JDK 17. [iOS devices](https://github.com/Heapy/kwasm/actions/runs/50662946193/job/156330619197)
  have compile coverage. The results above cover neither Android devices nor physical iPhones.
- [Kotlin/Wasm interoperability](../wasm-bindgen-runtime/KOTLIN_WASM_COMPATIBILITY.md)
  covers Kotlin 2.5.0 and 2.4.21 with both exception encodings on JVM and
  Linux x64. The [four CI rows](https://github.com/Heapy/kwasm/actions/runs/50662946193/job/156329591717)
  include legacy EH separately from Core. [Wide Arithmetic](../kwasm-spec.md#32-feature-matrix)
  is opt-in. Shared memory, threads, guest stack switching and the Component Model
  are outside this result. WASI has its own fixture set.
- The [common register VM](../wasm-core/EXECUTION.md) accelerates eligible
  numeric regions and falls back to the interpreter. These conformance
  results use portable Kotlin on JDK 17 and Kotlin/Native. The [separate study](../benchmarks/vector-study/)
  tests intrinsics and generated code. The Core gate requires neither the
  Vector API nor a JIT. This revision supports one Relaxed SIMD profile.
  Every implementation choice is zero from entry. Capture and restore
  [require canonical arithmetic NaNs](../wasm-snapshot/src/commonMain/kotlin/io/heapy/kwasm/snapshot/Snapshot.kt).
  Restore rejects unknown feature flags and incompatible limits. Imports
  must be deterministic for replay.
