(component
  (core module $m
    (memory (export "m") i64 1)
    (func (export "r") (param i64 i64 i32 i64) (result i64) i64.const 0)
    (func (export "f") (param i64 i64)))
  (core instance $i (instantiate $m))
  (func (export "bad") (param "s" string)
    (canon lift (core func $i "f") (realloc (core func $i "r")) (memory (core memory $i "m")))))
