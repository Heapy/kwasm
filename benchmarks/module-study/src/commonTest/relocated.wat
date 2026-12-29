(module
  ;; The first loop needs i64, outside the native emitter's subset.
  (func (export "wide") (param i64) (result i64)
    (loop
      local.get 0 i64.const 1 i64.sub local.tee 0 i64.eqz i32.eqz br_if 0)
    local.get 0)
  ;; Same function, different paths, symbols and stencil relocations.
  (func (export "mix") (param i32 i32) (result i32)
    local.get 1 i32.const 0 i32.lt_s
    if
      block
        loop
          local.get 1 local.get 0 i32.add local.get 0 i32.rotl
          local.get 1 i32.xor i32.const 17 i32.mul local.set 1
          local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0
        end
      end
    else
      nop
      loop
        local.get 1 local.get 0 i32.add local.get 0 i32.rotl
        local.get 1 i32.xor i32.const 16777619 i32.mul local.set 1
        local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0
      end
    end
    local.get 1))
