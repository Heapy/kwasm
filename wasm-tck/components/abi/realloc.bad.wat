(component
 (core module $m (func (export "f") (param i32 i32)) (memory (export "memory") 1))
 (core instance $i (instantiate $m))
 (func (export "write") (param "s" string)
  (canon lift (core func $i "f") (memory (core memory $i "memory")))))
