# h3spec conformance lane (Phase 2 — STEP 2)

External, deterministic cross-check of our HTTP/3 server's error-path conformance, using
[**h3spec**](https://github.com/kazu-yamamoto/h3spec) (kazu-yamamoto) as the probing client against our
**production** [`bindHttp3`](../src/commonMain/kotlin/com/ditchoom/http/h3/server/BindHttp3.kt).

h3spec opens a QUIC/HTTP3 connection and sends a fixed battery of malformed / edge-case HTTP/3 — a first
control frame that isn't SETTINGS, duplicate / reserved-HTTP2 setting ids, a second SETTINGS, frames on
the wrong stream, reserved-HTTP2 frame types, etc. — and checks the server closes the connection with the
RFC 9114 §8.1 error code the spec mandates. It is the **external counterpart** to our deterministic
in-process [`Http3ServerConnectionTests`](../src/commonTest/kotlin/com/ditchoom/http/h3/server/Http3ServerConnectionTests.kt):
those assert the typed `Http3Violation` → error code over a `FakeQuicScope`; h3spec proves the same codes
travel the real wire (quiche transport + our hand-rolled H3 codec). It is the inverse of
[`../docker-interop`](../docker-interop), where *we* are the client probing aioquic.

## Layout

| File                | Role                                                                                  |
|---------------------|---------------------------------------------------------------------------------------|
| `Dockerfile`        | Builds the `h3spec` client from source (Haskell; slow). CI sets `H3SPEC_BIN` to the pinned release binary instead. |
| `run-h3spec.sh`     | Builds the image, starts our server, runs h3spec against it, tears it all down.        |
| `H3SpecServerMain`  | The server entrypoint (`../src/jvmTest/.../h3spec/H3SpecServerMain.kt`), run by Gradle. |

The server runs via the Gradle `:http3:h3specServer` task (a `JavaExec` that stages the quiche
native lib onto the classpath, exactly like `:http3:jvmTest`). Env knobs: `H3SPEC_PORT` (default
4433), `H3SPEC_CERT` / `H3SPEC_KEY` (default `testcerts/cert.{crt,key}`), `H3SPEC_QPACK_CAPACITY`
(default 0 = static QPACK).

## Run locally

```bash
# Needs Docker + a built :quic-quiche quiche native on this host.
http3/h3spec/run-h3spec.sh
# custom port / extra h3spec flags:
H3SPEC_PORT=4567 H3SPEC_ARGS='-d' http3/h3spec/run-h3spec.sh
```

`run-h3spec.sh` exits with h3spec's exit code, so wired live it **gates** on conformance.

## Status: live, held to a strict list

`run-h3spec.sh` runs h3spec with its own `-n` (no server-certificate validation: the server presents the self-signed
`CN=localhost` test certificate; the library's own TLS checking is untouched) and then compares the failing cases with
[`expected-failures.txt`](expected-failures.txt). The lane passes only when they are the same set: a new failure, or a
listed case that now passes, fails it.

Result expected (h3spec 0.1.15, Linux): 86 examples, 85 pass, 1 pending (0-RTT, which the server's default does not
take), none fail. Until quiche was patched, 14 failed: all QUIC transport behaviour (RFC 9000 §7.3, §7.4, §12.4, §17.2,
§17.3.1, §18, §18.2). The patches are `0072-malformed-transport-param-is-invalid.patch`, `0073-transport-param-error-is-closed.patch`,
`0074-first-close-is-initial.patch`, `0075-truncated-frame-is-frame-encoding-error.patch`, `0076-reserved-bits-must-be-zero.patch` and `0077-ack-before-any-send-is-an-error.patch`
in `quic-quiche/build.gradle.kts`.

### The cases are ported: this lane is a cross-check

Every one of the 86 cases is also a row or a test of ours that runs in process, with no socket and no real time
(`quic-quiche/src/coreTest/.../conformance/H3SpecLedger.kt` says which): 44 rows of a table over a real quiche client and
server on virtual time (`H3SpecTransportRows`, the first 15; `H3SpecPortedRows`, the other 29: QUIC transport frames, TLS
alerts and 0-RTT), and 42 existing HTTP/3 and QPACK tests. The rows' peer really sends the bytes: the packet injector
seals each malformed packet with the forger's own keys. `H3SpecStateTests` plays every row in every state a connection
can be in (fresh, after a move to a second path, while a second path is validated, after a move back, closing) and
against our client as well, where the RFC puts the same duty on a client. This lane stays in CI to show that the real
tool's own bytes get the same answer. `H3SPEC_HOST` picks the address h3spec connects to
(default `127.0.0.1`; `::1` on a host whose loopback is IPv6 only).

## Evidence of a failed run

`run-h3spec.sh` starts the server with `H3SPEC_TRACE_DIR`, so the server writes one trace file per accepted connection
(`server-0001.trace` is the server's own warm-up request before its ready line; h3spec's cases follow from
`server-0002.trace`, in the order it opened them, one connection per case): every datagram in and out with its time, the
state changes and the close error. A passing run deletes them; a failing run prints the tail of the server log and keeps the
directory, which CI uploads as `h3spec-server-traces`. A failed case is decided by reading its connection's file.

### A stall of one second in a connection is h3spec's own

In about 1 connection in 40 on a busy machine the client goes silent after our first answer, and the handshake finishes only
when our probe timer (1 s, RFC 9002 §6.2.2, there is no RTT sample yet) sends the Handshake flight again. Our datagram was not
lost. h3spec 0.1.15's QUIC library sets a Handshake packet aside when its keys are not there within 10 ms; if the keys arrive
between that timeout and the setting aside, nothing takes the packet out again. Its qlog (`H3SPEC_ARGS='-q <dir>'`) then says
`not decryptable: HandshakeLevel` and never logs that packet as received.

In our trace it is a `TIMER_FIRED` about 1 s after the first `DGRAM_OUT`. A case has 2 s in all, so it still passes, unless the
server's first answer is late as well: that is how a CI run failed its first case (870 ms for a cold JVM's first answer, then
the stall), and why the server now answers a request of its own before the ready line.
