package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.quic.quiche.core.inject.PacketInjector
import com.ditchoom.quic.quiche.core.inject.QuicWire
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * RFC 9000 §13.1: an endpoint SHOULD treat an ACK for a packet it did not send as a connection error of type
 * PROTOCOL_VIOLATION. Our server does, at every packet level a peer may acknowledge in, and in either order of events
 * that matters: the server has sent packets in that level already, or has sent none yet.
 *
 * The last order is the one quiche used to let through (`largest_tx_pkt_num` is `None` in a space that has sent nothing,
 * and `is_some_and` made that "no error"). It is the order of h3spec's "ACK for a packet never sent": its client puts the
 * forged ACK in every 1-RTT packet it builds, and the first one rides the datagram of its Finished, read before the server
 * has sent a 1-RTT packet. See `0077-ack-before-any-send-is-an-error.patch`.
 */
internal class AckForUnsentPacketTests {
    private val closesWithProtocolViolation = Observed.WireClose(TransportCode.PROTOCOL_VIOLATION)

    private fun ackFrames() = QuicWire.padding(32) + QuicWire.ack(UNSENT_PACKET_NUMBER)

    private fun forged(
        level: PacketInjector.Level,
        arrival: Tamper.Packet.Arrival,
    ) = Tamper.Packet(level, PacketInjector.Edit(payload = { ackFrames() }), arrival)

    private fun observe(tamper: Tamper): Observed = recordedBlocking { H3SpecTransportRowRunner.observe(tamper) }

    /**
     * quiche closes a connection none of whose packets was processed without a word (`close` with `recv_count == 0`: nothing
     * is sent to a source that may be forged), so the first Initial's close is local only. The error is the one the RFC names.
     */
    @Test
    fun anAckInTheFirstInitialClosesWithProtocolViolation() {
        assertEquals(
            Observed.SilentClose(TransportCode.PROTOCOL_VIOLATION),
            observe(Tamper.FirstInitial(QuicWire.ack(UNSENT_PACKET_NUMBER))),
        )
    }

    @Test
    fun anAckInHandshakeIsAProtocolViolation() {
        assertEquals(
            closesWithProtocolViolation,
            observe(forged(PacketInjector.Level.Handshake, Tamper.Packet.Arrival.AfterServerFlight)),
        )
    }

    @Test
    fun anAckInOneRttAfterTheServerSentOneRttIsAProtocolViolation() {
        assertEquals(
            closesWithProtocolViolation,
            observe(forged(PacketInjector.Level.OneRtt, Tamper.Packet.Arrival.AfterServerFlight)),
        )
    }

    @Test
    fun anAckInOneRttBeforeTheServerSentAnyOneRttIsAProtocolViolation() {
        assertEquals(
            closesWithProtocolViolation,
            observe(forged(PacketInjector.Level.OneRtt, Tamper.Packet.Arrival.WithClientFinished)),
        )
    }

    /** The red half: a first Initial with no ACK, or a packet no key opens, is not answered with the close. */
    @Test
    fun withoutAnAckTheSameFlightsAreNotClosed() {
        val unsent = Tamper.FirstInitial(QuicWire.ack(UNSENT_PACKET_NUMBER))
        val tampers =
            listOf(
                unsent.broken(),
                forged(PacketInjector.Level.Handshake, Tamper.Packet.Arrival.AfterServerFlight).broken(),
                forged(PacketInjector.Level.OneRtt, Tamper.Packet.Arrival.AfterServerFlight).broken(),
                forged(PacketInjector.Level.OneRtt, Tamper.Packet.Arrival.WithClientFinished).broken(),
            )
        for (tamper in tampers) {
            val observed = observe(tamper)
            assertTrue(
                observed != closesWithProtocolViolation && observed !is Observed.SilentClose,
                "a flight with no usable ACK ended in $observed",
            )
        }
    }
}
