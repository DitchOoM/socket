@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.DatagramQueueBoundOf
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.carried
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.datagram.ConcurrentReceiveException
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.receive
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quicError
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Layer 1: the connection's datagram demux routes by Quarter Stream ID on the fakes (RFC 9297 §2.1, draft-17 §4.5). */
class WebTransportDatagramDemuxTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val ended = QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError)
    private val table = testSessions(limit = WebTransportSessionLimit(8u))

    private fun datagram(vararg bytes: Int): ReadBuffer {
        val buffer = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
        for (b in bytes) buffer.writeByte(b.toByte())
        buffer.resetForRead()
        return buffer
    }

    private fun payload(buffer: ReadBuffer): List<Byte> = List(buffer.remaining()) { buffer.readByte() }

    private fun payload(lent: Lent): List<Byte> = List(lent.remaining) { lent.readByte() }

    private fun session(id: Long): WebTransportSessionCore =
        (table.admit(QuicStreamId(id)) as SessionAdmit.Admitted).session.also {
            it.opened()
        }

    private class Rig(
        val datagrams: FakeDatagrams,
        val carried: LinkDatagrams.Negotiated,
        val demux: WebTransportDatagramDemux,
    )

    private fun rig(datagrams: FakeDatagrams = FakeDatagrams()): Rig {
        val link = QuicLink(FakeQuicConnection(datagrams = datagrams), TransportConfig.Default.leaked())
        return Rig(datagrams, link.carried(), WebTransportDatagramDemux(link, FixtureBuffers))
    }

    @Test
    fun datagramsAreRoutedToTheSessionTheirQuarterIdNamesQueuedOrLent() =
        recordedTest {
            val rig = rig()
            val queued = rig.demux.registerQueued(session(0), rig.carried)
            val lent = mutableListOf<List<Byte>>()
            rig.demux.registerDirect(session(4), rig.carried) { lent.add(payload(this)) }
            rig.datagrams.arrive(datagram(0, 10, 11)) // quarter 0 = session 0
            rig.datagrams.arrive(datagram(1, 20)) // quarter 1 = session 4
            rig.datagrams.arrive(datagram(0, 12))
            rig.datagrams.endWith(ended)

            val end = rig.demux.run()

            assertEquals(DatagramReceipt.Closed(ended.quicError), assertIs<DatagramDemuxEnd.Stopped>(end).why)
            assertEquals(listOf(listOf<Byte>(20)), lent)
            val first = queued.take()
            val second = queued.take()
            assertEquals(listOf<Byte>(10, 11), first)
            assertEquals(listOf<Byte>(12), second)
            assertEquals(0, rig.demux.unrouted)
        }

    @Test
    fun theLentReceiverIsShownTheCoresOwnBufferPastThePrefixAndTheRingGetsACopy() =
        recordedTest {
            val rig = rig()
            val core = session(0)
            val core2 = session(4)
            val queued = rig.demux.registerQueued(core, rig.carried)
            var shown: ReadBuffer? = null
            rig.demux.registerDirect(core2, rig.carried) { shown = unguarded() }
            val toDirect = datagram(1, 9)
            val toQueue = datagram(0, 9)
            rig.datagrams.arrive(toDirect)
            rig.datagrams.arrive(toQueue)
            rig.datagrams.endWith(ended)
            rig.demux.run()

            assertSame(toDirect, shown, "no copy before the lent receiver")
            queued.receive { assertTrue(it.unguarded() !== toQueue, "the ring holds a copy, the lent bytes are gone after the call") }
        }

    @Test
    fun aDatagramForAnUnknownOrEndedSessionIsDroppedAndCountedNotAnError() =
        recordedTest {
            val rig = rig()
            val gone = session(0)
            rig.demux.registerQueued(gone, rig.carried)
            gone.settle(WebTransportSessionEnd.ByPeer(WebTransportClose.Clean))
            val live = rig.demux.registerQueued(session(4), rig.carried)
            rig.datagrams.arrive(datagram(0, 1)) // an ended session: its id is still a valid one
            rig.datagrams.arrive(datagram(7, 1)) // never opened
            rig.datagrams.arrive(datagram(1, 2))
            rig.datagrams.endWith(ended)

            assertIs<DatagramDemuxEnd.Stopped>(rig.demux.run())

            assertEquals(2, rig.demux.unrouted)
            assertEquals(listOf<Byte>(2), live.take())
        }

    @Test
    fun aFullRingDropsItsOldestAndCountsIt() =
        recordedTest {
            val rig = rig()
            val bound = (DatagramQueueBound.of(2) as DatagramQueueBoundOf.Made).bound
            val queued = rig.demux.registerQueued(session(0), rig.carried, bound)
            for (n in 1..3) rig.datagrams.arrive(datagram(0, n))
            rig.datagrams.endWith(ended)
            rig.demux.run()

            assertEquals(1, queued.dropped)
            val kept = (1..2).map { queued.take() }
            assertEquals(listOf(listOf<Byte>(2), listOf<Byte>(3)), kept)
        }

    @Test
    fun aQueuedSessionBuffersBeforeItsOpenAndALentOneDropsThem() =
        recordedTest {
            val rig = rig()
            val pendingQueued = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val pendingDirect = (table.admit(QuicStreamId(4)) as SessionAdmit.Admitted).session
            val queued = rig.demux.registerQueued(pendingQueued, rig.carried)
            var lent = 0
            rig.demux.registerDirect(pendingDirect, rig.carried) { lent++ }
            rig.datagrams.arrive(datagram(0, 5))
            rig.datagrams.arrive(datagram(1, 5))
            rig.datagrams.endWith(ended)
            rig.demux.run()

            assertEquals(0, lent)
            assertEquals(1, rig.demux.unrouted)
            assertEquals(listOf<Byte>(5), queued.take())
        }

    @Test
    fun aReaderWaitingWhenTheSessionEndsAnswersTheEnd() =
        recordedTest {
            val rig = rig()
            val core = session(0)
            val queued = rig.demux.registerQueued(core, rig.carried)
            val reading = async { queued.receive { payload(it.unguarded()) } }
            advanceUntilIdle()
            val end = WebTransportSessionEnd.ByPeer(WebTransportClose.Clean)
            core.settle(end)
            assertEquals(end, assertIs<DatagramReceipt.Closed>(reading.await()).reason)
        }

    @Test
    fun aReaderWaitingOnAnEmptyRingIsLentTheNextDatagramAndASecondReaderIsBusy() =
        recordedTest {
            val rig = rig()
            val queued = rig.demux.registerQueued(session(0), rig.carried)
            val reading = async { queued.take() }
            advanceUntilIdle()
            assertFailsWith<ConcurrentReceiveException>("one reader at a time") { queued.take() }
            rig.datagrams.arrive(datagram(0, 4, 5))
            rig.datagrams.endWith(ended)
            rig.demux.run()
            assertEquals(listOf<Byte>(4, 5), reading.await())
        }

    @Test
    fun aReceiveWhoseBlockThrowsLetsTheNextReceiveRead() =
        recordedTest {
            val rig = rig()
            val queued = rig.demux.registerQueued(session(0), rig.carried)
            rig.datagrams.arrive(datagram(0, 1))
            rig.datagrams.arrive(datagram(0, 2))
            rig.datagrams.endWith(ended)
            rig.demux.run()
            val thrown = runCatching { queued.receive { throw IllegalStateException("the block's own") } }
            assertIs<IllegalStateException>(thrown.exceptionOrNull())
            assertEquals(listOf<Byte>(2), queued.take())
        }

    @Test
    fun aMalformedQuarterIdClosesTheConnectionWithDatagramErrorAndRoutesNothingAfter() =
        recordedTest {
            val short = rig().also { it.datagrams.arrive(datagram()) }
            assertEquals(DatagramViolation.TooShort, assertIs<DatagramDemuxEnd.Violated>(short.demux.run()).violation)

            val cut = rig().also { it.datagrams.arrive(datagram(0x40)) } // a 2-byte varint with one byte
            assertEquals(DatagramViolation.TooShort, assertIs<DatagramDemuxEnd.Violated>(cut.demux.run()).violation)

            val huge = rig()
            val queued = huge.demux.registerQueued(session(0), huge.carried)
            huge.datagrams.arrive(datagram(0xD0, 0, 0, 0, 0, 0, 0, 0)) // 2^60: one over the largest quarter id
            huge.datagrams.arrive(datagram(0, 1))
            val violated = assertIs<DatagramDemuxEnd.Violated>(huge.demux.run())
            assertEquals(DatagramViolation.QuarterIdTooLarge(1L shl 60), violated.violation)
            assertEquals(0x33L, violated.violation.errorCode)
            assertEquals(0, queued.dropped)
            queued.ended()
        }

    @Test
    fun aLentReceiverThatThrowsEndsItsOwnSessionAndTheOthersKeepTheirDatagrams() =
        recordedTest {
            val rig = rig()
            val failing = session(0)
            val boom = IllegalStateException("boom")
            rig.demux.registerDirect(failing, rig.carried) { throw boom }
            val other = rig.demux.registerQueued(session(4), rig.carried)
            rig.datagrams.arrive(datagram(0, 1))
            rig.datagrams.arrive(datagram(1, 2))
            rig.datagrams.endWith(ended)
            rig.demux.run()

            val end = assertIs<SessionState.Ended>(failing.state()).end
            assertEquals(WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.HandlerFailed(boom)), end)
            assertEquals(listOf<Byte>(2), other.take())
        }

    @Test
    fun aSessionIsRemovedWhenItEndsSoItsLaterDatagramsAreUnroutedDrops() =
        recordedTest {
            val rig = rig()
            val core = session(0)
            rig.demux.registerQueued(core, rig.carried)
            core.settle(WebTransportSessionEnd.ByPeer(WebTransportClose.Clean))
            rig.datagrams.arrive(datagram(0, 1))
            rig.datagrams.endWith(ended)
            rig.demux.run()
            assertEquals(1, rig.demux.unrouted)
        }

    @Test
    fun aSessionWhoseConnectWasRefusedLeavesTheDemux() =
        recordedTest {
            val rig = rig()
            val core = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            rig.demux.registerQueued(core, rig.carried)
            assertEquals(1, rig.demux.registered)
            core.notEstablished(H3Stream.both(FakeStream(0, ConnectStreamPeer()), FixtureBuffers, TransportConfig.Default.leaked()))
            assertEquals(0, rig.demux.registered, "a refused session never ends, so its refusal removes it")
        }
}

/** The next datagram of the session, copied out of the lend. */
private suspend fun SessionDatagrams.Queued.take(): List<Byte> =
    when (val got = receive { datagram -> datagram.unguarded().let { bytes -> List(bytes.remaining()) { bytes.readByte() } } }) {
        is DatagramReceipt.Received -> got.value
        is DatagramReceipt.Closed -> error("closed: ${got.reason}")
    }
