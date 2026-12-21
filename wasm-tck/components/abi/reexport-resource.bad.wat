(component
  (type $r (resource (rep i32)))
  (export "token" (type $r))
  (core func $new (canon resource.new $r))
  (func (export "mint") (param "x" u32) (result (own $r)) (canon lift (core func $new))))
