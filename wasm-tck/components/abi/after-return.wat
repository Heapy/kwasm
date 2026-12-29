(component
  (core func $ret (canon task.return (result u32)))
  (core module $main
    (import "" "ret" (func $ret (param i32)))
    (global $n (mut i32) (i32.const 0))
    (func (export "start") (result i32)
      global.get $n call $ret
      i32.const 1)
    (func (export "callback") (param i32 i32 i32) (result i32)
      local.get 0 if unreachable end
      global.get $n i32.const 1 i32.add global.set $n
      i32.const 0))
  (core instance $i (instantiate $main (with "" (instance (export "ret" (func $ret))))))
  (alias core export $i "callback" (core func $cb))
  (func (export "next") async (result u32)
    (canon lift (core func $i "start") async (callback $cb))))
