package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Encodes a section on a stream; [QpackEncoderDriver], or one made wrong to show a test can tell. */
internal typealias EncodeSection = suspend (List<QpackHeaderField>, Http3StreamId, BufferPool) -> ReadBuffer

/**
 * [QpackEncoderDriver]'s races, each forced: many requests encode at once on one encoder stream, whose sends wait for room
 * and are cancelled with the request that made them. Each is also run on a driver without the rule it is about, and fails.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QpackEncoderDriverTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = FixtureBuffers)
    private val a = listOf(QpackHeaderField("x-a", "1"))
    private val b = listOf(QpackHeaderField("x-b", "2"))

    /** The encoder stream: a send waits for room while [room] is not complete, and one cancelled meanwhile sends nothing. */
    private class EncoderStream {
        val sent = mutableListOf<QpackEncoderInstruction>()
        var room = CompletableDeferred<Unit>()
        var sending = 0

        suspend fun send(instruction: QpackEncoderInstruction) {
            sending++
            room.await()
            sent += instruction
        }

        fun readBy(peer: QpackDecoder) = sent.forEach(peer::receive)
    }

    private fun raised(stream: EncoderStream): QpackEncoder {
        val encoder = QpackEncoder(4096.bytes, 100)
        encoder.setCapacity(4096.bytes)
        encoder.sendInstructions { stream.sent += it }
        return encoder
    }

    /** A connection's start: the capacity raised, with room on the stream, which then has none. */
    private suspend fun started(stream: EncoderStream): QpackEncoderDriver {
        stream.room.complete(Unit)
        val driver = QpackEncoderDriver(4096.bytes, 100, stream::send)
        driver.setCapacity(4096.bytes)
        stream.room = CompletableDeferred()
        stream.sending = 0
        return driver
    }

    private suspend fun right(stream: EncoderStream): EncodeSection {
        val driver = started(stream)
        return { fields, id, pool -> driver.encodeSection(fields, id, pool) }
    }

    private suspend fun broken(
        stream: EncoderStream,
        scenario: suspend TestScope.(EncoderStream, EncodeSection) -> Unit,
        scope: TestScope,
        driver: (QpackEncoder) -> EncodeSection,
    ) {
        assertFailsWith<AssertionError>("the driver without the rule must fail") { scope.scenario(stream, driver(raised(stream))) }
    }

    // --- a section is the caller's only once its instructions are sent ----------------------------------------------

    private val sectionAfterItsInstructions: suspend TestScope.(EncoderStream, EncodeSection) -> Unit = { stream, encode ->
        val section = async(start = CoroutineStart.UNDISPATCHED) { encode(a, Http3StreamId(0), pool) }
        runCurrent()
        val early = section.isCompleted
        stream.room.complete(Unit)
        section.await()
        assertFalse(early, "the section was given while the insert it references waited for room")
    }

    @Test
    fun aSectionIsGivenOnlyOnceItsInstructionsAreSent() =
        recordedTest {
            val stream = EncoderStream()
            sectionAfterItsInstructions(stream, right(stream))
        }

    @Test
    fun aDriverThatSendsInTheBackgroundFails() =
        recordedTest {
            val stream = EncoderStream()
            val background: CoroutineScope = this
            broken(stream, sectionAfterItsInstructions, this) { encoder ->
                { fields, id, pool ->
                    val section = encoder.encodeSection(fields, id, pool)
                    background.launch { encoder.sendInstructions { stream.send(it) } }
                    section.payload
                }
            }
        }

    // --- instructions leave in the order they changed the table ------------------------------------------------------

    private val instructionsInTableOrder: suspend TestScope.(EncoderStream, EncodeSection) -> Unit = { stream, encode ->
        val first = async(start = CoroutineStart.UNDISPATCHED) { encode(a, Http3StreamId(0), pool) }
        runCurrent()
        assertEquals(1, stream.sending, "the first section's insert is waiting for room")
        val blockedRoom = stream.room
        stream.room = CompletableDeferred(Unit) // room for whoever asks from here on
        val second = async(start = CoroutineStart.UNDISPATCHED) { encode(b, Http3StreamId(4), pool) }
        runCurrent()
        blockedRoom.complete(Unit)
        val sections = listOf(first.await(), second.await())
        val peer = QpackDecoder(4096)
        stream.readBy(peer)
        assertEquals(listOf(a, b), sections.map { (peer.read(it, null) as QpackSectionRead.Fields).fields })
    }

    @Test
    fun instructionsLeaveInTheOrderTheyChangedTheTable() =
        recordedTest {
            val stream = EncoderStream()
            instructionsInTableOrder(stream, right(stream))
        }

    @Test
    fun aDriverThatLetsTheLockGoBeforeItSendsFails() =
        recordedTest {
            val stream = EncoderStream()
            val mutex = Mutex()
            broken(stream, instructionsInTableOrder, this) { encoder ->
                { fields, id, pool ->
                    val instructions = mutableListOf<QpackEncoderInstruction>()
                    val section =
                        mutex.withLock {
                            encoder.encodeSection(fields, id, pool).also { encoder.sendInstructions { instructions += it } }
                        }
                    instructions.forEach { stream.send(it) }
                    section.payload
                }
            }
        }

    // --- an instruction not sent is the next one sent -----------------------------------------------------------------

    private val cancelledInstructionIsStillSent: suspend TestScope.(EncoderStream, EncodeSection) -> Unit = { stream, encode ->
        val cancelled: Job = launch(start = CoroutineStart.UNDISPATCHED) { encode(a, Http3StreamId(0), pool) }
        runCurrent()
        assertEquals(1, stream.sending, "its insert is waiting for room")
        cancelled.cancelAndJoin()
        stream.room.complete(Unit)
        val sections = listOf(encode(a, Http3StreamId(4), pool), encode(b, Http3StreamId(8), pool))
        val peer = QpackDecoder(4096)
        stream.readBy(peer)
        val read = sections.map { peer.read(it, null) }
        assertTrue(read.all { it is QpackSectionRead.Fields }, "a section waits for an insert that will never be sent")
        assertEquals(listOf(a, b), read.map { (it as QpackSectionRead.Fields).fields })
    }

    @Test
    fun aRequestCancelledWhileItsInsertWaitsLeavesTheInsertToTheNext() =
        recordedTest {
            val stream = EncoderStream()
            cancelledInstructionIsStillSent(stream, right(stream))
        }

    @Test
    fun aDriverThatDropsAnUnsentInstructionFails() =
        recordedTest {
            val stream = EncoderStream()
            val mutex = Mutex()
            broken(stream, cancelledInstructionIsStillSent, this) { encoder ->
                { fields, id, pool ->
                    mutex.withLock {
                        val section = encoder.encodeSection(fields, id, pool)
                        val instructions = mutableListOf<QpackEncoderInstruction>()
                        encoder.sendInstructions { instructions += it }
                        instructions.forEach { stream.send(it) }
                        section.payload
                    }
                }
            }
        }

    // --- a section that is never sent holds nothing --------------------------------------------------------------------

    @Test
    fun aSectionWhoseInstructionsWereNotSentHoldsNoEntryAndNoMemory() =
        recordedTest {
            val stream = EncoderStream()
            val driver = started(stream)
            val buffers = TrackingBuffers()
            val tracked = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = buffers, maxPoolSize = 0)
            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { driver.encodeSection(a, Http3StreamId(0), tracked) }
            runCurrent()
            assertEquals(1, driver.outstandingStreams())
            cancelled.cancelAndJoin()
            assertEquals(0, driver.outstandingStreams(), "the peer will never acknowledge it")
            assertTrue(buffers.allocations > 0)
            assertEquals(0, buffers.live.size, buffers.describeLive())

            stream.room.complete(Unit)
            driver.encodeSection(a, Http3StreamId(4), tracked).freeIfNeeded()
            assertEquals(1, driver.outstandingStreams())
        }
}
