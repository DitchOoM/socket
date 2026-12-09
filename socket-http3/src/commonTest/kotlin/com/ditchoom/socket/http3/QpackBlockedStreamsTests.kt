package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Fault
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.InsertCount
import com.ditchoom.http.h3.QpackDecoderInstruction
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackFieldSectionPrefix
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QpackPrefixedInteger
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * RFC 9204 §2.1.2: more blocked streams than the SETTINGS_QPACK_BLOCKED_STREAMS we advertised is a connection error of
 * type QPACK_DECOMPRESSION_FAILED, counted without a race; and a section's wait for the encoder stream ends when its stream
 * is reset or the connection closes (§4.4.2), giving its place back.
 */
class QpackBlockedStreamsTests {
    private val emitted = mutableListOf<QpackDecoderInstruction>()

    private fun decoder(
        maxBlocked: Long,
        connectionEnded: CompletableDeferred<Throwable>? = null,
    ) = QpackDecoder(4096, RecordingQpackDecoderStream { emitted += it }, 64 * 1024, maxBlocked) {
        connectionEnded?.await() ?: kotlinx.coroutines.awaitCancellation()
    }

    /** A section with Required Insert Count [ric] whose one field line is the dynamic entry [ric] - 1 (post-base against Base 0). */
    private fun waitingFor(ric: Long): ReadBuffer {
        val buf: PlatformBuffer = BufferFactory.Default.allocate(64)
        QpackFieldSectionPrefix.encode(buf, InsertCount(ric), 0, 4096 / 32)
        QpackPrefixedInteger.encode(buf, ric - 1, prefixBits = 4, firstByteFlags = 0x10) // post-base index
        buf.resetForRead()
        return buf
    }

    private suspend fun QpackDecoder.insert(n: Int) {
        if (insertCountValue == InsertCount.ZERO) applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096))
        repeat(n) { applyEncoderInstruction(QpackEncoderInstruction.InsertWithLiteralName("x-$it", "v")) }
    }

    // --- the count: one compare-and-set decides every entry ---------------------------------------------------------

    @Test
    fun aStreamRacingForTheLastPlaceCannotTakeItTwice() {
        val gate = QpackBlockedStreams()
        var inner: Boolean? = null
        // The other stream takes the last place between this one's read of the count and its attempt to change it.
        val outer = gate.tryEnter(limit = 1) { if (inner == null) inner = gate.tryEnter(limit = 1) }
        assertEquals(true, inner)
        assertFalse(outer, "the count changed under the attempt: it must be read again, and the place is gone")
        assertEquals(1, gate.count)
    }

    @Test
    fun aStreamRacingForOneOfTwoPlacesGetsTheOther() {
        val gate = QpackBlockedStreams()
        var inner = false
        val outer = gate.tryEnter(limit = 2) { if (!inner) inner = gate.tryEnter(limit = 2) }
        assertTrue(inner && outer)
        assertEquals(2, gate.count)
        gate.leave()
        assertEquals(1, gate.count)
    }

    @Test
    fun aStreamLeavingWhileAnotherEntersLeavesTheCountExact() {
        val gate = QpackBlockedStreams()
        assertTrue(gate.tryEnter(limit = 2))
        var left = false
        // The first leaves between the second's read (1) and its attempt: the stale 1 -> 2 must not be stored.
        val outer =
            gate.tryEnter(limit = 2) {
                if (!left) {
                    left = true
                    gate.leave()
                }
            }
        assertTrue(outer)
        assertEquals(1, gate.count, "one stream is blocked: the leaver's place was not counted again")
    }

    // --- the limit ---------------------------------------------------------------------------------------------------

    @Test
    fun oneBlockedStreamTooManyIsAConnectionError_andFreedPlacesAreReusable() =
        recordedTest {
            val d = decoder(maxBlocked = 2)
            val results =
                (0L until 3L).map { i ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching {
                            d.decodeSection(
                                waitingFor(1),
                                Http3StreamId(
                                    4 * i,
                                ),
                                null,
                            )
                        }
                    }
                }
            // Two are parked on the encoder stream; the third found the limit reached.
            val third = results[2].await().exceptionOrNull() as Http3StreamException
            assertEquals(Http3Fault.QpackBlockedStreamsExceeded(2), third.violation)
            assertEquals(Http3ErrorCode.QPACK_DECOMPRESSION_FAILED, third.errorCode)
            assertEquals(2, d.blockedStreamCount)

            d.insert(1) // the entry both waiting sections need
            assertEquals(1, results[0].await().getOrThrow().size)
            assertEquals(1, results[1].await().getOrThrow().size)
            assertEquals(0, d.blockedStreamCount, "both left the count when they unblocked")

            val again = async(start = CoroutineStart.UNDISPATCHED) { d.decodeSection(waitingFor(2), Http3StreamId(40), null) }
            assertEquals(1, d.blockedStreamCount, "a freed place is taken again")
            d.insert(2)
            assertEquals(1, again.await().size)
        }

    @Test
    fun aSectionThatNeedsNothingNewIsNeverBlocked() =
        recordedTest {
            val d = decoder(maxBlocked = 0)
            d.insert(1)
            assertEquals(
                1,
                d.decodeSection(waitingFor(1), Http3StreamId(0), null).size,
                "its entries are all in: it is not a blocked stream",
            )
        }

    // --- the wait ends with its stream or its connection ---------------------------------------------------------------

    private class Stream(
        val abandoned: CompletableDeferred<Throwable> = CompletableDeferred(),
    ) : BlockedSection {
        var detached = 0

        override fun detach(section: ReadBuffer): ReadBuffer {
            detached++
            return section
        }

        override suspend fun awaitAbandoned(): Throwable = abandoned.await()
    }

    @Test
    fun aResetStreamEndsItsWait_isCancelled_andGivesItsPlaceBack() =
        recordedTest {
            val d = decoder(maxBlocked = 1)
            val stream = Stream()
            val waiting =
                async(
                    start = CoroutineStart.UNDISPATCHED,
                ) { runCatching { d.decodeSection(waitingFor(1), Http3StreamId(8), null, stream) } }
            assertEquals(1, d.blockedStreamCount)
            assertEquals(1, stream.detached, "the section is detached from the stream before it waits, so the stream can be watched")

            val reset = Http3StreamException(Http3Violation.StreamResetByPeer(0x10c))
            stream.abandoned.complete(reset)
            assertSame(reset, waiting.await().exceptionOrNull())
            assertEquals(0, d.blockedStreamCount)
            assertEquals(listOf<QpackDecoderInstruction>(QpackDecoderInstruction.StreamCancellation(Http3StreamId(8))), emitted)

            // The place is free for the next stream, and the decoder still works.
            d.insert(1)
            assertEquals(1, d.decodeSection(waitingFor(1), Http3StreamId(12), null).size)
        }

    @Test
    fun theConnectionEndingEndsEveryWait() =
        recordedTest {
            val ended = CompletableDeferred<Throwable>()
            val d = decoder(maxBlocked = 5, connectionEnded = ended)
            val waits =
                (0L until 3L).map {
                    async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching {
                            d.decodeSection(
                                waitingFor(1),
                                Http3StreamId(
                                    4 * it,
                                ),
                                null,
                            )
                        }
                    }
                }
            assertEquals(3, d.blockedStreamCount)
            val closed = IllegalStateException("connection closed")
            ended.complete(closed)
            for (w in waits) assertSame(closed, w.await().exceptionOrNull())
            assertEquals(0, d.blockedStreamCount)
        }

    @Test
    fun aCancelledWaitGivesItsPlaceBack() =
        recordedTest {
            val d = decoder(maxBlocked = 1)
            val job = launch(start = CoroutineStart.UNDISPATCHED) { d.decodeSection(waitingFor(1), Http3StreamId(0), null) }
            runCurrent()
            yield()
            assertEquals(1, d.blockedStreamCount)
            job.cancelAndJoin()
            assertEquals(0, d.blockedStreamCount)
            assertTrue(emitted.none { it is QpackDecoderInstruction.SectionAck })
        }

    @Test
    fun aWaitThatEndsInInsertsDecodesTheDetachedCopy() =
        recordedTest {
            val d = decoder(maxBlocked = 1)
            val stream = Stream()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { d.decodeSection(waitingFor(1), Http3StreamId(0), null, stream) }
            d.insert(1)
            assertEquals(listOf(QpackHeaderField("x-0", "v")), waiting.await())
            assertTrue(emitted.contains(QpackDecoderInstruction.SectionAck(Http3StreamId(0))))
        }
}
