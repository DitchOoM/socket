@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration

/** The reads of a link give way to a receiver ([ChunkedReads.handOver]): what they hold goes with them, once, and no read runs meanwhile. */
class HandOverTests {
    private object Still : Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private class Source(
        private val answers: ArrayDeque<Any>,
    ) : ChunkReads {
        var back = 0

        override fun now(): Any = answers.removeFirstOrNull() ?: NotNow

        override suspend fun next(deadline: Duration): Any = answers.removeFirstOrNull() ?: LinkFailures.peerReset

        override fun giveBack(bytes: ReadBuffer) {
            back++
        }
    }

    private val source = Source(ArrayDeque(listOf(chunk(1, 2, 3))))
    private val reads = ChunkedReads(source, clock = Still)
    private val link =
        object : ByteIn {
            override val readPolicy: Deadline get() = Deadline.UntilClosed
            override val scopedReads: ScopedReads get() = reads
        }

    private fun chunk(vararg bytes: Int): ReadBuffer =
        BufferFactory.managed().allocate(bytes.size.bytes).also { buffer ->
            bytes.forEach { buffer.writeByte(it.toByte()) }
            buffer.resetForRead()
        }

    /** What the reads answer a receiver that would take [use] of them. */
    private fun handOver(use: (ReadsGiven) -> String): String = reads.handOver({ "in a read" }, { "over: $it" }, use)

    private fun takeAll(given: ReadsGiven): String =
        when (val held = given.take()) {
            HeldOver.Nothing -> "nothing"
            is HeldOver.Bytes -> buildString { while (held.bytes.hasRemaining()) append(held.bytes.readByte()) }.also { held.giveBack() }
        }

    @Test
    fun whatAReadLeftGoesToTheReceiverOnce() =
        runTest {
            link.read { skip(1) }.fold({ }, { error("$it") })
            assertEquals("23", handOver(::takeAll))
            assertEquals(1, source.back)
            assertEquals("nothing", handOver(::takeAll))
            reads.close()
            assertEquals(1, source.back)
        }

    @Test
    fun aReceiverThatIsNotPutInLeavesItToTheNextRead() =
        runTest {
            link.read { skip(1) }.fold({ }, { error("$it") })
            assertEquals(
                "refused",
                handOver { given ->
                    given.putBack(given.take())
                    "refused"
                },
            )
            assertEquals(2, link.read { readByte().toInt() }.fold({ it }, { error("$it") }))
        }

    @Test
    fun aBlockThatRunsIsARead() =
        runTest {
            assertEquals("in a read", link.read { handOver(::takeAll) }.fold({ it }, { error("$it") }))
        }

    /** A read that begins as the receiver is put in waits for that to be over: it does not run beside it, and it does not fail. */
    @Test
    fun aReadThatBeginsMeanwhileComesAfterTheReceiver() =
        runTest {
            link.read { skip(1) }.fold({ }, { error("$it") })
            val began =
                async(start = CoroutineStart.LAZY) {
                    link.read { error("the receiver has these") }.fold<Any?>({ null }, { it })
                }
            val taken =
                handOver { given ->
                    began.start().let { }
                    runCurrent()
                    assertEquals(false, began.isCompleted)
                    takeAll(given)
                }
            assertEquals("23", taken)
            assertEquals<Any?>(LinkFailures.peerReset, began.await())
        }

    @Test
    fun aLinkWeClosedGivesNothing() =
        runTest {
            link.read { skip(1) }.fold({ }, { error("$it") })
            reads.close()
            assertIs<String>(handOver(::takeAll)).let { assertEquals("over: ${LinkFailures.weClosed}", it) }
            assertEquals(1, source.back)
        }

    @Test
    fun theLinksOwnEndIsTheReceiversToTellAfterWhatIsHeld() =
        runTest {
            val told = link.read(atLeast = 9) { error("not so many") }
            assertIs<End>(told.fold({ null }, { it }))
            assertEquals("123", handOver(::takeAll))
        }
}
