# Component test inputs

The ordinary kwasm build uses checked-in bindings. To check upstream inputs,
install Python 3.10+, Cargo with Rust 1.94 and JDK 17. Use the same
[testsuite checkout as the Core tests](../README.md#pinned-scheduled-conformance-gate).

```sh
./gradlew :samples-wasi-cli:compileProductionExecutableKotlinWasmWasi
tool=$(bash scripts/prepare-wasm-tools.sh)
python3 scripts/wasi_components.py --tool "$tool" --testsuite /path/to/wasi-testsuite
python3 scripts/check_wasi_reference.py
./gradlew :tck:jvmTest --tests '*ConfiguredWasiTestsuite*' \
  -Pkwasm.wasi.testsuiteDir=/path/to/wasi-testsuite \
  -Pkwasm.wasi.componentsDir="$PWD/build/wasi-components/suite"
```

The script checks [release artifacts](inputs.json) by SHA-256, resolves WIT
with wasm-tools and compares structural signatures, including resource owners,
against [stable WIT](stable.wit.txt). [Guest signatures](guests.wit.txt) cover
the exact patch versions in the corpus. Pass `--update` only when deliberately
updating fixtures. Review signature changes separately from version changes.

The [0.2 manifest](p2.json) covers a standalone command, Kotlin with the command
adapter and the [Kotlin HTTP sample](https://github.com/Kotlin/sample-wasi-http-kotlin/tree/9fa5b53c74046a27f3f3e15e743832d2ba57dfb3).
The script builds the pinned Kotlin generator with Cargo and checks the SHA-256
of the complete proxy before reusing a cached copy. The [0.3 manifest](p3.json)
covers a minimal async command, a [0.3.3-only command](pure-p3.wat), a dual-version command, a [middleware](worlds/middleware.wat) compiled
against the 0.3.3 HTTP world and
44 fixtures from [wasi-testsuite](https://github.com/WebAssembly/wasi-testsuite).
An empty expectation object uses the upstream defaults. A runner must invoke
the specified export, even when the binary also exports an older world.

The reference driver uses versioned WAVE calls and loopback HTTP with
absolute request URIs. It grants networking only for checksum-verified socket
fixtures. `reference.json` distinguishes failures from the unsupported
middleware composition in Wasmtime 49.0.1. kwasm runs the middleware with
an explicit downstream handler. The [transfer guest](abi/portable-component.wat)
also uses only 0.3.3 interfaces. It covers shared Core storage, a timer, a
resource destructor and an acknowledged write.

The manifests derive from the [WASI definitions](https://github.com/WebAssembly/WASI/blob/v0.3.3/LICENSE.md)
and [upstream fixtures](https://github.com/WebAssembly/wasi-testsuite/blob/caf3b66fa3457cc17156864d971387a7e9f5933b/LICENSE).
The guest binaries and the adapter stay in the local build directory.
