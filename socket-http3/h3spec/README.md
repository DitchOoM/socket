# h3spec conformance lane (Phase 2 — STEP 2)

External, deterministic proof of our HTTP/3 server's error-path conformance, using
[**h3spec**](https://github.com/kazu-yamamoto/h3spec) (kazu-yamamoto) as the probing client against our
**production** [`withHttp3Server`](../src/commonMain/kotlin/com/ditchoom/socket/http3/WithHttp3Server.kt).

h3spec opens a QUIC/HTTP3 connection and sends a fixed battery of malformed / edge-case HTTP/3 — a first
control frame that isn't SETTINGS, duplicate / reserved-HTTP2 setting ids, a second SETTINGS, frames on
the wrong stream, reserved-HTTP2 frame types, etc. — and checks the server closes the connection with the
RFC 9114 §8.1 error code the spec mandates. It is the **external counterpart** to our deterministic
in-process [`Http3ServerConnectionTests`](../src/commonTest/kotlin/com/ditchoom/socket/http3/Http3ServerConnectionTests.kt):
those assert the typed `Http3Violation` → error code over a `FakeQuicScope`; h3spec proves the same codes
travel the real wire (quiche transport + our hand-rolled H3 codec). It is the inverse of
[`../docker-interop`](../docker-interop), where *we* are the client probing aioquic.

## Layout

| File                | Role                                                                                  |
|---------------------|---------------------------------------------------------------------------------------|
| `Dockerfile`        | Builds the `h3spec` client from source (Haskell; slow). CI sets `H3SPEC_BIN` to the pinned release binary instead. |
| `run-h3spec.sh`     | Builds the image, starts our server, runs h3spec against it, tears it all down.        |
| `H3SpecServerMain`  | The server entrypoint (`../src/jvmTest/.../h3spec/H3SpecServerMain.kt`), run by Gradle. |

The server runs via the Gradle `:socket-http3:h3specServer` task (a `JavaExec` that stages the quiche
native lib onto the classpath, exactly like `:socket-http3:jvmTest`). Env knobs: `H3SPEC_PORT` (default
4433), `H3SPEC_CERT` / `H3SPEC_KEY` (default `testcerts/cert.{crt,key}`), `H3SPEC_QPACK_CAPACITY`
(default 0 = static QPACK).

## Run locally

```bash
# Needs Docker + a built :socket-quic-quiche quiche native on this host.
socket-http3/h3spec/run-h3spec.sh
# custom port / extra h3spec flags:
H3SPEC_PORT=4567 H3SPEC_ARGS='-d' socket-http3/h3spec/run-h3spec.sh
```

`run-h3spec.sh` exits with h3spec's exit code, so wired live it **gates** on conformance.

## Status: live, held to a strict list

`run-h3spec.sh` runs h3spec with its own `-n` (no server-certificate validation: the server presents the self-signed
`CN=localhost` test certificate; the library's own TLS checking is untouched) and then compares the failing cases with
[`expected-failures.txt`](expected-failures.txt). The lane passes only when they are the same set: a new failure, or a
listed case that now passes, fails it.

Result at the last run (h3spec 0.1.15, Linux): 86 examples, 71 pass, 1 pending (0-RTT, which the server's default does
not take), 14 fail. All 14 are QUIC transport behaviour (RFC 9000 §7.3, §7.4, §12.4, §17.2, §17.3.1, §18, §18.2) owned
by quiche, each listed with its section; none is HTTP/3 or QPACK. `H3SPEC_HOST` picks the address h3spec connects to
(default `127.0.0.1`; `::1` on a host whose loopback is IPv6 only).
