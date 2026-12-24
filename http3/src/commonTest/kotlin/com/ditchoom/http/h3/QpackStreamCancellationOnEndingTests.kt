package com.ditchoom.http.h3

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.ScopedRead
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * RFC 9204 §2.2.2.2 and §4.4.2: a decoder with a dynamic table sends Stream Cancellation, once, when a stream's reading ends
 * before the stream's end, whoever ended it and however: the caller gave up, the response was closed unread, either side reset
 * it, a GOAWAY cut it, its header section was too large. It sends nothing for a stream that ended, or from a decoder with no table.
 */
class QpackStreamCancellationOnEndingTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val told = mutableListOf<QpackDecoderInstruction>()
    private val streamId = Http3StreamId(4L)
    private val cancelled = listOf<QpackDecoderInstruction>(QpackDecoderInstruction.StreamCancellation(streamId))

    private fun driver(
        capacity: Long = 4096,
        fieldSectionLimit: Long = 64 * 1024,
    ) = QpackDecoderDriver(QpackDecoder(capacity, fieldSectionLimit), RecordingQpackDecoderStream { told += it })

    private fun watched(driver: QpackDecoderDriver = driver()): H3Stream =
        H3Stream.both(
            FakeStream(streamId.id, StalledStream(prefix = listOf(1, 2))),
            FixtureBuffers,
            TransportConfig.Default.leaked(),
            abandoned = driver.abandonments,
        )

    private class Ending(
        val name: String,
        val end: suspend (H3Stream) -> Unit,
    )

    private val endings =
        listOf(
            Ending("caller cancelled") { it.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled) },
            Ending("response closed unread") { it.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.LeftUnread) },
            Ending("reset by this side") { it.reset(Http3ErrorCode.REQUEST_CANCELLED) },
            Ending("closed unread") { it.close() },
            Ending("reset by the peer") { it.readMet(ScopedRead.End.PeerReset(QuicAppErrorCode(0x10c))) },
        )

    @Test
    fun everyWayAReadingEndsEarlySendsOneStreamCancellation() =
        recordedTest {
            for (ending in endings) {
                told.clear()
                val stream = watched()
                ending.end(stream)
                // Every other way of ending the same stream afterwards adds nothing: once per stream.
                for (again in endings) again.end(stream)
                assertEquals(cancelled, told, ending.name)
            }
        }

    @Test
    fun aGoAwayCutOfTheRequestsInFlightSendsOneStreamCancellationEach() =
        recordedTest {
            val flights = RequestsInFlight()
            val stream = watched()
            stream.joinFlight(flights)
            flights.cutAll(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
            assertEquals(cancelled, told)
        }

    @Test
    fun aHeaderSectionTooLargeSendsOneStreamCancellationAndItsResetNoSecond() =
        recordedTest {
            val d = driver(fieldSectionLimit = 100)
            d.applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096))
            d.applyEncoderInstruction(QpackEncoderInstruction.InsertWithLiteralName("x-big", "v".repeat(100)))
            told.clear()
            val stream = watched(d)
            val section: PlatformBuffer = FixtureBuffers.allocate(64.bytes)
            HandwrittenQpack.prefix(section, 1, 1)
            HandwrittenQpack.integer(section, 0, prefixBits = 6, flags = 0x80)
            section.resetForRead()
            val reader = Http3StreamReader(stream, StreamFrames.Message)
            assertFailsWith<Http3StreamException> { d.decodeSection(section, streamId, null, stream = reader) }
            stream.reset(Http3ErrorCode.MESSAGE_ERROR)
            assertEquals(cancelled, told)
        }

    @Test
    fun aStreamThatEndedIsNotCancelled() =
        recordedTest {
            val stream = watched()
            stream.readMet(ScopedRead.End.PeerFinished)
            for (ending in endings) ending.end(stream)
            assertEquals(emptyList(), told)
        }

    @Test
    fun aDecoderWithNoDynamicTableCancelsNothing() =
        recordedTest {
            val stream = watched(driver(capacity = 0))
            for (ending in endings) ending.end(stream)
            assertEquals(emptyList(), told)
        }
}
