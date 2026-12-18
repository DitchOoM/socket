package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Layer 1: a session's datagram send puts its Quarter Stream ID in front, and learns its largest payload from refusals. */
class WebTransportDatagramSendTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val table = testSessions(limit = WebTransportSessionLimit(8u))
    private val datagrams = FakeDatagrams()
    private val demux =
        WebTransportDatagramDemux(
            QuicLink(FakeQuicConnection(datagrams = datagrams), TransportConfig.Default.leaked()),
            FixtureBuffers,
        )

    private fun payload(vararg bytes: Int): ReadBuffer {
        val buffer = FixtureBuffers.allocate(bytes.size.bytes)
        for (b in bytes) buffer.writeByte(b.toByte())
        buffer.resetForRead()
        return buffer
    }

    private fun session(id: Long): WebTransportSessionCore =
        (table.admit(QuicStreamId(id)) as SessionAdmit.Admitted).session.also {
            it.opened()
        }

    @Test
    fun aSendIsTheSessionsQuarterIdThenThePayloadAndLeavesThePayloadUnmoved() {
        val send = demux.registerQueued(session(8))
        val body = payload(7, 8)
        assertSame(WebTransportDatagramSend.Queued, send.send(body))
        assertEquals(2, body.remaining())
        assertEquals(listOf(listOf<Byte>(2, 7, 8)), datagrams.sent, "session 8 is quarter 2")
    }

    @Test
    fun aValueIsSentBehindTheQuarterIdByItsOwnEncoderWhicheverEncoderCameBefore() {
        val send = demux.registerQueued(session(8))
        assertSame(WebTransportDatagramSend.Queued, send.send(5, OneByte))
        assertSame(WebTransportDatagramSend.Queued, send.send(6, TwoBytes))
        assertSame(WebTransportDatagramSend.Queued, send.send(payload(9)))
        assertSame(WebTransportDatagramSend.Queued, send.send(7, OneByte))
        assertEquals(listOf(listOf<Byte>(2, 5), listOf<Byte>(2, 6, 6), listOf<Byte>(2, 9), listOf<Byte>(2, 7)), datagrams.sent)
    }

    private object OneByte : Encoder<Int> {
        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeByte(value.toByte())
        }
    }

    private object TwoBytes : Encoder<Int> {
        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeByte(value.toByte())
            buffer.writeByte(value.toByte())
        }
    }

    @Test
    fun aMultiByteQuarterIdIsEncodedAsAVarint() {
        val send = demux.registerDirect(session(4L * 100)) { }
        send.send(payload(1))
        assertEquals(listOf(listOf<Byte>(0x40, 100, 1)), datagrams.sent)
    }

    @Test
    fun theLargestPayloadIsUnknownUntilARefusalNamesIt() {
        val send = demux.registerQueued(session(0))
        assertSame(MaxPayload.Unknown, send.maxPayload())
        datagrams.nextSend = NeverThis.TooLarge(1200.bytes, 1100.bytes)
        assertEquals(
            WebTransportNeverThis.TooLarge(1199.bytes, 1099.bytes),
            send.send(payload(1)),
            "the datagram's room less the one-byte id",
        )
        assertEquals(MaxPayload.Known(1099.bytes), send.maxPayload())
        datagrams.nextSend = NeverThis.TooLarge(1200.bytes, 1000.bytes) // the path MTU moved
        send.send(payload(1))
        assertEquals(MaxPayload.Known(999.bytes), send.maxPayload())
    }

    @Test
    fun aSendAfterTheSessionEndedOrWasNeverEstablishedSendsNothing() =
        recordedTest {
            val core = session(0)
            val send = demux.registerQueued(core)
            val end = WebTransportSessionEnd.ByPeer(WebTransportClose.Clean)
            core.settle(end)
            assertEquals(WebTransportGone.SessionEnded(end), send.send(payload(1)))

            val refused = (table.admit(QuicStreamId(4)) as SessionAdmit.Admitted).session
            val refusedSend = demux.registerQueued(refused)
            refused.notEstablished(H3Stream.both(FakeStream(4, ConnectStreamPeer()), FixtureBuffers, TransportConfig.Default.leaked()))
            assertSame(WebTransportGone.SessionNotEstablished, refusedSend.send(payload(1)))
            assertEquals(emptyList(), datagrams.sent)
        }

    @Test
    fun aFullSendQueueAndAnEndedConnectionAreTheCoresAnswersPassedOn() {
        val send = demux.registerQueued(session(0))
        datagrams.nextSend = Gone.NotNegotiated
        assertSame(WebTransportGone.NotNegotiated, send.send(payload(1)))
        val end = QuicConnectionEnd.Network.Lost
        datagrams.nextSend = Gone.ConnectionEnded(end)
        assertEquals(WebTransportGone.SessionEnded(WebTransportSessionEnd.ConnectionEnded(end)), send.send(payload(1)))
        datagrams.nextSend = NotNow.QueueFull { }
        assertIs<WebTransportNotNow.QueueFull>(send.send(payload(1)))
    }
}
