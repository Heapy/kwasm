(component
  (core func (canon thread.available_parallelism))
  (core type $start (shared (func (param i32))))
  (core func (canon thread.spawn-ref $start)))
