@file:OptIn(ExperimentalSansIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.Where

// What a close leaves unacknowledged, told so a report that is not Clean explains itself from one run: when the close was
// handed to quiche (the acknowledgements as they stood) and what the connection's report held at its end.

/** When a connection's per-stream account was read: as the close was handed to quiche, or as the connection ended. */
@InternalQuicApi
enum class OwedMoment {
    /** The close was issued: the acknowledgements as they stood, before anything of the close left. */
    CloseIssued,

    /** The connection ended: the account its report is built from. */
    Ended,
}

/** Whether the packet that carries a close holds an ACK. */
enum class AckInClose {
    /**
     * The close packet carries no ACK: quiche writes none into a closing connection's 1-RTT packets, whatever the close,
     * so what the peer sent after its last ACK of ours stays unacknowledged to it.
     */
    NoneInClosePacket,

    /** An application close before the handshake finished: quiche acknowledges in its Handshake packets only, never in a 1-RTT one. */
    HandshakePacketsOnly,
}

/** The packet numbers each side had acknowledged when a close was issued. */
sealed interface PacketNumbers {
    /** quiche exposes neither side's largest acknowledged packet number; only the counts of [CloseAckState] are read. */
    data object NotVisible : PacketNumbers
}

/** What quiche counted over the connection at the moment of a close, in QUIC packets and bytes. */
class PacketCounts
    @InternalQuicApi
    constructor(
        val sent: Long,
        val received: Long,
        val lost: Long,
        /** Bytes of ours the peer acknowledged, over the connection. */
        val bytesAcked: ByteCount,
    ) {
        override fun toString(): String = "PacketCounts(sent=$sent, received=$received, lost=$lost, bytesAcked=$bytesAcked)"
    }

/**
 * A close was issued to quiche on this connection: whether its packet holds an ACK ([ackInClose]), the largest packet numbers
 * each side had acknowledged ([packetNumbers]), the packets quiche counted by then ([counts]) and, for each stream whose peer had
 * not acknowledged all it was written, [streams]: bytes never sent, sent without an ACK, and acknowledged. Told once per close.
 */
@Value
class CloseAckState
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val ackInClose: AckInClose,
        val packetNumbers: PacketNumbers,
        val counts: PacketCounts,
        val streams: List<QuicStreamUnfinished>,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = if (streams.isEmpty()) Level.Info else Level.Warning

        override fun write(out: FactWriter) {
            out.put("ackInClose", Shown(ackInClose.name))
            out.put("packetNumbers", Shown(packetNumbers.toString()))
            out.put("sentPackets", counts.sent)
            out.put("receivedPackets", counts.received)
            out.put("lostPackets", counts.lost)
            out.put("bytesAcked", counts.bytesAcked)
            streams.forEach { it.describe(out) }
        }
    }

/**
 * A connection ended alone (its own `close(how)`) with [unfinished] left undelivered, in its transport's own typed account
 * ([Unfinished.describe]): one fact per thing, with the connection's own and each layer's above it.
 */
@Value
class QuicUnfinishedTold
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val unfinished: Unfinished,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("item", Shown(unfinished.at.toString()))
            out.put("why", Shown(unfinished.why.toString()))
            unfinished.describe(out)
        }
    }
