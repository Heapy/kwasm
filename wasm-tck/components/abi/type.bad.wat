(component
  (core module $src (func (export "f") (result i32) i32.const 0))
  (core module $dst (import "a" "f" (func (result f32))))
  (core instance $i (instantiate $src))
  (core instance (instantiate $dst (with "a" (instance $i)))))
