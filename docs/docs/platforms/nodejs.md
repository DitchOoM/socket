---
sidebar_position: 3
title: Node.js
---

# Node.js

On Node.js, socket uses the built-in `net.Socket` API for TCP connections.

## Implementation Details

The JavaScript target wraps Node.js `net.Socket`:

- Async connect/read/write via Node.js event-driven API
- Buffer data bridged between Kotlin `PlatformBuffer` and Node.js `Buffer`

## Browser

The browser target throws `UnsupportedOperationException` for socket operations, as browsers do not provide raw TCP socket access.

## Requirements

- Node.js **20.16 or newer, or 22.3 or newer**. The library loads Node's built-in modules (`net`, `tls`, `dgram`, `os`, `dns`, `fs`) through `process.getBuiltinModule`, which exists from those versions and works in both ES-module and CommonJS output. An ES-module build has no `require`, so on an older Node it cannot load them; a CommonJS build falls back to `require` and works on older Node versions that have the other APIs used, but those are not tested.
- Kotlin/JS output may be ES modules or CommonJS (`moduleKind`); both are checked in CI (`:js-check-esm:runCheck`, `:js-check-cjs:runCheck`).

### Private certificate authorities

Roots in `NODE_EXTRA_CA_CERTS` are trusted. On Node 22.15 and newer (and 24.5 and newer) the library lists them through `tls.getCACertificates("extra")`; on older Node it reads the file `NODE_EXTRA_CA_CERTS` names itself. Roots added another way (for example `--use-openssl-ca` with a system store Node cannot list) are not seen by the library on a Node without `tls.getCACertificates`.

### Accept failures

A server that is up tells the observer (`AcceptFailed`) every accept error Node reports on the server's `error` event, and keeps accepting. What Node does not report cannot be seen:

- On EMFILE and ENFILE libuv accepts the connection with a descriptor it keeps in reserve and closes it at once. The client sees a connection that ends immediately; the server sees nothing, no event and no error, so no `AcceptFailed` is told for it.
- Node has no accept pause: libuv keeps accepting on the next readiness, so a shortage that lasts is not slowed down by this library (the native and JVM listeners wait 10 ms, doubling to 1 s, between refused accepts).

## Testing

```bash
./gradlew jsNodeTest
```

Note: The `tcp-port-used` npm package is used in tests to verify port availability.
