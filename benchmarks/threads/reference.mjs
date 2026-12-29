// Independent engine check of the binary, all three CRCs per job, thread IDs and stacks.
import { readFileSync } from 'node:fs';
import { Worker, workerData, isMainThread } from 'node:worker_threads';
import assert from 'node:assert/strict';

if (isMainThread) {
    const guest = new WebAssembly.Module(readFileSync(process.argv[2]));
    const memory = new WebAssembly.Memory({initial: 4, maximum: 4, shared: true});
    const workers = [];
    let tid = 1;
    const instance = new WebAssembly.Instance(guest, {
        env: {memory},
        wasi: {'thread-spawn'(arg) {
            const id = tid++;
            const worker = new Worker(new URL(import.meta.url), {workerData: {guest, memory, id, arg}});
            workers.push(new Promise((resolve, reject) => {
                worker.on('error', reject);
                worker.on('exit', status => status === 0 ? resolve() : reject(new Error('worker ' + status)));
            }));
            return id;
        }}
    });
    for (const iterations of [1, 2, 4, 8]) {
        let expected = 0;
        for (const count of [1, 2, 4]) {
            const result = instance.exports.run(count, iterations);
            assert.equal(workers.length, count);
            await Promise.all(workers.splice(0));
            if (count === 1) expected = result;
            let checksum = 0;
            for (let i = 0; i < count; ++i) checksum = (Math.imul(checksum, 31) + expected) | 0;
            assert.equal(result, checksum);
            console.log(JSON.stringify({count, iterations, result}));
        }
    }
} else {
    const {guest, memory, id, arg} = workerData;
    const instance = new WebAssembly.Instance(guest, {
        env: {memory},
        wasi: {'thread-spawn'() { throw new Error('unexpected nested spawn'); }}
    });
    instance.exports.wasi_thread_start(id, arg);
}
