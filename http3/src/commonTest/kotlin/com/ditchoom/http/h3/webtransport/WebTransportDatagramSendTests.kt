@file:OptIn(ExperimentalIoApi::class)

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
import com.ditchoom.http.h3.carried
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** Layer 1: a session's datagram send puts its Quarter Stream ID in front, and learns its largest payload from refusals. */
class WebTransportDatagramSendTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val table = testSessions(limit = WebTransportSessionLimit(8u))
    private val datagrams = FakeDatagrams()
    private val link = QuicLink(FakeQuicConnection(datagrams = datagrams), TransportConfig.Default.leaked())
    private val carried = link.carried()
    private val demux = WebTransportDatagramDemux(link, FixtureBuffers)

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
        val send = demux.registerQueued(session(8), carried)
        val body = payload(7, 8)
        assertSame(DatagramSend.Sent, send.send(body))
        assertEquals(2, body.remaining())
        assertEquals(listOf(listOf<Byte>(2, 7, 8)), datagrams.sent, "session 8 is quarter 2")
    }

    @Test
    fun aValueIsSentBehindTheQuarterIdByItsOwnEncoderWhicheverEncoderCameBefore() {
        val send = demux.registerQueued(session(8), carried)
        assertSame(DatagramSend.Sent, send.send(5, OneByte))
        assertSame(DatagramSend.Sent, send.send(6, TwoBytes))
        assertSame(DatagramSend.Sent, send.send(payload(9)))
        assertSame(DatagramSend.Sent, send.send(7, OneByte))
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
        val send = demux.registerDirect(session(4L * 100), carried) { }
        send.send(payload(1))
        assertEquals(listOf(listOf<Byte>(0x40, 100, 1)), datagrams.sent)
    }

    @Test
    fun theLargestPayloadIsTheConnectionsLessTheSessionsIdInFrontOfIt() {
        val send = demux.registerQueued(session(0), carried)
        assertEquals(1_199.bytes, send.maxPayload, "the connection's 1200 less the one-byte id")
        datagrams.maxPayload = 1_000.bytes // the path MTU moved
        assertEquals(999.bytes, send.maxPayload)
        datagrams.maxPayload = 0.bytes
        assertEquals(0.bytes, send.maxPayload, "a connection that carries no datagrams leaves no room")
    }

    @Test
    fun aSendAfterTheSessionEndedOrWasNeverEstablishedOrItsFlowWasClosedSendsNothing() =
        recordedTest {
            val core = session(0)
            val send = demux.registerQueued(core, carried)
            val end = WebTransportSessionEnd.ByPeer(WebTransportClose.Clean)
            core.settle(end)
            assertSame(DatagramSend.Dropped.Closed, send.send(payload(1)))

            val refused = (table.admit(QuicStreamId(4)) as SessionAdmit.Admitted).session
            val refusedSend = demux.registerQueued(refused, carried)
            refused.notEstablished(H3Stream.both(FakeStream(4, ConnectStreamPeer()), FixtureBuffers, TransportConfig.Default.leaked()))
            assertSame(DatagramSend.Dropped.Closed, refusedSend.send(payload(1)))

            val closedFlow = demux.registerQueued(session(8), carried)
            closedFlow.close()
            assertSame(DatagramSend.Dropped.Closed, closedFlow.send(payload(1)))
            assertEquals(emptyList(), datagrams.sent)
        }

    @Test
    fun theConnectionsAnswersArePassedOn() {
        val send = demux.registerQueued(session(0), carried)
        datagrams.nextSend = DatagramSend.Dropped.TooBig
        assertSame(DatagramSend.Dropped.TooBig, send.send(payload(1)))
        datagrams.nextSend = DatagramSend.Dropped.Closed
        assertSame(DatagramSend.Dropped.Closed, send.send(payload(1)))
        datagrams.nextSend = DatagramSend.Dropped.Full
        assertSame(DatagramSend.Dropped.Full, send.send(payload(1)))
    }
}
