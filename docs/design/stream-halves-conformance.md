# Stream halves: conformance with the owner decisions (alpha10 step A2)

Additive: nothing adopts these types yet (QUIC is A3, WebTransport A4, TCP and HTTP/2 A5). All of it is in `:io`,
package `com.ditchoom.io`, under `@ExperimentalIoApi`.

| Type | Decision | How it conforms |
|---|---|---|
| `SendStream : ByteOut` with `closeWrite()` | DS4, O7 | The half extends today's `ByteOut`. `closeWrite()` is a FIN and reads go on; the name is not `finish` (O7). |
| `ResettableSendStream<C : StreamCode>` with `reset(code)` | DS4, O7 | Separate interface, so a plain `SendStream` (TCP) has no `reset`. Proved by `StreamHalvesDoNotCompileTest`. |
| `ReceiveStream : ByteIn` | DS4 | Read verbs only, the existing ones. |
| `StoppableReceiveStream<C>` with `stop(code)` | DS4, DS14 | QUIC and WebTransport only. No `PeerStopped` leaf: `End.PeerReset` on a write is a stop, on a read a reset. |
| `BidiStream : SendStream, ReceiveStream` | DS4, O7 | Plain halves, no `NoCode`. A QUIC stream adds the two capability interfaces. |
| `StreamCode`, `NoCode` | DS4, DS11 | `NoCode` is only for a carrier whose reset has no code (data channels, RFC 6525). TCP does not use it (O7). |
| `BidiStreams<S>`, `UniStreams<Out : SendStream, In : ReceiveStream>` | DS6 | Two interfaces. The uni directions are bounds, not defaults (Kotlin has no type-parameter defaults). |
| `Arrival.Confirmed`, `Arrival.Early`, `ReplaySafe` | DS7, O1 | `Early` is a handle (O1 exempts it from rule K): no read verbs, stream only from `confirmed()` or `acceptReplay(ReplaySafe)`. |
| `StreamOpen<S>` (io) | DS15 | Same shape as quic's; `ConnectionEnded` carries `End`. See the open point below. |
| Cases with one field (`Confirmed`, `Opened`, `ConnectionEnded`, `Intercepted`) | O1 | One-field `value class` cases, which O1 allows: equality for free, no `data class`, no hand-written equals. |

Contract suites (O2) are in `:io-testkit`, package `com.ditchoom.io.testkit.contract`. Each takes a `ContractFactory`, so
another engine runs the same suite: `BidiStreamContract`, `ResettableSendStreamContract`, `StoppableReceiveStreamContract`,
`BidiStreamsContract`, `UniStreamsContract`, and the 0-RTT suites `EarlyBidiStreamsContract` and `EarlyUniStreamsContract`. The
0-RTT cases are suites of their own (A4): a carrier whose streams exist only after its handshake (a WebTransport session, whose
CONNECT was answered) has no `Arrival.Early` and runs the other four. The in-memory fake (`MemoryStream`, `MemoryConnection`) runs
them all in `MemoryStreamContractTests`; QUIC runs them all in `QuicStreamContractTests`.

`:webtransport-testkit` (package `com.ditchoom.webtransport.testkit.contract`) binds the four to a WebTransport session
(`WebTransportBidiStreamContract`, ..., each taking a `ContractFactory<WebTransportContractRig>`) and adds
`WebTransportSessionContract`: the application error code across the whole 32-bit range (draft-ietf-webtrans-http3 section 4.3),
a server's accept, refusal and drain, each way a session ends told apart, the streams a close cuts, and a close reason past 1024 bytes. Its own tests run them against the real HTTP/3
engine over quiche on the JVM and on macOS.

Open point: `StreamOpen` still exists in `:quic`; A1 did not move it. A3 deletes quic's and adopts the io one.
