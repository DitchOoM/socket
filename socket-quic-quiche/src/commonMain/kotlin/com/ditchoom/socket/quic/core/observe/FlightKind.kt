package com.ditchoom.socket.quic.core.observe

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
 *
 * The operation stages, [OpSubmit] to [OpEnd], are records of an [OpTrail]: operation kind and id where the addresses
 * are, the stage's detail ([OpPlace], [OpThread], [OpOutcome] or [OpEndWhy]) where the length is, the stream id in `a`
 * and the stage's value in `b`.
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
}
