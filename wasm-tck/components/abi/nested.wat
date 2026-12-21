(component
  (core module $math (func (export "add") (param i32 i32) (result i32)
    local.get 0 local.get 1 i32.add))
  (component $inner
    (core instance $i (instantiate $math))
    (func (export "add") (param "x" u32) (param "y" u32) (result u32)
      (canon lift (core func $i "add"))))
  (instance (export "first") (instantiate $inner))
  (instance (export "second") (instantiate $inner)))
