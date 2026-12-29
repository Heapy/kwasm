# kwasm engineering priorities

kwasm is experimental. There are no production deployments or persisted user snapshots.
There is no API or snapshot compatibility requirement. Make breaking changes whenever
they improve correctness, simplicity, performance, or product quality. Reconsider existing
design choices on their merits. Remove superseded code, update callers, tests and docs
together, and keep snapshots portable across supported targets at the current revision.

Aim for a best-in-class WebAssembly runtime on both JVM and Kotlin/Native. Measure both
targets and use real guest programs when making performance or architecture decisions.
Check changes against the [runtime invariants](kwasm-spec.md#44-runtime-invariants).
Evaluate designs against these four intended workloads.

- Compiler plugins and Kotlin/Native compiler workloads.
- A desktop app platform with dynamically loaded UI and host bindings to native APIs and widgets.
- Stateful server functions with suspension, persistence and recovery.
- Scripts compiled to Wasm and run by a Kotlin/Native command-line host.
