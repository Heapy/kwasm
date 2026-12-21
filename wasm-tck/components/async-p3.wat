(component
  (core func $done (canon task.return (result (result))))
  (core module $m
    (import "" "done" (func $done (param i32)))
    (func (export "run") (result i32) i32.const 0 call $done i32.const 0)
    (func (export "cb") (param i32 i32 i32) (result i32) unreachable))
  (core instance $i (instantiate $m (with "" (instance (export "done" (func $done))))))
  (func $run async (result (result))
    (canon lift (core func $i "run") async (callback (core func $i "cb"))))
  (instance (export "wasi:cli/run@0.3.3") (export "run" (func $run))))
