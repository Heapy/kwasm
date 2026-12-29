// Narrow bindings for the pinned workloads. Unknown host calls invalidate a trial.
import { readFileSync } from 'node:fs';
import { strict as assert } from 'node:assert';
import { hrtime } from 'node:process';

const [name, preheat, batches, operations, mode, trace] = process.argv.slice(2);
const file = {
    cli: 'KWASM_CLI_GUEST', 'kotlin-echo': 'KWASM_KOTLIN_GUEST', kotlin: 'KWASM_KOTLIN_GUEST',
    layout: 'KWASM_STUDY_GUEST', scroll: 'KWASM_STUDY_GUEST', compile: 'KWASM_STUDY_GUEST',
    coremark: 'KWASM_COREMARK_WASM', plugin: 'KWASM_PLUGIN_MODULE',
}[name];
const bytes = readFileSync(process.env[file]);
const now = hrtime.bigint;
const [warmups, samples, count] = [preheat, batches, operations].map(Number);
assert(mode === 'fixed' && count > 0 && warmups >= 0 && samples >= 0);
assert(name !== 'cli' || !(warmups || samples));
const placements = [];

function hash(length, element, seed) {
    for (let i = 0; i < length; i++) seed = (Math.imul(seed, 31) + element(i)) | 0;
    return seed;
}

function integer(n) {
    const value = Buffer.alloc(4);
    value.writeUInt32LE(n);
    return value;
}

function echoes(guest, memory) {
    guest.__kwasm_bindgen_install_test_routes_v1();
    const inputs = ['', 'alpha', 'Привет, κόσμε 👋', '東京'.repeat(128)].map(text => {
        const value = Buffer.from(text);
        return Buffer.concat([Buffer.from('KWAB'), integer(1), integer(1), Buffer.from([6]), integer(value.length), value]);
    });
    function echo(input) {
        const boundary = Buffer.from('test:wasm-compiler');
        const fn = Buffer.from('echo');
        const request = Buffer.concat([Buffer.from('KWRQ'), integer(1), integer(boundary.length), integer(fn.length),
            integer(input.length), boundary, fn, input]);
        const ptr = guest.__kwasm_bindgen_alloc_v1(request.length) >>> 0;
        try {
            memory().set(request, ptr);
            const packed = guest.__kwasm_bindgen_invoke_v1(ptr, request.length);
            const result = Number(packed & 0xffffffffn), size = Number(packed >> 32n);
            assert.equal(size, input.length);
            assert(result + size <= ptr || ptr + request.length <= result);
            try {
                const copy = Buffer.from(memory().subarray(result, result + size));
                assert(copy.equals(input));
                return hash(copy.length, i => copy.readInt8(i), 1);
            } finally {
                guest.__kwasm_bindgen_free_v1(result, size);
            }
        } finally {
            guest.__kwasm_bindgen_free_v1(ptr, request.length);
        }
    }
    return () => inputs.reduce((code, input) => code * 31 + echo(input), 0);
}

// Same batch boundary as PluginBatch. A call may grow memory between imports.
function compilerBatch(memory) {
    const graph = readFileSync(process.env.KWASM_PLUGIN_GRAPH);
    const expected = readFileSync(process.env.KWASM_PLUGIN_LABELS);
    let reading = false, reply = null;
    return {
        compiler: {
            graph(ptr, length) {
                assert(!reading && reply === null && length === graph.length);
                memory().set(graph, ptr >>> 0);
                reading = true;
            },
            components(ptr, length) {
                assert(reading && reply === null && length >= 4 && length <= graph.length && length % 4 === 0);
                reply = Buffer.from(new Uint8Array(memory().buffer, ptr >>> 0, length));
                reading = false;
            },
        },
        run(guest) {
            assert(!reading && reply === null);
            assert.equal(guest.analyze(graph.length), undefined);
            assert(!reading && reply !== null && reply.equals(expected), 'unexpected component labels');
            const result = hash(reply.length, i => reply.readInt8(i), 1);
            reply = null;
            return result;
        },
    };
}

function prepare() {
    const args = (name === 'cli' ? ['command.wasm', '13', '29'] : ['guest.wasm']).map(s => Buffer.from(s + '\0'));
    let guest, ticks = 0n, placed = 0, geometry = 0;
    const memory = () => Buffer.from(guest.memory.buffer);
    const out = [], err = [];
    // The pinned guests initialize kotlin.random once with Random(0).nextBytes(8).
    let seed = Buffer.from('2cc2b48c50aefe53', 'hex');
    function place(a, b, c, d, e) {
        placed++;
        for (const n of [a, b, c, d, e]) geometry = (Math.imul(31, geometry) + n) | 0;
    }
    function unused() { throw new Error('unexpected guest import'); }
    const imports = {
        env: {clock_ms() { const n = ticks; ticks += 10000n; return n; }},
        ui: {place: trace === 'trace' ? (...values) => { placements.push(values); place(...values); } : place},
        'kwasm:bindgen/v1': {begin: unused, finish: unused},
        wasi_snapshot_preview1: {
            random_get(address, size) {
                assert(seed && seed.length === size, 'unexpected random request');
                memory().set(seed, address);
                seed = null;
                return 0;
            },
            poll_oneoff: unused,
            args_sizes_get(count, size) {
                memory().writeUInt32LE(args.length, count);
                memory().writeUInt32LE(args.reduce((n, arg) => n + arg.length, 0), size);
                return 0;
            },
            args_get(table, data) {
                const mem = memory();
                for (const arg of args) {
                    mem.writeUInt32LE(data, table);
                    table += 4;
                    mem.set(arg, data);
                    data += arg.length;
                }
                return 0;
            },
            clock_time_get(id, _, address) {
                assert(id === 0 || id === 1);
                memory().writeBigUInt64LE(0n, address);
                return 0;
            },
            fd_write(descriptor, vectors, count, result) {
                assert(descriptor === 1 || descriptor === 2);
                const dest = descriptor === 1 ? out : err;
                const mem = memory();
                let n = 0;
                for (let i = 0; i < count; i++) {
                    const address = mem.readUInt32LE(vectors + i * 8);
                    const length = mem.readUInt32LE(vectors + i * 8 + 4);
                    if (length) dest.push(Buffer.from(new Uint8Array(mem.buffer, address, length)));
                    n += length;
                }
                mem.writeUInt32LE(n, result);
                return 0;
            },
        },
    };
    const batch = name === 'plugin' ? compilerBatch(memory) : null;
    if (batch) imports.compiler = batch.compiler;
    guest = new WebAssembly.Instance(new WebAssembly.Module(bytes), imports).exports;
    switch (name) {
        case 'plugin': return () => batch.run(guest);
        case 'compile': return () => guest.compile(8675309);
        case 'layout':
        case 'scroll': return () => {
            placed = geometry = 0;
            assert.equal(guest.layout(1200, 187, name === 'scroll' ? 192 : 0), 119);
            assert.equal(placed, 119);
            return geometry;
        };
        case 'coremark': {
            const pointer = memory().readInt32LE(812);
            assert(pointer > 0 && memory().readInt32LE(pointer) === 0);
            memory().writeInt32LE(100, pointer);
            return () => {
                const score = guest.run();
                assert.equal(score, 10);
                return new Int32Array(Float32Array.of(score).buffer)[0];
            };
        }
        case 'cli': return () => {
            guest._start();
            assert.equal(Buffer.concat(out).toString(), 'sum = 42\n');
            assert.equal(err.length, 0);
            return 42;
        };
        case 'kotlin': return () => {
            out.length = err.length = 0;
            guest.startUnitTests();
            const text = Buffer.concat(out).toString() + Buffer.concat(err).toString();
            assert(text.includes('KotlinWasmCompatibilityCorpusTest') && text.includes('KWASM_KOTLIN_WASM_WASI_HELLO'));
            assert(text.includes('testFinished') && !text.includes('testFailed'));
            return hash(text.length, i => text.charCodeAt(i), 0);
        };
        case 'kotlin-echo': return echoes(guest, memory);
        default: throw new Error(name);
    }
}

const start = now();
const run = prepare();
const ready = now();
const expected = run();
const first = now();
console.log('V8 name=%s bytes=%s result=%s setupNs=%s coldNs=%s', name, bytes.length, expected,
            String(ready - start), String(first - ready));
if (trace === 'trace') console.log('PLACEMENTS ' + JSON.stringify(placements));
for (let i = 0; i < warmups + samples; i++) {
    const before = now();
    for (let n = 0; n < count; n++) assert.equal(run(), expected);
    const elapsed = now() - before;
    if (i >= warmups) console.log('SAMPLE count=%s elapsedNs=%s', count, String(elapsed));
}
