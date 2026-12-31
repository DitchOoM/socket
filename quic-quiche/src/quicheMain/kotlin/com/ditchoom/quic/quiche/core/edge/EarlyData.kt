package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.quiche.core.conn.FirstFlight
import com.ditchoom.quic.quiche.core.conn.Offer
import com.ditchoom.quic.quiche.core.conn.forgetParams
import com.ditchoom.quic.quiche.core.conn.offerSession
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.session.QuicEarlyDataScope
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.SessionTrust
import com.ditchoom.quic.session.TicketOffer

/**
 * Offers [resumption]'s ticket on a client connection quiche created and has not sent on, whose server is checked as [trust] says: a ticket
 * won under another check is kept from quiche. With early data the first
 * flight is held until the caller's 0-RTT block returns, so its writes leave with the ClientHello;
 * without it the parameters the ticket remembers are not offered, being 0-RTT's alone.
 */
internal fun offerOf(
    q: QuicheConnRef,
    resumption: QuicResumption,
    trust: SessionTrust,
    factory: BufferFactory,
): Offer =
    when (resumption) {
        QuicResumption.None -> Offer.NoTicket
        is QuicResumption.Resume -> offered(q, resumption.ticket, trust, FirstFlight.Immediate, factory)
        is QuicResumption.ResumeWithEarlyData -> offered(q, resumption.ticket, trust, FirstFlight.HeldForEarlyData, factory)
    }

private fun offered(
    q: QuicheConnRef,
    ticket: QuicSessionTicket,
    trust: SessionTrust,
    flight: FirstFlight,
    factory: BufferFactory,
): Offer =
    when (val offer = ticket.offerUnder(trust)) {
        is TicketOffer.Withheld -> Offer.Withheld(offer.why)
        is TicketOffer.Session -> offeredTo(q, offer.serialized, flight, factory)
    }

private fun offeredTo(
    q: QuicheConnRef,
    serialized: ReadBuffer,
    flight: FirstFlight,
    factory: BufferFactory,
): Offer {
    val buffer = factory.allocate(serialized.remaining().bytes)
    try {
        buffer.write(serialized)
        val length =
            when (flight) {
                FirstFlight.Immediate -> forgetParams(buffer)
                FirstFlight.HeldForEarlyData -> buffer.position()
            }
        return when (val addressed = NativeBytes.of(buffer)) {
            is Addressed.Native -> offerSession(q, addressed.bytes, length, flight)
            is Addressed.NotAddressable -> raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.HandshakeFailed)
        }
    } finally {
        buffer.freeNativeMemory()
    }
}

/**
 * Runs the caller's [QuicResumption.ResumeWithEarlyData] block once, where [offer] says it belongs: before the first
 * flight when quiche took the ticket, so its writes go as 0-RTT, and after [awaitEstablished] otherwise, as ordinary
 * data, so never before the server passed its check. [awaitEstablished] runs exactly once either way. Run after it, the
 * block meeting the connection's end does not fail the connect: the next operation reports the end, as it would had
 * the end come after the block.
 */
internal suspend fun CoreConnection.runEarlyData(
    resumption: QuicResumption,
    offer: Offer,
    awaitEstablished: suspend () -> Unit,
) {
    val block =
        when (resumption) {
            QuicResumption.None, is QuicResumption.Resume -> return awaitEstablished()
            is QuicResumption.ResumeWithEarlyData -> resumption.write
        }
    val scope = CoreEarlyDataScope(this)
    when (flightOf(offer)) {
        FirstFlight.HeldForEarlyData -> {
            try {
                scope.block()
            } finally {
                releaseFirstFlight()
            }
            awaitEstablished()
        }
        // The ticket was not offered, so there is no 0-RTT: the block's bytes are ordinary data.
        FirstFlight.Immediate -> {
            awaitEstablished()
            outlivingTheEnd({ end() is EdgeEnd.Ended }) { scope.block() }
        }
    }
}

/**
 * The part of a core connection a [QuicResumption.ResumeWithEarlyData] block sees: its two ways to open a stream, which
 * open and answer as the public connection's do.
 */
private class CoreEarlyDataScope(
    private val connection: CoreConnection,
) : QuicEarlyDataScope {
    private val streams = PublicStreams(connection, connection.codes)

    override val bufferFactory: BufferFactory get() = connection.bufferFactory

    override suspend fun open(wait: Deadline): Outcome<QuicStream, StreamNotOpened> = streams.openBoth(connection, wait)

    override suspend fun openUni(wait: Deadline): Outcome<QuicSendStream, StreamNotOpened> = streams.openSending(connection, wait)
}

private fun flightOf(offer: Offer): FirstFlight =
    when (offer) {
        is Offer.Offered -> offer.flight
        is Offer.NoTicket, is Offer.Withheld, is Offer.Unusable -> FirstFlight.Immediate
    }

/**
 * Memory with an address from [factory], the one a connection's datagrams already proved addressable; memory without
 * one raises, as the connect's own allocations do.
 */
internal fun nativeOf(factory: BufferFactory): (Int) -> NativeBytes =
    { size ->
        val buffer = factory.allocate(size.bytes)
        when (val addressed = NativeBytes.of(buffer)) {
            is Addressed.Native -> addressed.bytes
            is Addressed.NotAddressable -> raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.HandshakeFailed)
        }
    }
