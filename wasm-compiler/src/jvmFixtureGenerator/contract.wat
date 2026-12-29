(module
  (type $unary (func (param i32) (result i32)))
  (import "env" "host" (func $host (type $unary)))
  (memory (export "mem") 1)
  (global $effects (export "effects") (mut i32) (i32.const 0))
  (table (export "targets") 1 funcref)
  (elem (i32.const 0) func $leaf)
  (func $leaf (export "leaf") (type $unary)
    local.get 0 i32.const 3 i32.mul)
  (func $bridge (type $unary)
    memory.size drop local.get 0 call $leaf)
  (func (export "mixed") (type $unary)
    i32.const 5 local.get 0 call $bridge i32.add)
  (func (export "direct") (type $unary)
    local.get 0 call $leaf i32.const 1 i32.add)
  (func (export "indirect") (type $unary)
    local.get 0 i32.const 0 call_indirect (type $unary) i32.const 1 i32.add)
  (func $inner (type $unary)
    global.get $effects i32.const 1 i32.add global.set $effects
    i32.const 5 local.get 0 i32.store
    i32.const 100
    local.get 0
    if (result i32)
      i32.const 8 local.get 0 call $host i32.add
    else
      i32.const 15
    end
    i32.add i32.const 5 i32.load i32.add)
  (func (export "outer") (type $unary)
    i32.const 3 local.get 0 call $inner i32.add)
  (func $loop (export "loop") (param i32 i32 i32) (result i32) (local i32)
    (loop
      global.get $effects i32.const 1 i32.add global.set $effects
      local.get 0 i32.load offset=1
      local.get 0 i32.load16_u offset=2 i32.add
      local.get 2 i32.const 3 i32.mul i32.add local.set 3
      local.get 0 local.get 3 i32.store offset=2
      local.get 0 i32.const 2 i32.add local.tee 0 local.get 1 i32.lt_u br_if 0)
    local.get 3)
  (func (export "nested") (type $unary)
    i32.const 42
    block (result i32)
      i32.const 1 local.get 0 i32.const 7 call $loop
    end
    i32.add)
  (func (export "div") (param i32 i32) (result i32)
    local.get 0 global.set $effects
    i32.const 3 local.get 0 local.get 1 i32.div_s i32.add)
  (func (export "wide") (param i64 i64) (result i64)
    local.get 0 local.get 1 i64.rotl
    local.get 0 local.get 1 i64.rem_s i64.xor)
  (func (export "paged") (param i32) (result i32)
    local.get 0 local.get 0 i32.load i32.const 1 i32.add i32.store
    local.get 0 i32.load)
  (func (export "arms") (param i32) (result i32)
    i32.const 2 local.get 0
    if (result i32)
      local.get 0 call $leaf
    else
      i32.const 5 global.set $effects
      unreachable
    end
    i32.add)
  (func (export "drop") (param i32) (result i32 i64)
    (block (result i32 i64)
      i32.const 10 i32.const 20 i64.const 30 local.get 0 br_if 0
      drop drop i64.const 40))
  (func (export "choose") (param i32) (result i32)
    (block (result i32)
      (block (result i32)
        i32.const 42 local.get 0 br_table 1 0)
      i32.const 1 i32.add))
  (func $recur (export "recur") (param i32) (result i32)
    local.get 0 i32.eqz
    if (result i32)
      i32.const 0
    else
      local.get 0 local.get 0 i32.const 1 i32.sub call $recur i32.add
    end)
  (global $factor i32 (i32.const 5))
  (func $peek (type $unary)
    local.get 0 i32.load16_u offset=1 local.get 0 i32.load8_u i32.add)
  (func (export "read") (type $unary)
    i32.const 1 global.set $effects local.get 0 call $peek)
  (func (export "pair") (type $unary)
    local.get 0 i32.load local.get 0 call $peek i32.add)
  (func (export "fold") (result i32)
    global.get $factor i32.const 2 i32.add call $leaf)
  (func (export "inlineLoop") (type $unary) (local i32)
    (loop
      local.get 1 local.get 0 call $leaf i32.add local.set 1
      local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0)
    local.get 1)
  (func (result i32) i32.const 42)
)
