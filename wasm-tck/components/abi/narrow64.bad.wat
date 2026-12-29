(component
  (core module $m
    (memory (export "m") i64 1)
    (func (export "f") (result i32) i32.const 0))
  (core instance $i (instantiate $m))
  (func (export "bad") (result string)
    (canon lift (core func $i "f") (memory (core memory $i "m")))))
