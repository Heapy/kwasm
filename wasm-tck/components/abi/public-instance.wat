(component
  (type $r (resource (rep i32)))
  (core func $new (canon resource.new $r))
  (func $mint (param "x" u32) (result (own $r)) (canon lift (core func $new)))
  (instance (export "tokens") (export "token" (type $r)) (export "mint" (func $mint))))
