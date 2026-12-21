(component
  (core module $memory
    (memory (export "memory") 1 32)
    (global $n (mut i32) (i32.const 0))
    (func (export "count") (result i32) global.get $n)
    (func (export "free") (param i32)
      global.get $n i32.const 1 i32.add global.set $n
      local.get 0 i32.const -1 i32.store)
    (func (export "allocate") (param i32 i32 i32 i32) (result i32)
      (local $ptr i32)
      i32.const 1 memory.grow i32.const 16 i32.shl local.tee $ptr
      local.get 0 local.get 1 local.get 3 local.get 1 local.get 3 i32.lt_u select memory.copy
      local.get $ptr)
    (func (export "echo") (param i32 i32) (result i32)
      i32.const 0 local.get 0 i32.store
      i32.const 4 local.get 1 i32.store
      i32.const 0)
    (func (export "misaligned") (result i32) i32.const 1)
    (func (export "past-end") (result i32) i32.const -4))
  (core instance $i (instantiate $memory))
  (alias core export $i "memory" (core memory $m))
  (alias core export $i "allocate" (core func $r))
  (alias core export $i "free" (core func $free))
  (alias core export $i "echo" (core func $echo))
  (type $s (func (param "s" string) (result string)))
  (func (export "utf") (type $s) (canon lift (core func $echo)
    (memory $m) (realloc $r) (post-return $free)))
  (func (export "wide") (type $s) (canon lift (core func $echo)
    string-encoding=utf16 (memory $m) (realloc $r) (post-return $free)))
  (func (export "compact") (type $s) (canon lift (core func $echo)
    string-encoding=latin1+utf16 (memory $m) (realloc $r) (post-return $free)))
  (func (export "count") (result u32) (canon lift (core func $i "count")))
  (func (export "misaligned") (result string) (canon lift (core func $i "misaligned") (memory $m)))
  (func (export "past-end") (result string) (canon lift (core func $i "past-end") (memory $m))))
