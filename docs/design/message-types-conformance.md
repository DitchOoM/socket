# Message types: conformance with the owner decisions (alpha10 step A8)

Additive: nothing adopts these types yet (WebSocket is Z2, data channels D4/Z3). All of it is in `:io`, package
`com.ditchoom.io.message`, under `@ExperimentalIoApi`, except the SPI (`MessageLink`, `MessagePieces`, `MessageSends`,
`ReceivedMessage`'s engine members), which is `@InternalIoApi` (O3: public once WebSocket AND data channels run on it).

| Type | Decision | How it conforms |
|---|---|---|
| `MessageIn<K>` / `MessageOut<K>` / `MessageChannel<K, C>` | DS2, DS3, DS10 | Reliable messages only. `receive`/`receiveEach` lend one `ReceivedMessage` (one instance per channel, a lease per message and per piece); `send`/`sendPieces` borrow the caller's buffer. |
| `LossyChannel` | DS3, DS5 | `DatagramReceiver` + `label` + `delivery` + `maxPayload` + `send(ReadBuffer): DatagramSend`. No `asStream`, no boundary verbs, no `MessageIn`/`MessageOut`. It does not extend `Datagrams`: that is sealed over `OnePeer`/`AnyPeer`, which name a `SocketAddress`, and a data channel has none. |
| `MessageChannel.asStream(kind)` | DS5, O7 | Returns `ResettableBidiStream<C>` = `BidiStream` (plain halves) + `ResettableSendStream<C>`. `NoCode` is the `C` of a data channel; TCP does not use it (O7). Not `BidiStream<NoCode>` as the plan wrote it. |
| `Boundary` (`More`, `End`), `MessageEnd` (`Whole`, `Cut(end)`, `NotYet(why)`) | DS11, O1 | `NotYet`: the wait of the call ended, the message goes on with the next receive. `Cut` and `NotYet` are each a `@Value` class (no copy/componentN). |
| `MessageLimit` | DS15, O1 | Moved down from webrtc-sctp's `ReceiveMessageLimit`. One value class with a private constructor holding a positive `ByteCount`; `MessageLimit.of(size)` answers `Made.Limit` or `Made.NotPositive` (no `require`: no generic exception). No `Unbounded`, no magic `0` (owner 2026-12-20; RFC 6455 section 10.4: SHOULD limit message size); a message over the limit ends the reader `Overrun(MessageBytes)`, which the WebSocket engine closes with 1009 (section 7.4.1). |
| `MessageLink`, `MessageReads`, `asBytes()` | DS2, O3 | `@InternalIoApi`. A `ByteLink` is not a `MessageLink` and has no `asBytes`; proved by `MessageTypesDoNotCompileTest`. |

Rejections on sends: a message over `peerMax` is `TooLarge` (`Rejected`), nothing sent. A reader is cut `Overrun(MessageBytes)` for good when the peer ignores our `maxMessage`.

## webrtc migration rows (DS15; no typealias)

Script: `scripts/migrate/webrtc-message-limit.py <webrtc checkout> [--apply]`. It cannot compile before webrtc builds against socket 5 (R4/Z3);
webrtc is on socket 4.5.0, which has no `com.ditchoom.io.message`. Dry run on webrtc main: 13 files rewritten, 21 sites for hand.

| From | To | How |
|---|---|---|
| `com.ditchoom.webrtc.sctp.association.ReceiveMessageLimit` (definition file) | deleted | script |
| `ReceiveMessageLimit` (55 uses, 13 files) | `com.ditchoom.io.message.MessageLimit` | script (rename + import) |
| `ReceiveMessageLimit.Bytes(n: Long)` (16 sites) | `MessageLimit.of(n.bytes)` answering `Made` | hand |
| `limit.value` on `Bytes` (6 sites) | `limit.size.inWholeBytes` | hand |
| `ReceiveMessageLimitTest` (shape tests) | `io` `MessageLimitTest` covers the shape; the reassembly tests stay | hand |

## Open points

- `sendPieces` allocates one `PieceWriter` per message and a continuation per `more`/`end` call; the 0 B gates cover a received piece, a
  whole send, and stream reads and writes.
- A kind-typed text writer (RFC 6455 section 5.6, RFC 8831 section 6.6: a text message must be UTF-8) is not here: `K` is opaque to io.
- `MessageChannel.reset(code)` is the only end verb besides `closeWrite()`. A WebSocket Close handshake (code + reason) is the carrier's own.
- `ReceivedDatagram.peer` has no real value for a `LossyChannel` (placeholder `0.0.0.0:1`).
