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
    val owed = UndeliveredStreams.now(streams)
    for (one in owed) flight.actions.owed(OwedMoment.CloseIssued, one.stream.id, one.written, one.sent, one.acked)
    when (val read = slots.paths.stats()) {
        is QuicStatsRead.Ended -> Unit
        is QuicStatsRead.Read -> {
            val stats = read.stats
            val counts = PacketCounts(stats.packetsSent, stats.packetsReceived, stats.packetsLost, stats.bytesAcked.bytes)
            flight.actions.acksAtClose(ackInClose, counts)
            flight.facts.info {
                CloseAckState(it, ackInClose, PacketNumbers.NotVisible, counts, owed.map(StreamAccount::unfinished))
            }
        }
    }
}

/** The connection ends: the account its report is built from, into the flight recording, before the recording is kept. */
internal fun ConnParts.recordOwedAtEnd() {
    if (!flight.keepsCloseAccount()) return
    for (one in UndeliveredStreams.now(streams)) flight.actions.owed(OwedMoment.Ended, one.stream.id, one.written, one.sent, one.acked)
}

/** The account in the words of the public report. */
internal fun StreamAccount.unfinished() = QuicStreamUnfinished(stream, (written - sent).bytes, (sent - acked).bytes, acked.bytes)

/**
 * An ACK rides a close only in a Handshake packet of an application close; once the handshake completed, in no 1-RTT packet:
 * quiche writes none into a closing connection's.
 */
private fun ConnParts.ackOf(error: QuicError): AckInClose =
    when (handshake.reached()) {
        Progress.Established -> AckInClose.NoneInClosePacket
        Progress.Handshaking -> if (error is QuicError.ApplicationError) AckInClose.HandshakePacketsOnly else AckInClose.NoneInClosePacket
    }
