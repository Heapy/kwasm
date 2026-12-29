;; Embed as wasi:cli/command 0.3.3. Exercise async DNS and UDP through synchronous lowering.
(module
  (import "wasi:sockets/ip-name-lookup@0.3.3" "resolve-addresses" (func $resolve (param i32 i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[static]udp-socket.create" (func $create (param i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[method]udp-socket.bind"
    (func $bind (param i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[method]udp-socket.get-local-address" (func $local (param i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[method]udp-socket.connect"
    (func $connect (param i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[method]udp-socket.send"
    (func $send (param i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[method]udp-socket.receive" (func $receive (param i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[method]udp-socket.disconnect" (func $disconnect (param i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[resource-drop]udp-socket" (func $drop (param i32)))
  (import "wasi:sockets/types@0.3.3" "[method]udp-socket.get-address-family" (func $family (param i32) (result i32)))
  (import "wasi:sockets/types@0.3.3" "[static]tcp-socket.create" (func $tcp (param i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[method]tcp-socket.get-is-listening" (func $listening (param i32) (result i32)))
  (import "wasi:sockets/types@0.3.3" "[method]tcp-socket.get-remote-address" (func $remote (param i32 i32)))
  (import "wasi:sockets/types@0.3.3" "[resource-drop]tcp-socket" (func $close (param i32)))
  (memory (export "memory") 1)
  (data (i32.const 128) "localhost")
  (data (i32.const 144) "kwasm")
  (global $heap (mut i32) (i32.const 512))
  (func (export "cabi_realloc") (param $ptr i32) (param i32) (param $align i32) (param $size i32) (result i32)
    (local $p i32)
    local.get $ptr if unreachable end
    global.get $heap local.get $align i32.add i32.const 1 i32.sub
    i32.const 0 local.get $align i32.sub i32.and local.tee $p
    local.get $size i32.add global.set $heap
    global.get $heap i32.const 65536 i32.gt_u if unreachable end
    local.get $p)
  (func $ok i32.const 0 i32.load8_u if unreachable end)
  (func $payload (param $base i32)
    local.get $base i32.load offset=4 i32.const 5 i32.ne if unreachable end
    local.get $base i32.load i32.load i32.const 144 i32.load i32.ne if unreachable end
    local.get $base i32.load i32.load8_u offset=4 i32.const 109 i32.ne if unreachable end)
  (func $address (param $port i32) (result i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32)
    i32.const 0 local.get $port i32.const 127 i32.const 0 i32.const 0 i32.const 1
    i32.const 0 i32.const 0 i32.const 0 i32.const 0 i32.const 0 i32.const 0)
  (func (export "wasi:cli/run@0.3.3#run") (result i32)
    (local $s i32) (local $port i32)
    i32.const 0 i32.const 0 call $create
    i32.const 0 i32.load8_u if i32.const 1 return end
    i32.const 4 i32.load local.tee $s call $family if unreachable end
    local.get $s i32.const 0 call $address i32.const 0 call $bind call $ok
    local.get $s i32.const 0 call $local call $ok
    i32.const 8 i32.load16_u local.tee $port i32.eqz if unreachable end
    i32.const 128 i32.const 9 i32.const 0 call $resolve
    i32.const 0 i32.load8_u if local.get $s call $drop i32.const 1 return end
    i32.const 8 i32.load i32.eqz if unreachable end
    local.get $s local.get $port call $address i32.const 0 call $connect call $ok
    local.get $s i32.const 144 i32.const 5 i32.const 0 i32.const 0 call $address
    i32.const 0 call $send call $ok
    local.get $s i32.const 0 call $receive call $ok
    i32.const 4 call $payload
    i32.const 16 i32.load16_u local.get $port i32.ne if unreachable end
    local.get $s i32.const 0 call $disconnect call $ok
    local.get $s call $drop
    ;; The single socket permit can be reused by TCP. A fresh socket has no peer.
    i32.const 0 i32.const 0 call $tcp call $ok
    i32.const 4 i32.load local.tee $s call $listening if unreachable end
    local.get $s i32.const 0 call $remote
    i32.const 0 i32.load8_u i32.const 1 i32.ne if unreachable end
    i32.const 4 i32.load8_u i32.const 5 i32.ne if unreachable end
    local.get $s call $close i32.const 0))
