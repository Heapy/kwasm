(component
  (type $r (resource (rep i32)))
  (type $t (tuple (own $r)))
  (component (alias outer 1 $t (type))))
