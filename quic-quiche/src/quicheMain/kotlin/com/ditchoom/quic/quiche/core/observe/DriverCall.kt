package com.ditchoom.quic.quiche.core.observe

/**
 * What a connection's driver does to quiche that no other record says: with the datagrams, passes, timeouts, writes, closes and
 * ids recorded beside them, all a replay needs to put a fresh quiche through the same. Its two numbers, by call:
 *
 * | call | path | a | b |
 * |---|---|---|---|
 * | [Edition] | 0 | which records the recording holds, first of all: from 1 on the passes that found quiche dry (`PASS 0 All`), from 2 on the skipped numbers too, from 3 on each datagram at the time quiche wrote it and, where its pacer held it, [Departs]. A recording without it holds neither. A later one with [CLAIM_ENDED] ends the claim: from there on the recording is not the whole connection | why the claim ended: [MORE_PATHS] or [SEVERAL_PATHS] |
 * | [FirstRtt] | 0 | the round trip the handshake assumes, ns | its first PTO ceiling, ns; 0 for none |
 * | [Resumed] | 0 | 1 when the handshake resumed a session, else 0 | 0 |
 * | [Ping] | 0 | quiche's code | 0 |
 * | [ProbeNow] | 0 | quiche's code | 0 |
 * | [ArrivedOn] | the path the datagram recorded just before arrived on, as every later one until the next such record | 0 | 0 |
 * | [LeavesOn] | the path the datagram recorded just after leaves on, as every later one until the next such record | 0 | 0 |
 * | [WriteRoom] | 0 | the most bytes a datagram may have, from the one recorded just after to the next such record | 0 |
 * | [Window] | 0 | the congestion window a stream write just met, when it changed since the last write | quiche's smoothed round trip, ns |
 * | [PathProbed] | the probed path | the round trip it assumes, ns | 1 when quiche probed it, 0 when it refused |
 * | [PathMigrated] | the path migrated to | 1 when quiche did, 0 when it refused | 0 |
 * | [PathRequeued] | the path left | quiche's code | 0 |
 * | [PathRetired] | the path left | quiche's code | 0 |
 * | [StreamRead] | 0 | the stream | bytes read, plus 2^32 when they end it; -1 less the code of a reset read |
 * | [StreamStopped], [StreamReset] | 0 | the stream | the application's code |
 * | [StreamPriority] | 0 | the stream | its urgency, plus 2^32 when it is incremental |
 * | [StreamLetGo] | 0 | the stream, whose capacity was asked and which quiche let go | quiche's code |
 * | [DatagramOffered] | 0 | its length | quiche's code |
 * | [DatagramTaken] | 0 | its length | 0 |
 * | [DatagramsPurged] | 0 | how many | 0 |
 * | [EarlyStreamsReset] | 0 | 0 | 0 |
 * | [NumberSkipped] | 0 | how many packet numbers quiche skipped (RFC 9000 §21.4) in the write recorded just after | 0 |
 * | [Departs] | 0 | how long after the write recorded just after quiche's pacer wants that datagram on the wire, ns; none where it may go at once. Never a time quiche measures a round trip from | 0 |
 *
 * No address, token, ticket or key is ever a number here.
 */
internal enum class DriverCall {
    Edition,
    FirstRtt,
    Resumed,
    Ping,
    ProbeNow,
    ArrivedOn,
    LeavesOn,
    WriteRoom,
    Window,
    PathProbed,
    PathMigrated,
    PathRequeued,
    PathRetired,
    StreamRead,
    StreamStopped,
    StreamReset,
    StreamPriority,
    StreamLetGo,
    DatagramOffered,
    DatagramTaken,
    DatagramsPurged,
    EarlyStreamsReset,
    NumberSkipped,
    Departs,
}

/** The [DriverCall.Edition] of a recording that no longer says all that its first one claimed. */
internal const val CLAIM_ENDED = 0L

/** Why a claim ended: the connection met more addresses than a recording numbers, and the later ones share one number. */
internal const val MORE_PATHS = 1L

/** Why a claim ended: both ends hold several paths at once (RFC 10069), whose ids, opening and abandoning no recording tells and no replay plays yet. */
internal const val SEVERAL_PATHS = 2L

/** The [DriverCall.Edition] a traced connection records: its dry passes, its skipped numbers and the times of its writes are in its recording. */
internal const val RECORDING_EDITION = 3L
