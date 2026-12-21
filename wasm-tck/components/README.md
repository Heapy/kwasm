# Component test inputs

The ordinary kwasm build uses checked-in bindings. To check upstream inputs,
install Python 3.10+ and use the same
[testsuite checkout as the Core tests](../README.md#pinned-scheduled-conformance-gate).

```sh
./gradlew :samples-wasi-cli:compileProductionExecutableKotlinWasmWasi
tool=$(bash scripts/prepare-wasm-tools.sh)
python3 scripts/wasi_components.py --tool "$tool" --testsuite /path/to/wasi-testsuite
```

The script checks [release artifacts](inputs.json) by SHA-256, resolves WIT
with wasm-tools and compares structural signatures, including resource owners,
against [stable WIT](stable.wit.txt). [Guest signatures](guests.wit.txt) cover
the exact patch versions in the corpus. Pass `--update` only when deliberately
updating fixtures. Review signature changes separately from version changes.

The [0.2 manifest](p2.json) covers a standalone component and Kotlin plus the
command adapter. The [0.3 manifest](p3.json) covers a pure async component and
44 fixtures from [wasi-testsuite](https://github.com/WebAssembly/wasi-testsuite).
An empty expectation object uses the upstream defaults. A runner must invoke
the specified export, even when the binary also exports an older world.

The manifests derive from the [WASI definitions](https://github.com/WebAssembly/WASI/blob/v0.3.3/LICENSE.md)
and [upstream fixtures](https://github.com/WebAssembly/wasi-testsuite/blob/caf3b66fa3457cc17156864d971387a7e9f5933b/LICENSE).
The guest binaries and the adapter stay in the local build directory.
