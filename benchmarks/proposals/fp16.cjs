// node --experimental-wasm-fp16 benchmarks/proposals/fp16.cjs
// Emit the expected results in HalfPrecisionTest. Each guest uses three inputs
// at addresses 0, 16, 32 and writes a scalar or vector at 48.
const assert = require("node:assert/strict")
const u32 = n => n < 128 ? [n] : [128 | n & 127, ...u32(n >>> 7)]
const section = (tag, bytes) => [tag, ...u32(bytes.length), ...bytes]
const i32 = n => [65, n]
const vector = address => [...i32(address), 253, 0, 4, 0]
const scalar = address => [...i32(address), 42, 2, 0]

function guest(op) {
    const body = [0, ...i32(48)]
    let bytes = 16
    if (op === 0x30) {
        body.push(...i32(0), 252, 48, 1, 0, 56, 2, 0)
        bytes = 4
    } else if (op === 0x31) {
        body.push(...scalar(0), 252, 49, 1, 0)
        bytes = 2
    } else {
        body.push(...(op === 0x120 ? scalar(0) : vector(0)))
        if (op === 0x122) body.push(...scalar(16))
        if (op >= 0x137 && op <= 0x144 || op >= 0x14e) body.push(...vector(16))
        if (op >= 0x14e) body.push(...vector(32))
        body.push(253, ...u32(op))
        if (op === 0x121 || op === 0x122) body.push(6)
        if (op === 0x121) {
            body.push(56, 2, 0)
            bytes = 4
        } else body.push(253, 11, 4, 0)
    }
    body.push(11)
    const source = Uint8Array.of(0, 97, 115, 109, 1, 0, 0, 0,
        ...section(1, [1, 96, 0, 0]),
        ...section(3, [1, 0]),
        ...section(5, [1, 0, 1]),
        ...section(7, [2, 1, 102, 0, 0, 1, 109, 2, 0]),
        ...section(10, [1, ...u32(body.length), ...body]))
    const {m, f} = new WebAssembly.Instance(new WebAssembly.Module(source)).exports
    const input = Buffer.from(m.buffer, 0, 48)
    return {input, invoke() { f(); return Buffer.from(m.buffer, 48, bytes) }}
}

const narrow = guest(0x31)
const widen = guest(0x30)
let finite = 0
for (let bits = 0; bits < 65536; ++bits) {
    widen.input.writeUInt16LE(bits)
    const f32 = widen.invoke().readFloatLE()
    if ((bits & 0x7c00) === 0x7c00) {
        assert.equal(Number.isNaN(f32), (bits & 1023) !== 0)
        continue
    }
    const e = bits >> 10 & 31
    const n = (bits & 1023) + (e ? 1024 : 0)
    assert.equal(f32, (bits & 32768 ? -n : n) * 2 ** (Math.max(1, e) - 25))
    narrow.input.writeFloatLE(f32)
    assert.equal(narrow.invoke().readUInt16LE(), bits)
    const half = 2 ** (Math.max(1, e) - 26)
    narrow.input.writeFloatLE(f32 + (bits & 32768 ? -half : half))
    assert.equal(narrow.invoke().readUInt16LE(), bits + (bits & 1))
    ++finite
}
console.error(process.version, process.versions.v8, finite, "finite, exact and midpoint")

const inputs = "01000080013c003e00bc00d2ff7b0004" +
    "003800c0013c0040003c00d2003800bc" +
    "00bc008002bc01400040003c00bc0080"
for (const op of [0x30, 0x31, 0x120, 0x121, 0x122, ...Array.from({length: 32}, (_, i) => 0x130 + i)]) {
    if (op === 0x14c || op === 0x14d) continue
    const {input, invoke} = guest(op)
    input.write(inputs, "hex")
    if (op === 0x31 || op === 0x120) input.writeFloatLE(1.00146484375)
    if (op === 0x122) input.writeFloatLE(-2.5, 16)
    if (op === 0x149) [65520, 1.00146484375, -0, 2 ** -24].forEach((x, i) => input.writeFloatLE(x, i * 4))
    if (op === 0x14a) [1 + 2 ** -11 + 2 ** -52, -1 - 3 * 2 ** -11 + 2 ** -52].forEach((x, i) => input.writeDoubleLE(x, i * 8))
    console.log(op.toString(16), invoke().toString("hex"))
}
