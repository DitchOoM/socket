package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.http.h3.webtransport.trySend
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The two things a decoder's driver does; [QpackDecoderDriver], or one made wrong to show a test can tell. */
internal interface DecodeSections {
    suspend fun insert(instruction: QpackEncoderInstruction)

    suspend fun decode(
        section: ReadBuffer,
        streamId: Http3StreamId,
        stream: BlockedSection,
    ): List<QpackHeaderField>
}

/**
 * [QpackDecoderDriver]'s races, each forced: sections wait for the encoder stream while it brings inserts and their streams
 * end. Each is also run on a driver without the rule it is about, and fails.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QpackDecoderDriverTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val insert = QpackEncoderInstruction.InsertWithLiteralName("x-a", "1")
    private val fields = listOf(QpackHeaderField("x-a", "1"))

    /** A section whose one field is the first insertion (Required Insert Count 1). */
    private fun waiting(): ReadBuffer {
        val section = FixtureBuffers.allocate(16.bytes)
        HandwrittenQpack.prefix(section, requiredInsertCount = 1, base = 1)
        HandwrittenQpack.integer(section, 0, prefixBits = 6, flags = 0x80)
        section.resetForRead()
        return section
    }

    private class Stream(
        private val buffers: BufferFactory,
        private val onDetach: () -> Unit = {},
    ) : BlockedSection {
        val abandoned = CompletableDeferred<Throwable>()

        /** What the driver gave the stream to keep for the next read. */
        val held = mutableListOf<ReadBuffer>()

        override fun detach(section: ReadBuffer): ReadBuffer {
            val copy = buffers.allocate(section.remaining().bytes)
            copy.write(section)
            copy.resetForRead()
            onDetach()
            return copy
        }

        override suspend fun awaitOver(): SectionOver = SectionOver.Abandoned(abandoned.await())

        override fun hold(section: ReadBuffer) {
            held += section
        }
    }

    private suspend fun right(): DecodeSections {
        val driver = QpackDecoderDriver(QpackDecoder(4096), RecordingQpackDecoderStream()) { awaitCancellation() }
        driver.applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096))
        return object : DecodeSections {
            override suspend fun insert(instruction: QpackEncoderInstruction) = driver.applyEncoderInstruction(instruction)

            override suspend fun decode(
                section: ReadBuffer,
                streamId: Http3StreamId,
                stream: BlockedSection,
            ) = driver.decodeSection(section, streamId, null, stream)
        }
    }

    /** A driver that waits for insertions with [await], frees a detached copy only when [freeing], and is otherwise right. */
    private fun broken(
        freeing: Boolean = true,
        inserted: (InsertCount) -> Unit,
        await: suspend (InsertCount, BlockedSection) -> Unit,
    ): DecodeSections {
        val decoder = QpackDecoder(4096)
        decoder.receive(QpackEncoderInstruction.SetCapacity(4096))
        return object : DecodeSections {
            override suspend fun insert(instruction: QpackEncoderInstruction) {
                decoder.receive(instruction)
                inserted(decoder.insertCount)
            }

            override suspend fun decode(
                section: ReadBuffer,
                streamId: Http3StreamId,
                stream: BlockedSection,
            ): List<QpackHeaderField> {
                val blocked =
                    when (val read = decoder.read(section, null)) {
                        is QpackSectionRead.Blocked -> read
                        is QpackSectionRead.Fields -> return read.fields
                        is QpackSectionRead.TooLarge -> throw Http3StreamException(read.violation)
                    }
                val copy = stream.detach(section)
                try {
                    await(blocked.requiredInsertCount, stream)
                    return (decoder.resume(blocked, copy, null) as QpackSectionRead.Fields).fields
                } finally {
                    decoder.unblocked()
                    if (freeing) copy.freeIfNeeded()
                }
            }
        }
    }

    private suspend fun TestScope.fails(scenario: suspend TestScope.() -> Unit) {
        assertFailsWith<AssertionError>("the driver without the rule must fail") { scenario() }
    }

    // --- an insert that lands before the wait begins --------------------------------------------------------------------

    private suspend fun TestScope.insertBeforeTheWait(driver: DecodeSections) {
        // Between the decoder's answer, blocked, and the wait for what it needs.
        val stream = Stream(FixtureBuffers) { launch(start = CoroutineStart.UNDISPATCHED) { driver.insert(insert) } }
        val decoding = async(start = CoroutineStart.UNDISPATCHED) { driver.decode(waiting(), Http3StreamId(0), stream) }
        runCurrent()
        val woke = decoding.isCompleted
        if (woke) assertEquals(fields, decoding.await()) else decoding.cancelAndJoin()
        assertTrue(woke, "the insert was in before the wait began, and the wait missed it")
    }

    @Test
    fun anInsertBeforeTheWaitBeginsIsNotMissed() = recordedTest { insertBeforeTheWait(right()) }

    @Test
    fun aDriverThatWaitsForTheNextInsertFails() =
        recordedTest {
            val count = MutableStateFlow(InsertCount.ZERO)
            fails { insertBeforeTheWait(broken(inserted = { count.value = it }) { required, _ -> count.drop(1).first { it >= required } }) }
        }

    // --- every section an insert unblocks ---------------------------------------------------------------------------------

    private suspend fun TestScope.oneInsertWakesAll(driver: DecodeSections) {
        val decoding =
            List(3) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    driver.decode(waiting(), Http3StreamId(4L * it), Stream(FixtureBuffers))
                }
            }
        runCurrent()
        driver.insert(insert)
        runCurrent()
        val woke = decoding.count { it.isCompleted }
        decoding.forEach { it.cancelAndJoin() }
        assertEquals(3, woke, "sections one insert unblocked")
    }

    @Test
    fun oneInsertWakesEverySectionItUnblocks() = recordedTest { oneInsertWakesAll(right()) }

    @Test
    fun aDriverThatWakesOneSectionFails() =
        recordedTest {
            val wake = Channel<InsertCount>(Channel.UNLIMITED)
            fails { oneInsertWakesAll(broken(inserted = { wake.trySend(it) }) { _, _ -> wake.receive() }) }
        }

    // --- a section whose wait ends without its inserts holds nothing --------------------------------------------------------

    private suspend fun TestScope.abandonedHoldsNothing(
        driver: DecodeSections,
        buffers: TrackingBuffers = TrackingBuffers(),
    ) {
        val stream = Stream(buffers)
        val reset = Http3StreamException(Http3Violation.StreamResetByPeer(0x10c))
        val decoding =
            async(start = CoroutineStart.UNDISPATCHED) { runCatching { driver.decode(waiting(), Http3StreamId(0), stream) } }
        runCurrent()
        assertEquals(1, buffers.live.size, "the copy it waits with")
        stream.abandoned.complete(reset)
        runCurrent()
        assertTrue(decoding.isCompleted, "the stream was reset, and the section waits on")
        assertSame(reset, decoding.await().exceptionOrNull())
        assertEquals(0, buffers.live.size, buffers.describeLive())
    }

    /** A cancelled read gives the stream its copy to keep for the next read: the stream frees it, nobody else does. */
    private suspend fun TestScope.cancelledHandsTheCopyOn(driver: DecodeSections) {
        val buffers = TrackingBuffers()
        val stream = Stream(buffers)
        val decoding = launch(start = CoroutineStart.UNDISPATCHED) { driver.decode(waiting(), Http3StreamId(0), stream) }
        runCurrent()
        assertEquals(1, buffers.live.size, "the copy it waits with")
        decoding.cancelAndJoin()
        assertEquals(1, stream.held.size, "the stream holds the section")
        assertEquals(1, buffers.live.size, "the copy is the stream's now")
        stream.held.single().freeIfNeeded()
        assertEquals(0, buffers.live.size, buffers.describeLive())
    }

    @Test
    fun aSectionWhoseStreamIsResetGivesItsCopyBack() = recordedTest { abandonedHoldsNothing(right()) }

    @Test
    fun aSectionWhoseRequestIsCancelledGivesItsCopyToItsStream() = recordedTest { cancelledHandsTheCopyOn(right()) }

    @Test
    fun aDriverThatKeepsTheCopyFails() =
        recordedTest {
            fails {
                abandonedHoldsNothing(
                    broken(freeing = false, inserted = {}) { _, stream -> throw (stream.awaitOver() as SectionOver.Abandoned).why },
                )
            }
            fails { cancelledHandsTheCopyOn(broken(freeing = false, inserted = {}) { _, _ -> awaitCancellation() }) }
        }
}
