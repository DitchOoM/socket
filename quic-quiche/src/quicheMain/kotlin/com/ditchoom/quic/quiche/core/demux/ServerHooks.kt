
package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Counter
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnSink
import com.ditchoom.quic.quiche.core.conn.ConnectReport
import com.ditchoom.quic.quiche.core.conn.EarlyReport
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.conn.HeldReads
import com.ditchoom.quic.quiche.core.conn.Qlog
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.udp.EncodedSockAddr
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** An address as quiche reads it, or that it has no form quiche takes. */
internal sealed interface Encoding {
    class Encoded(
        val sockAddr: EncodedSockAddr,
    ) : Encoding

    data object Unencodable : Encoding
}

/** Who the server accepted, told to the edge before the connection is built: its address and the id the server picked. */
internal class AcceptedPeer(
    val peer: PathKey,
    val scid0: Long,
    val scid1: Long,
)

/** What the edge made of an accepted connection: the connection, what counts its bytes while it waits for an accept, and what frees the edge's own part of it. */
internal class Opened(
    val conn: Conn,
    val arrivals: WaitingBytes,
    val freed: Runnable,
)

/**
 * What a server's demux asks of the edge above it, handed down when the server is built. [encode] encodes a sender, or
 * the local address its datagram arrived on, for quiche; [open] builds the caller-facing side of an accepted
 * connection around the [ConnBuild] it is given and returns the connection that build made.
 */
internal class ServerHooks(
    val encode: (PathKey) -> Encoding,
    val open: (AcceptedPeer, ConnBuild) -> Opened,
)

private enum class HandshakePhase { Running, Done }

/**
 * Whether an accepted connection's handshake completed: marked inside the connection when it is reported, which is before
 * any end, and read by the server's loop once the connection ended.
 */
@Published
@OptIn(ExperimentalAtomicApi::class)
internal class HandshakeMark {
    private val completed = AtomicInt(0)

    fun complete() = completed.store(1)

    fun completed(): Boolean = completed.load() == 1
}

/**
 * An accepted connection's sink: the edge's [inner] sink, and the count of handshakes in progress that [Admission]
 * bounds, decremented once when the handshake completes or the connection ends first; a completion is [marked].
 */
@Confined
internal class HandshakeSink(
    private val inner: ConnSink,
    private val inProgress: Counter,
    private val marked: HandshakeMark,
) : ConnSink {
    private var phase = HandshakePhase.Running

    override fun established(report: ConnectReport) {
        marked.complete()
        finish()
        inner.established(report)
    }

    override fun earlyData(report: EarlyReport) = inner.earlyData(report)

    override fun incoming(
        stream: QuicStreamId,
        arrival: Arrival,
    ) = inner.incoming(stream, arrival)

    override fun ticket(
        bytes: NativeBytes,
        length: Int,
    ) = inner.ticket(bytes, length)

    override fun ended(
        end: ConnEnd,
        held: HeldReads,
        outcome: CloseOutcome,
        handshake: HandshakeFate,
    ) {
        finish()
        inner.ended(end, held, outcome, handshake)
    }

    override fun released(qlog: Qlog) = inner.released(qlog)

    private fun finish() {
        if (phase == HandshakePhase.Done) return
        phase = HandshakePhase.Done
        inProgress.decrement()
    }
}
