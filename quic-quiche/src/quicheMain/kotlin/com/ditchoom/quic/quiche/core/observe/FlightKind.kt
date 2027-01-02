package com.ditchoom.quic.quiche.core.observe

/**
 * What one flight-recorder record says. The fields a record carries by kind (`sub` is a small code the caller owns):
 *
 * | kind | local, peer | length | sub | a | b |
 * |---|---|---|---|---|---|
 * | [DatagramIn], [DatagramOut] | address ids | datagram bytes | 0 | where its payload starts in the arena | 0 |
 * | [TimerArm] | 0 | 0 | 0 | due time | 0 |
 * | [TimerFire] | 0, the peer's address id | 0 | 0 | 0 | 0 |
 * | [NetworkEvent] | address ids | 0 | event code | detail | detail |
 * | [QuichePathEvent] | the path's address ids | 0 | quiche's event type | detail | detail |
 * | [ConnEnd] | 0 | 0 | the end's kind | error code | 0 |
 * | [DatagramDropped] | the address it was for or from, the peer's | datagram bytes | why it was dropped | 0 | 0 |
 * | [PacingClockMismatch] | 0, the peer's address id | 0 | 0 | the first datagram's send time off the loop's clock, in ns, ahead when positive | 0 |
 * | [HandOff] | 0 | datagram bytes | its [HandOffOutcome] | its last 8 bytes | when it was written into its batch |
 * | [SendGate] | 0 | 0 | the [GateState] it moved to | datagrams the send held | 0 |
 * | [Wake] | 0 | 0 | the wake cause's ordinal | when the wait began | 0 |
 * | [StreamWrite] | 0 | 0 | its `WriteEnd` | the stream id | bytes offered (high 32 bits), taken or quiche's code (low 32) |
 * | [CloseAsked] | 0 | 0 | its [CloseSpace] | the error code | 0 |
 * | [PassEnded] | 0 | datagrams quiche wrote in the pass | its `Wrote` | 0 | 0 |
 * | [IdIssued] | 0 | 0 | its `AtLimit` | the id's sequence number | 0 |
 * | [DriverCall] | the path's number, 0 | 0 | its [DriverCall] | its first number | its second |
 * | [CloseOwed] | 0 | 0 | its `OwedMoment` | the stream id | bytes written |
 * | [CloseOwedSplit] | 0 | 0 | its `OwedMoment` | bytes put in a packet | bytes acknowledged |
 * | [CloseAcks] | 0 | 0 | its `AckInClose` | packets sent | packets received |
 * | [CloseAcksCounts] | 0 | 0 | 0 | packets lost | bytes the peer acknowledged |
 *
 * [CloseOwed] and [CloseOwedSplit], like [CloseAcks] and [CloseAcksCounts], are written back to back, the second completing the first.
 *
 * The operation stages, [OpSubmit] to [OpEnd], and a handler's [HandlerHeld] and [HandlerMoved], are records of an
 * [OpTrail]: operation kind and id where the addresses are, the stage's detail ([OpPlace], [OpThread], [OpOutcome],
 * [OpEndWhy], or the side a handler's step ran on or moved to) where the length is, the stream id in `a` and the stage's
 * value in `b` (a held step's nanoseconds).
 */
internal enum class FlightKind {
    DatagramIn,
    DatagramOut,
    TimerArm,
    TimerFire,

    /** A caller handed an operation to the connection. */
    OpSubmit,

    /** The connection parked an operation to wait, with its deadline armed. */
    OpPark,

    /** The answer that completes or ends an operation landed, and its waiting caller was resumed. */
    OpWake,

    /** The operation's caller ran on, with the answer. */
    OpResume,

    /** The operation's caller took its result. */
    OpComplete,

    /** The operation ended without its result: its deadline, its caller's cancellation, or the connection's end. */
    OpEnd,
    NetworkEvent,
    QuichePathEvent,
    ConnEnd,
    DatagramDropped,
    PacingClockMismatch,

    /** A socket answered a send of one datagram: took it, or refused it. Its time is the answer's. */
    HandOff,

    /** A socket refused a send for want of room, or took one again after that. */
    SendGate,

    /** The loop's wait for its sockets returned. */
    Wake,

    /** The application's write was handed to quiche. */
    StreamWrite,

    /** quiche was asked to close the connection. */
    CloseAsked,

    /** A write-out pass ended. */
    PassEnded,

    /** quiche took one more connection id of ours for the peer. */
    IdIssued,

    /** A stream's send side as the peer had acknowledged it when a close was issued or the connection ended: its id and bytes written. */
    CloseOwed,

    /** The second half of a [CloseOwed]: the bytes put in a packet and the bytes acknowledged. */
    CloseOwedSplit,

    /** What a close issued to quiche carries and what quiche had counted: whether it holds an ACK, packets sent and received. */
    CloseAcks,

    /** The second half of a [CloseAcks]: packets lost and bytes acknowledged. */
    CloseAcksCounts,

    /** A step of a stream's handler held its thread past its pool's stall bound. */
    HandlerHeld,

    /** A stream's handler moved between its connection's loop and its endpoint's workers. */
    HandlerMoved,

    /** A call that changes quiche's connection and has no record of its own; only a connection whose trace is on writes them. */
    DriverCall,
}

/** Which close quiche was asked for: a transport close, or the application's (RFC 9000 §19.19). */
internal enum class CloseSpace { Transport, Application }

/** What a socket answered a datagram handed to it: [Sent], or the refusal, one kind per refusal the io reports; or [Overtaken], dropped here. */
internal enum class HandOffOutcome {
    Sent,
    WouldBlock,
    MessageTooLarge,
    NetworkUnreachable,
    HostUnreachable,
    PortUnreachable,
    NoBufferSpace,
    PermissionDenied,
    SocketClosed,
    Replaced,
    Unnamed,

    /** Never offered again: it waited for room through a silence, and quiche writes newer ones in its place. */
    Overtaken,
}

/** Whether a socket's sends wait for room: [Full] from a refusal for want of it until a send is taken again. */
internal enum class GateState { Open, Full }
