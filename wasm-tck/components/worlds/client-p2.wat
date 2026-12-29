;; GET /start sends a POST to the same loopback authority. kwasm supplies
;; a checked in-process transport. The reference server handles both legs.
(module
  (import "wasi:http/outgoing-handler@0.2.12" "handle" (func $send (param i32 i32 i32 i32)))
  (import "wasi:io/poll@0.2.12" "[method]pollable.block" (func $block (param i32)))
  (import "wasi:io/poll@0.2.12" "[resource-drop]pollable" (func $close-pollable (param i32)))
  (import "wasi:io/streams@0.2.12" "[method]input-stream.blocking-read" (func $read (param i32 i64 i32)))
  (import "wasi:io/streams@0.2.12" "[resource-drop]input-stream" (func $close-in (param i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.blocking-write-and-flush" (func $write (param i32 i32 i32 i32)))
  (import "wasi:io/streams@0.2.12" "[resource-drop]output-stream" (func $close-out (param i32)))
  (import "wasi:http/types@0.2.12" "[static]fields.from-list" (func $new-fields (param i32 i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]fields.append" (func $append (param i32 i32 i32 i32 i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]fields.clone" (func $clone (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]fields.delete" (func $delete (param i32 i32 i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]fields.entries" (func $entries (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]fields.get" (func $get (param i32 i32 i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]fields.has" (func $has (param i32 i32 i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]fields.set" (func $set (param i32 i32 i32 i32 i32 i32)))
  (import "wasi:http/types@0.2.12" "[resource-drop]fields" (func $drop-fields (param i32)))
  (import "wasi:http/types@0.2.12" "[constructor]request-options" (func $new-request-options (result i32)))
  (import "wasi:http/types@0.2.12" "[method]request-options.connect-timeout" (func $connect (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]request-options.first-byte-timeout" (func $first (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]request-options.between-bytes-timeout" (func $between (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]request-options.set-connect-timeout" (func $set-connect (param i32 i32 i64) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]request-options.set-first-byte-timeout" (func $set-first (param i32 i32 i64) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]request-options.set-between-bytes-timeout" (func $set-between (param i32 i32 i64) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]incoming-request.authority" (func $source (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]incoming-request.method" (func $method (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]incoming-request.scheme" (func $scheme (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[resource-drop]incoming-request" (func $drop-incoming-request (param i32)))
  (import "wasi:http/types@0.2.12" "[constructor]outgoing-request" (func $new-outgoing-request (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.authority" (func $authority (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.method" (func $check-method (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.scheme" (func $check-scheme (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.path-with-query" (func $path (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.body" (func $content (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.headers" (func $request-headers (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.set-method" (func $set-method (param i32 i32 i32 i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.set-scheme" (func $set-scheme (param i32 i32 i32 i32 i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.set-path-with-query" (func $set-path (param i32 i32 i32 i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-request.set-authority" (func $set-authority (param i32 i32 i32 i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]incoming-response.status" (func $status (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]incoming-response.headers" (func $reply-headers (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]incoming-response.consume" (func $consume (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[resource-drop]incoming-response" (func $drop-incoming-response (param i32)))
  (import "wasi:http/types@0.2.12" "[constructor]outgoing-response" (func $new-outgoing-response (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-response.headers" (func $response-headers (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-response.status-code" (func $code (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-response.set-status-code" (func $set-code (param i32 i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-response.body" (func $reply (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]outgoing-body.write" (func $stream (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[static]outgoing-body.finish" (func $finish (param i32 i32 i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]incoming-body.stream" (func $incoming (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[static]incoming-body.finish" (func $trailers (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[method]future-incoming-response.get" (func $received (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]future-incoming-response.subscribe" (func $ready (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[resource-drop]future-incoming-response" (func $drop-future-incoming-response (param i32)))
  (import "wasi:http/types@0.2.12" "[method]future-trailers.get" (func $trailer-value (param i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]future-trailers.subscribe" (func $trailer-poll (param i32) (result i32)))
  (import "wasi:http/types@0.2.12" "[resource-drop]future-trailers" (func $drop-future-trailers (param i32)))
  (import "wasi:http/types@0.2.12" "[static]response-outparam.set" (func $deliver (param i32 i32 i32 i32 i64 i32 i32 i32 i32)))
  (import "wasi:http/types@0.2.12" "[method]incoming-request.consume" (func $receive-body (param i32 i32)))

  (memory (export "memory") 1)
  (global $heap (mut i32) (i32.const 1024))
  (func (export "cabi_realloc") (param $ptr i32) (param i32) (param $align i32) (param $size i32) (result i32)
    (local $p i32)
    local.get $ptr if unreachable end
    global.get $heap local.get $align i32.add i32.const 1 i32.sub
    i32.const 0 local.get $align i32.sub i32.and local.tee $p
    local.get $size i32.add global.set $heap
    global.get $heap i32.const 65536 i32.gt_u if unreachable end
    local.get $p)
  (data (i32.const 128) "x-abi")
  (data (i32.const 144) "one")
  (data (i32.const 160) "/reply?k=1")
  (data (i32.const 176) "ping")
  (data (i32.const 192) "pong")
  (func $ok i32.const 0 i32.load8_u if unreachable end)
  (func $present i32.const 0 i32.load8_u i32.const 1 i32.ne if unreachable end)
  (func $result (result i32) call $ok i32.const 4 i32.load)
  (func $await (param $poll i32) local.get $poll call $block local.get $poll call $close-pollable)
  (func $completed
    ;; some(ok(ok(...))), with the error-code variant aligned on eight.
    call $present
    i32.const 8 i32.load8_u if unreachable end
    i32.const 16 i32.load8_u if unreachable end)
  (func $headers (result i32)
    (local $f i32) (local $copy i32)
    i32.const 208 i32.const 128 i32.store
    i32.const 212 i32.const 5 i32.store
    i32.const 216 i32.const 144 i32.store
    i32.const 220 i32.const 3 i32.store
    i32.const 208 i32.const 1 i32.const 0 call $new-fields call $result local.set $f
    local.get $f i32.const 128 i32.const 5 i32.const 144 i32.const 3 i32.const 0 call $append call $ok
    local.get $f i32.const 128 i32.const 5 i32.const 0 call $get
    i32.const 4 i32.load i32.const 2 i32.ne if unreachable end
    local.get $f i32.const 128 i32.const 5 i32.const 216 i32.const 1 i32.const 0 call $set call $ok
    local.get $f call $clone local.set $copy
    local.get $f i32.const 128 i32.const 5 i32.const 0 call $delete call $ok
    local.get $f i32.const 128 i32.const 5 call $has if unreachable end
    local.get $f call $drop-fields
    local.get $copy i32.const 0 call $entries
    i32.const 4 i32.load i32.const 1 i32.ne if unreachable end
    local.get $copy)
  (func $check-fields (param $f i32)
    local.get $f i32.const 128 i32.const 5 call $has i32.eqz if unreachable end
    local.get $f call $drop-fields)
  (func $timeout call $present
    i32.const 8 i64.load i64.const 15000000000 i64.ne if unreachable end)
  (func $options (result i32)
    (local $o i32)
    call $new-request-options local.set $o
    local.get $o i32.const 1 i64.const 15000000000 call $set-connect if unreachable end
    local.get $o i32.const 1 i64.const 15000000000 call $set-first if unreachable end
    local.get $o i32.const 1 i64.const 15000000000 call $set-between if unreachable end
    local.get $o i32.const 0 call $connect call $timeout
    local.get $o i32.const 0 call $first call $timeout
    local.get $o i32.const 0 call $between call $timeout
    local.get $o)
  (func $send-body (param $body i32) (param $ptr i32) (local $s i32)
    local.get $body i32.const 0 call $stream call $result local.set $s
    local.get $s local.get $ptr i32.const 4 i32.const 0 call $write call $ok
    local.get $s call $close-out
    local.get $body i32.const 0 i32.const 0 i32.const 0 call $finish call $ok)
  (func $check-body (param $body i32) (param $expected i32)
    (local $s i32) (local $offset i32) (local $length i32) (local $f i32)
    local.get $body i32.const 0 call $incoming call $result local.set $s
    (loop $more
      local.get $s i64.const 4 i32.const 0 call $read call $ok
      i32.const 8 i32.load local.tee $length i32.eqz if unreachable end
      local.get $offset local.get $length i32.add i32.const 4 i32.gt_u if unreachable end
      i32.const 240 local.get $offset i32.add i32.const 4 i32.load local.get $length memory.copy
      local.get $offset local.get $length i32.add local.tee $offset i32.const 4 i32.lt_u br_if $more)
    i32.const 240 i32.load local.get $expected i32.load i32.ne if unreachable end
    local.get $s i64.const 1 i32.const 0 call $read
    i32.const 0 i32.load8_u i32.const 1 i32.ne if unreachable end
    i32.const 4 i32.load8_u i32.const 1 i32.ne if unreachable end
    local.get $s call $close-in
    local.get $body call $trailers local.tee $f call $trailer-poll call $await
    local.get $f i32.const 0 call $trailer-value call $completed
    i32.const 24 i32.load8_u if i32.const 28 i32.load call $drop-fields end
    local.get $f call $drop-future-trailers)
  (func $origin (param $ptr i32) (param $len i32) (local $i i32)
    ;; Only accept the reference runner's IPv4 loopback endpoint and a decimal port.
    local.get $len i32.const 11 i32.sub i32.const 4 i32.gt_u if unreachable end
    local.get $ptr i64.load i64.const 0x2e302e302e373231 i64.ne if unreachable end
    local.get $ptr i32.load16_u offset=8 i32.const 0x3a31 i32.ne if unreachable end
    i32.const 10 local.set $i
    (loop $digit
      local.get $ptr local.get $i i32.add i32.load8_u i32.const 48 i32.sub i32.const 9 i32.gt_u if unreachable end
      local.get $i i32.const 1 i32.add local.tee $i local.get $len i32.lt_u br_if $digit))
  (func $forward (param $request i32)
    (local $r i32) (local $body i32) (local $f i32) (local $reply i32)
    call $headers call $new-outgoing-request local.set $r
    local.get $r i32.const 2 i32.const 0 i32.const 0 call $set-method if unreachable end
    local.get $r i32.const 1 i32.const 0 i32.const 0 i32.const 0 call $set-scheme if unreachable end
    local.get $r i32.const 1 i32.const 160 i32.const 10 call $set-path if unreachable end
    local.get $request i32.const 0 call $source call $present
    i32.const 4 i32.load i32.const 8 i32.load call $origin
    local.get $r i32.const 1 i32.const 4 i32.load i32.const 8 i32.load call $set-authority if unreachable end
    local.get $r i32.const 0 call $authority call $present
    i32.const 4 i32.load i32.const 8 i32.load call $origin
    local.get $r i32.const 0 call $check-method
    i32.const 0 i32.load8_u i32.const 2 i32.ne if unreachable end
    local.get $r i32.const 0 call $check-scheme call $present
    i32.const 4 i32.load8_u if unreachable end
    local.get $r i32.const 0 call $path call $present
    i32.const 8 i32.load i32.const 10 i32.ne if unreachable end
    local.get $r call $request-headers call $check-fields
    local.get $r i32.const 0 call $content call $result local.set $body
    local.get $r i32.const 1 call $options i32.const 0 call $send call $ok
    i32.const 8 i32.load local.set $f
    local.get $body i32.const 176 call $send-body
    local.get $f call $ready call $await
    local.get $f i32.const 0 call $received call $completed
    i32.const 24 i32.load local.set $reply
    local.get $f call $drop-future-incoming-response
    local.get $reply call $status i32.const 201 i32.ne if unreachable end
    local.get $reply call $reply-headers call $check-fields
    local.get $reply i32.const 0 call $consume call $result i32.const 192 call $check-body
    local.get $reply call $drop-incoming-response)
  (func (export "wasi:http/incoming-handler@0.2.12#handle") (param $request i32) (param $out i32)
    (local $status i32) (local $r i32) (local $body i32)
    local.get $request i32.const 0 call $scheme call $present
    i32.const 4 i32.load8_u if unreachable end
    local.get $request i32.const 0 call $method
    i32.const 0 i32.load8_u i32.eqz
    if
      local.get $request call $forward
      i32.const 202 local.set $status
    else
      i32.const 0 i32.load8_u i32.const 2 i32.ne if unreachable end
      local.get $request i32.const 0 call $receive-body call $result i32.const 176 call $check-body
      i32.const 201 local.set $status
    end
    local.get $request call $drop-incoming-request
    call $headers call $new-outgoing-response local.set $r
    local.get $r local.get $status call $set-code if unreachable end
    local.get $r call $code local.get $status i32.ne if unreachable end
    local.get $r call $response-headers call $check-fields
    local.get $r i32.const 0 call $reply call $result local.set $body
    local.get $out i32.const 0 local.get $r i32.const 0 i64.const 0
    i32.const 0 i32.const 0 i32.const 0 i32.const 0 call $deliver
    local.get $body i32.const 192 call $send-body))
