@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LentWrites
import com.ditchoom.io.LetGo
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.writeAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A link under test, and what its peer has seen. */
interface ByteLinkRig {
    val link: ByteLink

    /** Everything the link has written, as the peer has it, as UTF-8 text. */
    suspend fun peerReceived(): String

    /** From now on the peer reads, if it did not from the start ([ByteLinkContract.lateRig]). */
    fun peerReads() = Unit
}

/**
 * What every [ByteLink] does, whatever it is a link to: a socket, a stream of a QUIC connection, a file, memory. Each
 * engine subclasses it once, saying how to make a link whose peer has sent some chunks and then finished ([rig]), and
 * inherits one test per rule. The rules are the ones `drive` stands on:
 *
 * - every read tells its [LinkReads] exactly once: how many bytes it wrote (at least one, at most its room), that the peer
 *   finished, or how the link ended;
 * - bytes come in the order the peer sent them, none lost or repeated, however small the room each read is given;
 * - after the peer finished, every later read says so again;
 * - a write puts every byte of every segment out, in order, and tells its [LinkWrites] exactly once;
 * - memory a write under way let go of ([ByteLink.letGo]) is read no more, however late the peer reads, and the write goes out whole;
 * - our direction ending ([ByteLink.finish]) leaves reads working;
 * - [ByteLink.stop] never suspends, and [ByteLink.close] after use is the last call and is harmless.
 *
 * The checks run under JUnit 4 and JUnit 5 alike (as `sans-io-testkit`'s `ContractSuite`): each test carries both
 * frameworks' annotation, and the kit brings neither.
 */
abstract class ByteLinkContract {
    /** A link whose peer sent [inbound], each text one chunk, and then finished; fresh for every test. */
    protected abstract suspend fun rig(inbound: List<String>): ByteLinkRig

    /**
     * The test is over: returns only once what the rigs of this test left open (listeners, peers) has CLOSED. Awaited at the end of
     * every test, however it ends; a suite whose rigs end themselves keeps this one.
     */
    protected open suspend fun disposed() {}

    /**
     * A link whose peer has sent nothing and reads nothing before [ByteLinkRig.peerReads], where the link's peer can be late: writes then
     * wait. One that never waits is any link of [rig].
     */
    protected open suspend fun lateRig(): ByteLinkRig = rig(emptyList())

    /** Where the link's writes and its peer run: off the test's virtual clock for a peer that is a real one. */
    protected open suspend fun elsewhere(): CoroutineContext = Dispatchers.Default

    /** What this link says to who wants the memory of a waiting write back: one that lets go at once overrides this to insist on it. */
    protected open fun mayAnswer(said: LetGo): Boolean = true

    /** One test: recorded in [TestStartMarker], and ended by awaiting [disposed]. */
    protected fun runLinkTest(body: suspend TestScope.() -> Unit): TestResult {
        // Made before the coroutine starts: inside it, the frames name the machinery and not the test that called.
        TestStartMarker.record(Throwable())
        return runTest {
            try {
                body()
            } finally {
                awaitTeardown { disposed() }
            }
        }
    }

    @Test
    @JupiterTest
    fun readsDeliverEveryByteInOrderWhateverTheRoom() =
        runLinkTest {
            for (room in listOf(1, 3, 64)) {
                val rig = rig(listOf("hello ", "wor", "ld"))
                val got = StringBuilder()
                val reads = Reads()
                while (true) {
                    reads.reset()
                    val into = BufferFactory.Default.allocate(room.bytes)
                    rig.link.read(into, reads)
                    reads.assertExactlyOneReport()
                    reads.ended?.let { error("the link ended with $it before the peer's finish") }
                    if (reads.finished) break
                    assertTrue(reads.count in 1..room, "a read wrote ${reads.count} bytes into room for $room")
                    assertEquals(reads.count, into.position(), "the buffer's position moved past exactly the bytes written")
                    into.resetForRead()
                    got.append(into.readText(reads.count))
                }
                assertEquals("hello world", got.toString(), "room $room")
                rig.link.close()
            }
        }

    @Test
    @JupiterTest
    fun memoryThatWasLetGoOfIsNotReadAgain() =
        runLinkTest {
            val rig = lateRig()
            val writes = LentWrites(rig.link)
            val buffers = List(MOST_LENT / LENT) { BufferFactory.Default.allocate(LENT.bytes) }
            for (b in buffers) b.filledWith(LENT_BYTE)
            withContext(elsewhere()) {
                // Not dispatched: the write is under way when this line is over, and only what it lent can be let go of. A write that a slow machine
                // began later would send what the owner had put there by then, and rightly.
                val writing = launch(start = CoroutineStart.UNDISPATCHED) { writes.writeAll(buffers, Ignored()) }
                // A write to a peer that reads nothing waits for ever: any bound shows it, and one that came too soon proves the same.
                withTimeoutOrNull(PATIENCE) { writing.join() }
                for (b in buffers) {
                    val said = writes.letGo(b)
                    assertTrue(mayAnswer(said), "a waiting write said $said")
                    if (said == LetGo.Now) b.filledWith(OWNERS_BYTE)
                }
                rig.peerReads()
                writing.join()
            }
            val received = rig.peerReceived()
            assertEquals(0, received.count { it == OWNERS_BYTE.toInt().toChar() }, "bytes put into the memory after it was let go of")
            assertEquals(MOST_LENT, received.length, "the write went out whole")
            rig.link.close()
            for (b in buffers) b.freeIfNeeded()
        }

    private fun PlatformBuffer.filledWith(byte: Byte) {
        for (i in 0 until LENT) set(i, byte)
    }

    private class Ignored : LinkWrites {
        override fun written() = Unit

        override fun ended(end: End) = Unit
    }

    @Test
    @JupiterTest
    fun afterTheEndEveryReadSaysSoAgain() =
        runLinkTest {
            val rig = rig(listOf("x"))
            val reads = Reads()
            do {
                reads.reset()
                rig.link.read(BufferFactory.Default.allocate(8.bytes), reads)
                reads.assertExactlyOneReport()
            } while (!reads.finished)
            repeat(3) {
                reads.reset()
                rig.link.read(BufferFactory.Default.allocate(8.bytes), reads)
                reads.assertExactlyOneReport()
                assertTrue(reads.finished, "read ${it + 1} after the finish said ${reads.say()}")
            }
            rig.link.close()
        }

    @Test
    @JupiterTest
    fun aLinkOfNoBytesIsFinishedAtOnce() =
        runLinkTest {
            val rig = rig(emptyList())
            val reads = Reads()
            rig.link.read(BufferFactory.Default.allocate(8.bytes), reads)
            reads.assertExactlyOneReport()
            assertTrue(reads.finished, "an empty peer that finished: ${reads.say()}")
            rig.link.close()
        }

    @Test
    @JupiterTest
    fun aWritePutsEverySegmentOutInOrderAndReportsOnce() =
        runLinkTest {
            val rig = rig(emptyList())
            val writes = Writes()
            rig.link.writeAll(listOf(text("one "), text("two "), text("three")), writes)
            writes.assertExactlyOneReport()
            assertTrue(writes.written, "the write reported ${writes.say()}")
            rig.link.writeAll(listOf(text(" four")), writes.fresh())
            assertEquals("one two three four", rig.peerReceived())
            rig.link.close()
        }

    @Test
    @JupiterTest
    fun aWriteTakesTheSegmentsWhole() =
        runLinkTest {
            val rig = rig(emptyList())
            val first = text("abcdef")
            rig.link.writeAll(listOf(first), Writes())
            assertFalse(first.hasRemaining(), "every byte of the segment was taken, so its position is at its limit")
            rig.link.close()
        }

    @Test
    @JupiterTest
    fun finishingOurDirectionReportsOnceAndLeavesReadsWorking() =
        runLinkTest {
            val rig = rig(listOf("still ", "there"))
            val writes = Writes()
            rig.link.writeAll(listOf(text("bye")), writes)
            rig.link.finish(writes.fresh())
            writes.assertExactlyOneReport()
            assertTrue(writes.written, "finish reported ${writes.say()}")
            val got = StringBuilder()
            val reads = Reads()
            while (true) {
                reads.reset()
                val into = BufferFactory.Default.allocate(16.bytes)
                rig.link.read(into, reads)
                reads.assertExactlyOneReport()
                if (reads.finished) break
                assertEquals(null, reads.ended, "the read after our finish ended: ${reads.say()}")
                into.resetForRead()
                got.append(into.readText(reads.count))
            }
            assertEquals("still there", got.toString())
            assertEquals("bye", rig.peerReceived())
            rig.link.close()
        }

    @Test
    @JupiterTest
    fun stopNeverSuspendsAndLeavesTheLinkUsable() =
        runLinkTest {
            val rig = rig(listOf("data"))
            rig.link.stop(EndCode.None)
            val writes = Writes()
            rig.link.writeAll(listOf(text("after stop")), writes)
            writes.assertExactlyOneReport()
            assertTrue(writes.written, "a write after stop reported ${writes.say()}")
            rig.link.close()
        }

    @Test
    @JupiterTest
    fun closingAUsedLinkIsHarmless() =
        runLinkTest {
            val rig = rig(listOf("a", "b"))
            val reads = Reads()
            rig.link.read(BufferFactory.Default.allocate(1.bytes), reads)
            reads.assertExactlyOneReport()
            rig.link.close()
            assertNotNull(rig.link.info, "a closed link still says what it is")
        }

    /** A link the contract checks for [LinkReads] reports, kept for the assertions above. */
    internal class Reads : LinkReads {
        var calls = 0
        var count = 0
        var finished = false
        var ended: End? = null

        fun reset() {
            calls = 0
            count = 0
            finished = false
            ended = null
        }

        override fun bytes(count: Int) {
            calls++
            this.count = count
        }

        override fun finished() {
            calls++
            finished = true
        }

        override fun ended(end: End) {
            calls++
            ended = end
        }

        fun assertExactlyOneReport() = assertEquals(1, calls, "a read tells its LinkReads exactly once")

        fun say(): String = if (finished) "finished" else ended?.toString() ?: "$count bytes"
    }

    internal class Writes : LinkWrites {
        var calls = 0
        var written = false
        var ended: End? = null

        fun fresh(): Writes =
            apply {
                calls = 0
                written = false
                ended = null
            }

        override fun written() {
            calls++
            written = true
        }

        override fun ended(end: End) {
            calls++
            ended = end
        }

        fun assertExactlyOneReport() = assertEquals(1, calls, "a write tells its LinkWrites exactly once")

        fun say(): String = if (written) "written" else ended?.toString() ?: "nothing"
    }

    protected fun text(value: String): ReadBuffer = value.toReadBuffer()

    private companion object {
        const val LENT_BYTE = 'a'.code.toByte()
        const val OWNERS_BYTE = 'Z'.code.toByte()

        /** A portion has several of these. */
        const val LENT = 16 * 1024

        /** More than a loopback connection holds of what nobody reads. */
        const val MOST_LENT = 8 * 1024 * 1024
        val PATIENCE = 200.milliseconds
    }
}

/** A [ByteLinkRig] whose peer can be scripted while the link runs: what a link that waits for its peer is tested with. */
interface PeerDrivenRig : ByteLinkRig {
    fun peerSends(text: String)

    fun peerFinishes()

    fun peerResets()
}

/**
 * [ByteLinkContract], and the rules of a link whose peer is another party that can be silent: a read waits for it, and
 * closing the link ends the wait. A file is never silent, so a file link subclasses [ByteLinkContract] alone.
 */
abstract class PeerDrivenByteLinkContract : ByteLinkContract() {
    /** A link whose peer has sent nothing yet and is neither finished nor reset. */
    protected abstract suspend fun silentRig(): PeerDrivenRig

    @Test
    @JupiterTest
    fun aReadWaitsForThePeerAndTakesWhatArrives() =
        runLinkTest {
            val rig = silentRig()
            val reads = Reads()
            val into = BufferFactory.Default.allocate(16.bytes)
            val pending = launchRead(rig.link, into, reads)
            yield()
            assertEquals(0, reads.calls, "a read waits while the peer is silent")
            rig.peerSends("late")
            pending.join()
            reads.assertExactlyOneReport()
            assertEquals(4, reads.count)
            rig.link.close()
        }

    @Test
    @JupiterTest
    fun closingTheLinkEndsAWaitingRead() =
        runLinkTest {
            val rig = silentRig()
            val reads = Reads()
            val pending = launchRead(rig.link, BufferFactory.Default.allocate(16.bytes), reads)
            yield()
            assertEquals(0, reads.calls)
            rig.link.close()
            pending.join()
            reads.assertExactlyOneReport()
            assertTrue(reads.ended != null, "a closed link ends a waiting read: ${reads.say()}")
        }

    @Test
    @JupiterTest
    fun aPeerThatResetsEndsReads() =
        runLinkTest {
            val rig = silentRig()
            rig.peerResets()
            val reads = Reads()
            rig.link.read(BufferFactory.Default.allocate(16.bytes), reads)
            reads.assertExactlyOneReport()
            assertTrue(reads.ended != null, "a reset peer ends the read: ${reads.say()}")
            rig.link.close()
        }

    @Test
    @JupiterTest
    fun aPeerThatFinishesAfterSendingEndsReadsOnlyAfterTheBytes() =
        runLinkTest {
            val rig = silentRig()
            rig.peerSends("tail")
            rig.peerFinishes()
            val reads = Reads()
            rig.link.read(BufferFactory.Default.allocate(16.bytes), reads)
            assertEquals(4, reads.count, "the bytes come before the finish: ${reads.say()}")
            reads.reset()
            rig.link.read(BufferFactory.Default.allocate(16.bytes), reads)
            assertTrue(reads.finished, "then the finish: ${reads.say()}")
            rig.link.close()
        }

    private fun kotlinx.coroutines.CoroutineScope.launchRead(
        link: ByteLink,
        into: WriteBuffer,
        reads: Reads,
    ) = launch { link.read(into, reads) }
}
