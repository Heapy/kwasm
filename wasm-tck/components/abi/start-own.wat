(component
  (import "note" (func $note (param "n" u32)))
  (core func $dtor (canon lower (func $note)))
  (type $item (resource (rep i32) (dtor (core func $dtor))))
  (export $public "item" (type $item))
  (core func $new (canon resource.new $item))
  (core module $make
    (import "" "new" (func $new (param i32) (result i32)))
    (func (export "make") (result i32) i32.const 42 call $new))
  (core instance $i (instantiate $make (with "" (instance (export "new" (func $new))))))
  (func $make (result (own $public)) (canon lift (core func $i "make")))
  (start $make (result (value $v)))
  (export "initial" (value $v)))
