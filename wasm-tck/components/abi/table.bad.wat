(component
  (core type $ft (func (param i32)))
  (core module $m (table (export "t") 1 externref))
  (core instance $i (instantiate $m))
  (alias core export $i "t" (core table $t))
  (core func (canon thread.new-indirect $ft $t)))
