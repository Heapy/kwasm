// Run after :bindgen-api:jvmTest. Supply the actual JS loader memory and a deterministic host.
import assert from "node:assert/strict"
import { readFile } from "node:fs/promises"

const dir = new URL("../wasm-bindgen-api/build/compileSync/wasmJs/test/testDevelopmentExecutable/kotlin/", import.meta.url)
const { importObject } = await import(new URL("kwasm-bindgen-api-test.import-object.mjs", dir))
const module = new WebAssembly.Module(await readFile(new URL("kwasm-bindgen-api-test.wasm", dir)), {
    builtins: ["js-string"], importedStringConstants: "'",
})
const memory = importObject.intrinsics.memory
const bytes = () => new Uint8Array(memory.buffer)
// KWAB v1, one i32 result with the value 42.
const response = Buffer.from("4b5741420100000001000000012a000000", "hex")
let calls = 0
const { exports: guest } = new WebAssembly.Instance(module, {
    ...importObject,
    "kwasm:bindgen/v1": {
        begin(pointer, size) {
            assert.equal(Buffer.from(bytes().slice(pointer, pointer + 4)).toString(), "KWRQ")
            assert.ok(size > 20)
            ++calls
            return BigInt(response.length) << 32n | 1n
        },
        finish(id, pointer, capacity) {
            assert.equal(id, 1)
            assert.ok(capacity >= response.length)
            bytes().set(response, pointer)
            return response.length
        },
    },
})
const alloc = guest.__kwasm_bindgen_alloc_v1
const free = guest.__kwasm_bindgen_free_v1
guest.__kwasm_bindgen_install_test_routes_v1()
const held = alloc(48)
bytes().fill(27, held, held + 48)
assert.throws(() => free(held, 47))
const other = alloc(5)
assert.ok(other >= held + 48 || other + 5 <= held)
free(other, 5)
assert.equal(guest.__kwasm_bindgen_host_round_trip_v1(), 42)
assert.equal(calls, 1)
assert.deepEqual(bytes().slice(held, held + 48), new Uint8Array(48).fill(27))
free(held, 48)

// KWRQ v1 with empty arguments for test:raw/echo.
const request = Buffer.concat([
    Buffer.from("4b57525101000000080000000400000000000000", "hex"),
    Buffer.from("test:rawecho"),
])
const source = alloc(request.length)
bytes().set(request, source)
const packed = guest.__kwasm_bindgen_invoke_v1(source, request.length)
assert.equal(packed >> 32n, 0n)
const empty = Number(packed & 0xffff_ffffn)
assert.ok(empty < source || empty >= source + request.length)
free(source, request.length)
const next = alloc(1)
assert.notEqual(next, empty)
free(empty, 0)
free(next, 1)
console.log("Wasm/JS passed wrong-size free, 48-byte buffer preservation and empty response checks")
