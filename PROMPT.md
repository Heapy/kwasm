/goal Continue developing kwasm as a high-performance WebAssembly runtime for the JVM and Kotlin/Native.

Work autonomously until you complete the tasks below. Keep the current approach to research, implementation, correctness checks and comparative benchmarking.

## Order of work

1. Finish AOT-JIT-PLAN.md, including the remaining measurements, code generator comparisons and architectural decisions. Verify the implementation status of each item. Repeat completed experiments only when there is a technical reason to do so.

2. Review the results from the separate experimental branch `study/register-calls` in `projects/register-calls/benchmarks/register-calls/`. Compare them with the current architecture and AOT/JIT results. Decide which ideas to adopt, adapt or discard. Avoid porting the experimental implementation wholesale.

3. Implement OPTIMIZING-COMPILER-PLAN.md in full. Start with items 01–03, then proceed through 04–08, 09–11 and 12–15. Adjust the sequence and scope of individual items if measurements or architectural analysis reveal a more promising approach.

4. Then work through WASM-PLAN.md in the following order.

   - Compact Import Section
   - Custom Page Sizes
   - Stack Switching
   - Custom Descriptors
   - Core Threads with cooperative execution
   - Remaining Component Model and WASI tasks
   - Other Core and WAT extensions, prioritized by specification maturity and practical value

Evaluate parallel execution for Core Threads in a separate architectural study. Implement proposals from the watchlist in WASM-PLAN.md only when there is a demonstrated need.

## Priorities

We are building a world-class runtime. Evaluate decisions against four primary workloads.

- Compiler plugins and Kotlin/Native compiler workloads.
- A desktop application platform with dynamically loaded UI and bindings to native APIs.
- Stateful server functions with suspension, persistence and recovery.
- Scripts compiled to Wasm and run by a Kotlin/Native CLI host.

Pay particular attention to real Kotlin/Wasm guests, Wasm GC, reference types, interprocedural optimizations, call overhead and transitions between execution tiers.

There are no backward compatibility requirements for APIs, internal formats or snapshots from earlier revisions. Prioritize correctness, performance, simplicity and room for future development. Revisit existing decisions when necessary and remove superseded code.

## How to work

- Start each substantial phase by reviewing the current implementation, prior research, profiles and experimental results.
- Formulate testable hypotheses. Explore alternatives when an architectural choice could materially affect the outcome.
- Test the riskiest assumptions with small prototypes first. Integrate approaches supported by the evidence into the main architecture.
- Treat the plans as working documents. Update them as you progress, mark completed items and record changes in direction.
- When an experiment disproves a hypothesis, document the result and pursue the next promising alternative.
- Require evidence of benefit before enabling an optimization by default.
- Move on to the next phase without stopping for confirmation.
- Investigate and fix related problems that materially affect the current phase.
- Avoid endless tuning of a single microbenchmark. Weigh the value to real programs against maintenance costs.
- Preserve independent changes made by other working sessions.

## Performance

Continue using the existing comparative benchmarking methodology.

- Measure the JVM and Kotlin/Native separately.
- Use real guest programs and unmodified input modules for final comparisons.
- Compare the original implementation, the new build with the optimization disabled and each experimental variant.
- Measure cold startup, warmup, steady-state performance, compilation cost and code reuse separately.
- Track retired CPU instructions, allocations, RSS, code size, distribution size, optimized execution coverage, transition frequency and reasons for rejection.
- Use independent processes, alternate the order of variants and report paired comparisons with confidence intervals.
- Keep diagnostic counters out of the main timing runs.
- Verify that significant findings are reproducible and investigate regressions.
- Compare against Chasm and other suitable implementations under comparable conditions.
- Preserve reproducible scripts, results and measurement conditions.

Judge an optimization primarily by how much it reduces end-to-end execution time for a real program, including all overhead. Use AOT/JIT coverage, instruction counts and the number of optimized functions as diagnostic metrics.

## Correctness

Preserve the following properties across all execution tiers.

- WebAssembly semantics and the existing compatibility profile.
- Exact fuel accounting and the order of observable effects.
- Correct traps, program counters, operand stacks and guest frames.
- Pause, cancellation, suspension and safe re-entry.
- Snapshot portability between the JVM and Kotlin/Native and between ARM64 and x64 at the same revision.
- The ability to restore a snapshot without compiled code or profiles on the receiving host.

Use differential testing against the single-step interpreter, stack map verification, the pinned TCK and tests with `validatedStackChecks` enabled.

Verify that tests actually exercise the optimized path under study.

## Architectural decisions

Prefer mechanisms shared by the register VM, AOT and JIT. Keep it possible to ship a minimal runtime without optional compilers or platform dependencies.

Do not tie optimizations to names, function indices or the structure of a particular benchmark guest.

When platforms need different strategies, use measurements to decide separately for the JVM and Kotlin/Native.

## Completion criteria

For each phase, deliver the following.

- An implementation or an evidence-based decision to reject a particular approach.
- Correctness and regression checks.
- Comparative measurements for changes that affect performance.
- Updated documentation and plans, including known limitations.
- A clear decision to enable the implementation by default, keep it experimental or remove it.

Work methodically, thoroughly and autonomously. Pursue a better technical solution when you can justify departing from the original proposal.

Report significant results, problems and changes in direction regularly. Make routine technical decisions independently.
