(component
  (core module $m
    (memory (export "mem") 1)
    (data (i32.const 0) "\08\00\00\00\03\00\00\00\01\02\02\03\01\04")
    (func (export "read") (result i32) i32.const 0))
  (core instance $i (instantiate $m))
  (func (export "read") (result (map u8 u8))
    (canon lift (core func $i "read") (memory (core memory $i "mem")))))
