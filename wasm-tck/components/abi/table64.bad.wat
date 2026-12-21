(component
  (core type $ft (func (param i32)))
  (core module $m (table (export "t") i64 1 funcref))
  (core instance $i (instantiate $m))
  (alias core export $i "t" (core table $t))
  (core func (canon thread.new-indirect $ft $t)))
