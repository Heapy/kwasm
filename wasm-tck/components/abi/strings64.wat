(component
  (type $nested (func (param "names" (list (list string))) (result (list (list string)))))
  (import "reverse" (func $reverse (type $nested)))
  (core module $mem
    (memory (export "m") i64 65538 65650)
    (global $n (mut i32) (i32.const 0))
    (func (export "count") (result i32) global.get $n)
    (func (export "free") (param i64)
      local.get 0 i64.const 4294967296 i64.ne if unreachable end
      global.get $n i32.const 1 i32.add global.set $n
      local.get 0 i64.const -1 i64.store)
    (func (export "r") (param i64 i64 i64 i64) (result i64)
      local.get 0 local.get 1 i64.or i64.eqz if else unreachable end
      local.get 2 i64.const 8 i64.gt_u if unreachable end
      local.get 3 i64.const 65536 i64.gt_u if unreachable end
      i64.const 1 memory.grow i64.const 16 i64.shl)
    (func (export "echo") (param i64 i64) (result i64)
      local.get 0 i64.const 4294967296 i64.lt_u if unreachable end
      i64.const 4294967296 local.get 0 i64.store
      i64.const 4294967304 local.get 1 i64.store
      i64.const 4294967296)
    (func (export "tag") (param i64 i64) (result i64) local.get 1)
    (func (export "tail") (param i64) (result i32)
      local.get 0 i64.const 4294967296 i64.lt_u if unreachable end
      local.get 0 i32.load offset=64)
    (func (export "bad-len") (result i64)
      i64.const 0 i64.const 4294967297 i64.store offset=8 i64.const 0)
    (func (export "overrun") (result i64) i64.const -8))
  (core instance $i (instantiate $mem))
  (alias core export $i "m" (core memory $m))
  (alias core export $i "r" (core func $r))
  (alias core export $i "free" (core func $free))
  (alias core export $i "echo" (core func $echo))
  (type $s (func (param "text" string) (result string)))
  (func (export "utf") (type $s)
    (canon lift (core func $echo) (realloc $r) (memory $m) (post-return $free)))
  (func (export "wide") (type $s)
    (canon lift (core func $echo) string-encoding=utf16 (memory $m) (realloc $r) (post-return $free)))
  (func (export "compact") (type $s)
    (canon lift (core func $echo) string-encoding=latin1+utf16 (memory $m) (realloc $r) (post-return $free)))
  (func (export "tag") (param "text" string) (result u64)
    (canon lift (core func $i "tag") string-encoding=latin1+utf16 (memory $m) (realloc $r)))
  (func (export "count") (result u32) (canon lift (core func $i "count")))
  (func (export "bad-len") (result string) (canon lift (core func $i "bad-len") (memory $m)))
  (func (export "overrun") (result string) (canon lift (core func $i "overrun") (memory $m)))
  (func (export "tail")
    (param "a" u32) (param "b" u32) (param "c" u32) (param "d" u32) (param "e" u32)
    (param "f" u32) (param "g" u32) (param "h" u32) (param "i" u32) (param "j" u32)
    (param "k" u32) (param "l" u32) (param "m" u32) (param "n" u32) (param "o" u32)
    (param "p" u32) (param "q" u32) (result u32)
    (canon lift (core func $i "tail") (memory $m) (realloc $r)))
  (core func $call (canon lower (func $reverse) (memory $m) (realloc $r)))
  (core module $bridge
    (import "" "reverse" (func $f (param i64 i64 i64)))
    (func (export "run") (param i64 i64) (result i64)
      local.get 0 local.get 1 i64.const 4294967296 call $f
      i64.const 4294967296))
  (core instance $b (instantiate $bridge (with "" (instance (export "reverse" (func $call))))))
  (func (export "run") (type $nested)
    (canon lift (core func $b "run") (memory $m) (realloc $r) (post-return $free))))
