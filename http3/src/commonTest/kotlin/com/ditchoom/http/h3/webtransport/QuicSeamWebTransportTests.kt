package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.Disposition
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.ReceiveAbandoned
import com.ditchoom.http.h3.StalledStream
import com.ditchoom.http.h3.carried
import com.ditchoom.http.h3.h3StreamOf
import com.ditchoom.http.h3.peerStream
import com.ditchoom.io.datagram.ConcurrentReceiveException
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.readKeeping
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** The WebTransport seam: a data stream handed past HTTP/3's framing untouched, and the connection's datagrams. */
class QuicSeamWebTransportTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val config = TransportConfig.Default.leaked()

    private fun chunk(vararg bytes: Int): ReadBuffer {
        val buffer = FixtureBuffers.allocate(bytes.size.bytes)
        for (b in bytes) buffer.writeByte(b.toByte())
        buffer.resetForRead()
        return buffer
    }

    private fun taken(buffer: ReadBuffer): List<Byte> = List(buffer.remaining()) { buffer.readByte() }

    private fun uniStream(vararg wire: Int): Pair<H3Stream, StalledStream> {
        val peer = StalledStream(prefix = wire.toList())
        return h3StreamOf(peerStream(WT_UNI_ID, peer) as QuicIncomingStream, FixtureBuffers, config) to peer
    }

    @Test
    fun theHeaderIsReadOffTheCoreStreamAndTheNextReadIsShownTheSameBufferUncopied() =
        recordedTest {
            val (stream, _) = uniStream(0x40, 0x54, 0x04, 'h'.code, 'i'.code)
            val lent = assertIs<ReadBuffer>(stream.readNextKeeping(ReadAtLeast.Any, stream.begins(5.seconds)))
            lent.position(lent.position() + 3) // the 2-byte 0x54 type and the session id 4: the header
            stream.readKept(lent)

            val raw = assertIs<StreamHandOver.Handed>(stream.handOver()).stream
            val receive = assertIs<RawStream.ReceiveOnly>(raw).receive
            var shown: ReadBuffer? = null
            var payload = emptyList<Byte>()
            receive.seam.readKeeping(atLeast = ReadAtLeast.Any) {
                shown = it
                payload = taken(it)
            }
            assertSame(lent, shown, "the payload bytes are the lent header buffer, not a copy")
            assertEquals(listOf('h'.code.toByte(), 'i'.code.toByte()), payload)
        }

    @Test
    fun aReaderTakesTheTypeAndSessionIdAndTheRawStreamHoldsOnlyThePayload() =
        recordedTest {
            val (stream, _) = uniStream(0x40, 0x54, 0x08, 1, 2, 3)
            val reader = Http3StreamReader(stream)
            assertEquals(WebTransportWire.WT_UNI_STREAM_TYPE, reader.nextVarInt())
            assertEquals(8L, reader.nextVarInt())
            val raw = assertIs<RawStream.ReceiveOnly>(assertIs<StreamHandOver.Handed>(stream.handOver()).stream)
            assertEquals(QuicStreamId(WT_UNI_ID), raw.receive.id)
            var payload = emptyList<Byte>()
            raw.receive.seam.readKeeping { payload = taken(it) }
            assertEquals(listOf<Byte>(1, 2, 3), payload)
        }

    @Test
    fun aBidirectionalStreamIsHandedOverAsBothDirectionsAndHTTP3NoLongerClosesIt() =
        recordedTest {
            val peer = StalledStream(prefix = listOf(0x40, 0x41, 0x04, 9))
            val stream = h3StreamOf(peerStream(SERVER_BIDI_ID, peer) as QuicIncomingStream, FixtureBuffers, config)
            val reader = Http3StreamReader(stream)
            reader.nextVarInt()
            reader.nextVarInt()
            val raw = assertIs<RawStream.Both>(assertIs<StreamHandOver.Handed>(stream.handOver()).stream)
            assertEquals(QuicStreamId(SERVER_BIDI_ID), raw.id)

            stream.close()
            stream.reset(7)
            assertEquals(Disposition.Open, peer.disposition, "the stream is the WebTransport layer's now: HTTP/3 tells the peer nothing")
        }

    @Test
    fun aStreamCanBeHandedOverOnce() =
        recordedTest {
            val (stream, _) = uniStream(0x40, 0x54, 0x04)
            Http3StreamReader(stream).also { it.nextVarInt() }
            assertIs<StreamHandOver.Handed>(stream.handOver())
            assertEquals(StreamHandOver.AlreadyHandedOver, stream.handOver())
        }

    @Test
    fun aDatagramGoesOutAsItsPrefixThenItsPayloadInOneSend() {
        val datagrams = FakeDatagrams()
        val link = QuicLink(FakeQuicConnection(datagrams = datagrams), config)
        assertEquals(DatagramSend.Sent, link.carried().sendDatagram(chunk(7, 8), SessionPrefixed(1, Bytes)))
        assertEquals(listOf(listOf<Byte>(1, 7, 8)), datagrams.sent)
    }

    @Test
    fun aDatagramTheCoreRefusesAnswersTheCoresOwnReason() {
        val datagrams = FakeDatagrams(nextSend = DatagramSend.Dropped.TooBig)
        val link = QuicLink(FakeQuicConnection(datagrams = datagrams), config)
        assertSame(DatagramSend.Dropped.TooBig, link.carried().sendDatagram(chunk(2), SessionPrefixed(1, Bytes)))
        assertEquals(emptyList(), datagrams.sent)
    }

    @Test
    fun receivedDatagramsAreLentInArrivalOrderAsTheCoresOwnBuffersAndTheEndIsAnswered() =
        recordedTest {
            val datagrams = FakeDatagrams()
            val link = QuicLink(FakeQuicConnection(datagrams = datagrams), config)
            val first = chunk(1, 10)
            val second = chunk(2, 20)
            datagrams.arrive(first)
            datagrams.arrive(second)
            val end = QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError)
            datagrams.endWith(end)

            val lent = mutableListOf<ReadBuffer>()
            val ended = link.receiveDatagrams { lent.add(it) }
            assertEquals(2, lent.size)
            assertSame(first, lent[0], "the zero-copy receiver is shown the core's buffer before any copy")
            assertSame(second, lent[1])
            assertEquals("${end.asEnd()}", "${ended.end}")
        }

    @Test
    fun aSecondDatagramReceiverIsRefusedWhileTheFirstRuns() =
        recordedTest {
            val datagrams = FakeDatagrams()
            val link = QuicLink(FakeQuicConnection(datagrams = datagrams), config)
            val first = CompletableDeferred<DatagramReceipt.Closed>()
            val running = launch { first.complete(link.receiveDatagrams { }) }
            kotlinx.coroutines.yield()
            assertFailsWith<ConcurrentReceiveException> { link.receiveDatagrams { } }
            datagrams.endWith(QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError))
            running.join()
        }

    @Test
    fun aBidirectionalStreamTheServerOpensReachesTheClientsHandlerReadableAndWritable() =
        recordedTest {
            val peer = StalledStream(prefix = listOf(0x40, 0x41, 0x04, 5))
            val connection = FakeQuicConnection(ArrayDeque(), listOf(peerStream(SERVER_BIDI_ID, peer)), datagrams = FakeDatagrams())
            val link = QuicLink(connection, config)
            var id = -1L
            var firstRead: Any? = null
            link.acceptEachStream(ReceiveAbandoned.Nobody) { stream ->
                id = stream.streamId.id
                firstRead =
                    stream.readNextKeeping(ReadAtLeast.Any, stream.begins(5.seconds)).also { (it as? ReadBuffer)?.let(stream::readKept) }
                stream.send(chunk(1), Bytes, SendEnd.Finish, stream.writePolicy)
            }
            assertEquals(SERVER_BIDI_ID, id)
            assertIs<ReadBuffer>(firstRead)
        }

    private companion object {
        const val WT_UNI_ID = 3L
        const val SERVER_BIDI_ID = 1L
    }
}
