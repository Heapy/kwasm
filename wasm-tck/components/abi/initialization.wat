(component
  (import "seed" (value $seed u32))
  (import "note" (func $note (param "n" u32)))
  (core func $record (canon lower (func $note)))
  (core module $before
    (import "" "note" (func $note (param i32)))
    (global $n (mut i32) i32.const 0)
    (func $start i32.const 1 call $note)
    (start $start)
    (func (export "increment") (param i32) (result i32)
      local.get 0 i32.const 1 i32.add global.set $n
      global.get $n call $note global.get $n)
    (func (export "get") (result i32) global.get $n))
  (core instance $i (instantiate $before (with "" (instance (export "note" (func $record))))))
  (func $inc (param "seed" u32) (result u32) (canon lift (core func $i "increment")))
  (func (export "get") (result u32) (canon lift (core func $i "get")))
  (start $inc (value $seed) (result (value $answer)))
  (core module $after
    (import "" "note" (func $note (param i32)))
    (func $start i32.const 3 call $note)
    (start $start))
  (core instance (instantiate $after (with "" (instance (export "note" (func $record))))))
  (export "answer" (value $answer)))
