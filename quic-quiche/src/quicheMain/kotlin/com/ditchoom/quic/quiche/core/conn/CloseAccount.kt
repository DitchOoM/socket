package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.AckInClose
import com.ditchoom.quic.CloseAckState
import com.ditchoom.quic.OwedMoment
import com.ditchoom.quic.PacketCounts
import com.ditchoom.quic.PacketNumbers
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.QuicStreamUnfinished
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.observe.info

// What the peer had not acknowledged, read when a close is handed to quiche and again when the connection ends: per stream the
// bytes written, put in a packet and acknowledged (quiche's send counts, which survive a reset), and, at the close, whether its
// packet holds an ACK and what quiche had counted. Read only when somebody keeps it (an observer, the trace, the test evidence
// kept at the end), so a connection nobody watches reads nothing. Inside the connection only.

/** Runs [step], which may hand quiche a close of [error]; when it did, reads what the peer had not acknowledged as the close left it. */
internal inline fun <T> ConnParts.handing(
    error: QuicError,
    step: () -> T,
): T {
    val wasHanded = life.view() is Life.Handed
    return step().also { if (!wasHanded && life.view() is Life.Handed) issuedClose(error) }
}

/** The error the CONNECTION_CLOSE a [choice] hands quiche carries: a graceful close ends with NO_ERROR. */
internal fun errorHanded(choice: CloseChoice): QuicError =
    when (choice) {
        is CloseChoice.Graceful -> QuicError.NoError
        is CloseChoice.Immediate -> choice.error
    }

/** A close of [error] was handed to quiche, which has written none of it yet. */
internal fun ConnParts.issuedClose(error: QuicError) {
    if (!flight.keepsCloseAccount()) return
    val ackInClose = ackOf(error)
    val owed = UndeliveredStreams.of(streams, streams.io)
    for (i in 0 until owed.size) {
        flight.actions.owed(
            OwedMoment.CloseIssued,
            owed.stream(i).id,
            owed.written(i),
            owed.sent(i),
            owed.acked(i),
        )
    }
    when (val read = slots.paths.stats()) {
        is QuicStatsRead.Ended -> Unit
        is QuicStatsRead.Read -> {
            val stats = read.stats
            val counts = PacketCounts(stats.packetsSent, stats.packetsReceived, stats.packetsLost, stats.bytesAcked.bytes)
            flight.actions.acksAtClose(ackInClose, counts)
            flight.facts.info {
                val split =
                    List(owed.size) { i ->
                        val written = owed.written(i)
                        val sent = owed.sent(i)
                        QuicStreamUnfinished(owed.stream(i), (written - sent).bytes, (sent - owed.acked(i)).bytes, owed.acked(i).bytes)
                    }
                CloseAckState(it, ackInClose, PacketNumbers.NotVisible, counts, split)
            }
        }
    }
}

/** The connection ends: the account its report is built from, into the flight recording, before the recording is kept. */
internal fun ConnParts.recordOwedAtEnd() {
    if (!flight.keepsCloseAccount()) return
    val owed = UndeliveredStreams.of(streams, streams.io)
    for (i in 0 until owed.size) flight.actions.owed(OwedMoment.Ended, owed.stream(i).id, owed.written(i), owed.sent(i), owed.acked(i))
}

/**
 * An ACK rides a close only in a Handshake packet of an application close; once the handshake completed, in no 1-RTT packet:
 * quiche writes none into a closing connection's.
 */
private fun ConnParts.ackOf(error: QuicError): AckInClose =
    when (handshake.reached()) {
        Progress.Established -> AckInClose.NoneInClosePacket
        Progress.Handshaking -> if (error is QuicError.ApplicationError) AckInClose.HandshakePacketsOnly else AckInClose.NoneInClosePacket
    }
