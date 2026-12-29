;; Embed as wasi:cli/command 0.2.12. Use loopback for one datagram and a half-closed TCP pair.
(module
  (import "wasi:sockets/instance-network@0.2.12" "instance-network" (func $net (result i32)))
  (import "wasi:sockets/network@0.2.12" "[resource-drop]network" (func $drop-net (param i32)))
  (import "wasi:sockets/ip-name-lookup@0.2.12" "resolve-addresses" (func $resolve (param i32 i32 i32 i32)))
  (import "wasi:sockets/ip-name-lookup@0.2.12" "[method]resolve-address-stream.subscribe"
    (func $dns-subscribe (param i32) (result i32)))
  (import "wasi:sockets/ip-name-lookup@0.2.12" "[method]resolve-address-stream.resolve-next-address"
    (func $next (param i32 i32)))
  (import "wasi:sockets/ip-name-lookup@0.2.12" "[resource-drop]resolve-address-stream" (func $drop-dns (param i32)))
  (import "wasi:io/poll@0.2.12" "[method]pollable.block" (func $block (param i32)))
  (import "wasi:io/poll@0.2.12" "[resource-drop]pollable" (func $forget (param i32)))
  (import "wasi:sockets/udp-create-socket@0.2.12" "create-udp-socket" (func $create (param i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.address-family"
    (func $udp-family (param i32) (result i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.remote-address"
    (func $udp-remote (param i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.send-buffer-size"
    (func $udp-send (param i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.set-send-buffer-size"
    (func $udp-set-send (param i32 i64 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.receive-buffer-size"
    (func $udp-recv (param i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.set-receive-buffer-size"
    (func $udp-set-recv (param i32 i64 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.unicast-hop-limit"
    (func $udp-hop (param i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.set-unicast-hop-limit"
    (func $udp-set-hop (param i32 i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.start-bind"
    (func $bind (param i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.finish-bind" (func $finish (param i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.subscribe" (func $binding (param i32) (result i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.local-address" (func $local (param i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]udp-socket.stream"
    (func $stream (param i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]outgoing-datagram-stream.check-send" (func $permit (param i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]outgoing-datagram-stream.send" (func $send (param i32 i32 i32 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]outgoing-datagram-stream.subscribe"
    (func $writable (param i32) (result i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]incoming-datagram-stream.receive"
    (func $receive (param i32 i64 i32)))
  (import "wasi:sockets/udp@0.2.12" "[method]incoming-datagram-stream.subscribe"
    (func $readable (param i32) (result i32)))
  (import "wasi:sockets/udp@0.2.12" "[resource-drop]incoming-datagram-stream" (func $drop-in (param i32)))
  (import "wasi:sockets/udp@0.2.12" "[resource-drop]outgoing-datagram-stream" (func $drop-out (param i32)))
  (import "wasi:sockets/udp@0.2.12" "[resource-drop]udp-socket" (func $drop (param i32)))
  (import "wasi:sockets/tcp-create-socket@0.2.12" "create-tcp-socket" (func $tcp (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.set-listen-backlog-size"
    (func $tcp-backlog (param i32 i64 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.send-buffer-size"
    (func $tcp-send (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.set-send-buffer-size"
    (func $tcp-set-send (param i32 i64 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.receive-buffer-size"
    (func $tcp-recv (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.set-receive-buffer-size"
    (func $tcp-set-recv (param i32 i64 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.hop-limit"
    (func $tcp-hop (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.set-hop-limit"
    (func $tcp-set-hop (param i32 i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.keep-alive-enabled"
    (func $tcp-alive (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.set-keep-alive-enabled"
    (func $tcp-set-alive (param i32 i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.keep-alive-count"
    (func $tcp-count (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.set-keep-alive-count"
    (func $tcp-set-count (param i32 i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.keep-alive-idle-time"
    (func $tcp-idle (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.set-keep-alive-idle-time"
    (func $tcp-set-idle (param i32 i64 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.keep-alive-interval"
    (func $tcp-interval (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.set-keep-alive-interval"
    (func $tcp-set-interval (param i32 i64 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.address-family" (func $family (param i32) (result i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.start-bind"
    (func $tcp-bind (param i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.finish-bind" (func $tcp-bound (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.start-listen" (func $listen (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.finish-listen" (func $ready (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.is-listening" (func $listening (param i32) (result i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.local-address" (func $server-addr (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.start-connect"
    (func $connect (param i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.finish-connect" (func $connected (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.subscribe" (func $event (param i32) (result i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.accept" (func $accept (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.remote-address" (func $peer-addr (param i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[method]tcp-socket.shutdown" (func $shutdown (param i32 i32 i32)))
  (import "wasi:sockets/tcp@0.2.12" "[resource-drop]tcp-socket" (func $close (param i32)))
  (import "wasi:io/streams@0.2.12" "[method]input-stream.blocking-read" (func $read (param i32 i64 i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.blocking-write-and-flush" (func $write (param i32 i32 i32 i32)))
  (import "wasi:io/streams@0.2.12" "[resource-drop]input-stream" (func $drop-reader (param i32)))
  (import "wasi:io/streams@0.2.12" "[resource-drop]output-stream" (func $drop-writer (param i32)))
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
  ;; The result of each setter is a tag and an optional network error byte.
  (func $bad-argument
    i32.const 0 i32.load8_u i32.const 1 i32.ne if unreachable end
    i32.const 1 i32.load8_u i32.const 3 i32.ne if unreachable end)
  (func $ok-or-unsupported
    i32.const 0 i32.load8_u if
      i32.const 1 i32.load8_u i32.const 2 i32.ne if unreachable end
    end)
  ;; Buffer sizes and keepalive timers can be adjusted by the platform.
  (func $udp-options (param $socket i32)
    local.get $socket call $udp-family if unreachable end
    local.get $socket i64.const 8192 i32.const 0 call $udp-set-send call $ok
    local.get $socket i32.const 0 call $udp-send call $ok
    i32.const 8 i64.load i64.eqz if unreachable end
    local.get $socket i64.const 16384 i32.const 0 call $udp-set-recv call $ok
    local.get $socket i32.const 0 call $udp-recv call $ok
    i32.const 8 i64.load i64.eqz if unreachable end
    local.get $socket i32.const 0 i32.const 0 call $udp-set-hop call $bad-argument
    local.get $socket i32.const 32 i32.const 0 call $udp-set-hop call $ok
    local.get $socket i32.const 0 call $udp-hop call $ok
    i32.const 1 i32.load8_u i32.const 32 i32.ne if unreachable end)
  (func $tcp-options (param $socket i32)
    local.get $socket i64.const 8 i32.const 0 call $tcp-backlog call $ok
    local.get $socket i64.const 8192 i32.const 0 call $tcp-set-send call $ok
    local.get $socket i32.const 0 call $tcp-send call $ok
    i32.const 8 i64.load i64.eqz if unreachable end
    local.get $socket i64.const 16384 i32.const 0 call $tcp-set-recv call $ok
    local.get $socket i32.const 0 call $tcp-recv call $ok
    i32.const 8 i64.load i64.eqz if unreachable end
    local.get $socket i32.const 0 i32.const 0 call $tcp-set-hop call $bad-argument
    local.get $socket i32.const 32 i32.const 0 call $tcp-set-hop call $ok
    local.get $socket i32.const 0 call $tcp-hop call $ok
    i32.const 1 i32.load8_u i32.const 32 i32.ne if unreachable end
    local.get $socket i32.const 1 i32.const 0 call $tcp-set-alive call $ok
    local.get $socket i32.const 0 call $tcp-alive call $ok
    i32.const 1 i32.load8_u i32.const 1 i32.ne if unreachable end
    local.get $socket i32.const 4 i32.const 0 call $tcp-set-count call $ok-or-unsupported
    local.get $socket i32.const 0 call $tcp-count call $ok
    i32.const 4 i32.load i32.eqz if unreachable end
    local.get $socket i64.const 90000000000 i32.const 0 call $tcp-set-idle call $ok-or-unsupported
    local.get $socket i32.const 0 call $tcp-idle call $ok
    i32.const 8 i64.load i64.eqz if unreachable end
    local.get $socket i64.const 10000000000 i32.const 0 call $tcp-set-interval call $ok-or-unsupported
    local.get $socket i32.const 0 call $tcp-interval call $ok
    i32.const 8 i64.load i64.eqz if unreachable end)
  (func $payload (param $base i32)
    local.get $base i32.load offset=4 i32.const 5 i32.ne if unreachable end
    local.get $base i32.load i32.load i32.const 144 i32.load i32.ne if unreachable end
    local.get $base i32.load i32.load8_u offset=4 i32.const 109 i32.ne if unreachable end)
  (func $address (param $port i32) (result i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32 i32)
    i32.const 0 local.get $port i32.const 127 i32.const 0 i32.const 0 i32.const 1
    i32.const 0 i32.const 0 i32.const 0 i32.const 0 i32.const 0 i32.const 0)
  (func $wait (param $event i32) local.get $event call $block local.get $event call $forget)
  (func $tcp-loop (param $network i32) (result i32)
    (local $server i32) (local $port i32) (local $client i32) (local $peer i32)
    (local $read-end i32) (local $write-end i32) (local $input i32) (local $output i32)
    i32.const 0 i32.const 0 call $tcp call $ok
    i32.const 4 i32.load local.tee $server call $family if unreachable end
    local.get $server local.get $network i32.const 0 call $address i32.const 0 call $tcp-bind call $ok
    local.get $server call $event call $wait
    local.get $server i32.const 0 call $tcp-bound call $ok
    local.get $server call $tcp-options
    local.get $server i32.const 0 call $listen call $ok
    local.get $server call $event call $wait
    local.get $server i32.const 0 call $ready call $ok
    local.get $server call $listening i32.eqz if unreachable end
    local.get $server i32.const 0 call $server-addr call $ok
    i32.const 8 i32.load16_u local.tee $port i32.eqz if unreachable end
    i32.const 0 i32.const 0 call $tcp
    i32.const 0 i32.load8_u if local.get $server call $close i32.const 1 return end
    i32.const 4 i32.load local.set $client
    local.get $client local.get $network local.get $port call $address i32.const 0 call $connect call $ok
    local.get $client call $event call $wait
    local.get $client i32.const 0 call $connected call $ok
    i32.const 4 i32.load local.set $read-end
    i32.const 8 i32.load local.set $write-end
    local.get $client i32.const 0 call $peer-addr call $ok
    i32.const 8 i32.load16_u local.get $port i32.ne if unreachable end
    local.get $server call $event call $wait
    local.get $server i32.const 0 call $accept
    i32.const 0 i32.load8_u if
      local.get $read-end call $drop-reader local.get $write-end call $drop-writer
      local.get $client call $close local.get $server call $close i32.const 1 return
    end
    i32.const 4 i32.load local.set $peer
    i32.const 8 i32.load local.set $input
    i32.const 12 i32.load local.set $output
    local.get $write-end i32.const 144 i32.const 1 i32.const 0 call $write call $ok
    local.get $client i32.const 1 i32.const 0 call $shutdown call $ok
    local.get $input i64.const 1 i32.const 0 call $read call $ok
    i32.const 8 i32.load i32.const 1 i32.ne if unreachable end
    i32.const 4 i32.load i32.load8_u i32.const 107 i32.ne if unreachable end
    ;; The peer observes EOF after the byte. The other direction still works.
    local.get $input i64.const 1 i32.const 0 call $read
    i32.const 0 i32.load8_u i32.const 1 i32.ne if unreachable end
    i32.const 4 i32.load8_u i32.const 1 i32.ne if unreachable end
    local.get $output i32.const 145 i32.const 1 i32.const 0 call $write call $ok
    local.get $read-end i64.const 1 i32.const 0 call $read call $ok
    i32.const 8 i32.load i32.const 1 i32.ne if unreachable end
    i32.const 4 i32.load i32.load8_u i32.const 119 i32.ne if unreachable end
    local.get $input call $drop-reader local.get $output call $drop-writer
    local.get $read-end call $drop-reader local.get $write-end call $drop-writer
    local.get $peer call $close local.get $client call $close local.get $server call $close
    i32.const 0)
  (func (export "wasi:cli/run@0.2.12#run") (result i32)
    (local $network i32) (local $s i32) (local $dns i32) (local $port i32) (local $in i32) (local $out i32)
    call $net local.set $network
    i32.const 0 i32.const 0 call $create
    i32.const 0 i32.load8_u if local.get $network call $drop-net i32.const 1 return end
    i32.const 4 i32.load local.set $s
    local.get $s local.get $network i32.const 0 call $address i32.const 0 call $bind call $ok
    local.get $s call $binding call $wait
    local.get $s i32.const 0 call $finish call $ok
    local.get $s call $udp-options
    local.get $s i32.const 0 call $local call $ok
    i32.const 8 i32.load16_u local.tee $port i32.eqz if unreachable end
    local.get $network i32.const 128 i32.const 9 i32.const 0 call $resolve call $ok
    i32.const 4 i32.load local.tee $dns call $dns-subscribe call $wait
    local.get $dns i32.const 0 call $next
    local.get $dns call $drop-dns
    i32.const 0 i32.load8_u if
      local.get $network call $drop-net local.get $s call $drop i32.const 1 return
    end
    i32.const 2 i32.load8_u i32.const 1 i32.ne if unreachable end
    local.get $s i32.const 1 local.get $port call $address i32.const 0 call $stream call $ok
    i32.const 4 i32.load local.set $in
    i32.const 8 i32.load local.tee $out call $writable call $wait
    local.get $s i32.const 0 call $udp-remote call $ok
    i32.const 8 i32.load16_u local.get $port i32.ne if unreachable end
    local.get $out i32.const 0 call $permit call $ok
    i32.const 8 i64.load i64.eqz if unreachable end
    ;; One outgoing-datagram record at 64. Remote address is none.
    i32.const 64 i32.const 144 i32.store
    i32.const 68 i32.const 5 i32.store
    local.get $out i32.const 64 i32.const 1 i32.const 0 call $send call $ok
    i32.const 8 i64.load i64.const 1 i64.ne if unreachable end
    local.get $in call $readable call $wait
    local.get $in i64.const 1 i32.const 0 call $receive call $ok
    i32.const 8 i32.load i32.const 1 i32.ne if unreachable end
    i32.const 4 i32.load call $payload
    i32.const 4 i32.load i32.load16_u offset=12 local.get $port i32.ne if unreachable end
    local.get $in call $drop-in local.get $out call $drop-out
    local.get $s call $drop
    local.get $network call $tcp-loop local.get $network call $drop-net))
