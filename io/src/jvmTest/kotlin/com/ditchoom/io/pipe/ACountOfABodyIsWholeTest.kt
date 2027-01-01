@file:OptIn(InternalIoApi::class, InternalBufferApi::class, InternalCoroutinesApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A body read as an HTTP client's block reads it, its lane on another thread, in the one order that lost a piece: the reader waits, a piece
 * wakes it before its first thread left the wait, it counts that piece and waits again, and the next piece is there but told to nobody yet
 * when the first thread looks. The body ended cleanly, and the count was the first piece short.
 */
class ACountOfABodyIsWholeTest {
    /** Asked for its job once a wait is published, the first time: [between] runs there. */
    private class Between(
        private val job: Job,
        private val between: () -> Unit,
    ) : AbstractCoroutineContextElement(Between) {
        companion object : CoroutineContext.Key<Between>

        private var asked = 0

        override fun <E : CoroutineContext.Element> get(key: CoroutineContext.Key<E>): E? {
            if (key !== Job) return super.get(key)
            if (++asked == 2) between()
            @Suppress("UNCHECKED_CAST")
            return job as E
        }
    }

    /** No read here has a bound, so none asks the time. */
    private object Standing : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = error("nothing here waits for a time")
    }

    private class Body(
        inbox: PieceInbox,
    ) : ReceiveStream {
        override val readPolicy: Deadline = Deadline.UntilClosed
        override val scopedReads: ScopedReads =
            ChunkedReads(PieceSource(inbox), memory = BufferFactory.managed(), clock = Standing)
    }

    private fun piece(size: Int): ByteSegments {
        val bytes = BufferFactory.managed().allocate(size.bytes)
        repeat(size) { bytes.writeByte(1) }
        bytes.resetForRead()
        return byteSegmentsOfChunk(bytes)
    }

    private fun CountDownLatch.pass() = assertTrue(await(30, TimeUnit.SECONDS), "the order did not come about")

    @Test
    fun aPieceCountedBeforeTheNextWaitStaysCounted() {
        val inbox = PieceInbox(VirtualClock(), LookWait())
        val waits = CountDownLatch(1)
        val looksOn = CountDownLatch(1)
        val firstThreadLeft = CountDownLatch(1)
        var counted = 0L
        var how: Result<End> = Result.failure(IllegalStateException("the reader is not over"))
        val body = Body(inbox)
        val reader: suspend () -> End = {
            var count = 0L
            var end: End? = null
            while (end == null) {
                count += body.read { remaining.also { skip() } }.getOrElse { 0.also { _ -> end = it as End } }
            }
            counted = count
            end
        }
        val first =
            thread(name = "reader") {
                reader.startCoroutine(
                    object : Continuation<End> {
                        override val context: CoroutineContext =
                            Between(Job()) {
                                waits.countDown()
                                looksOn.pass()
                            }

                        override fun resumeWith(result: Result<End>) {
                            how = result
                        }
                    },
                )
                firstThreadLeft.countDown()
            }
        waits.pass()
        // It wakes the reader, which counts the piece here and waits again.
        inbox.deliver(piece(FIRST))
        // Stands between a piece's place in the queue and the word of it to the reader.
        val between =
            object : CoroutineDispatcher() {
                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    looksOn.countDown()
                    firstThreadLeft.pass()
                    block.run()
                }
            }
        inbox.arrived.take().let { }
        CoroutineScope(between).launch(start = CoroutineStart.UNDISPATCHED) { inbox.arrived.await() }
        inbox.deliver(piece(SECOND))
        inbox.ended(End.PeerFinished)
        first.join()
        assertEquals(End.PeerFinished, how.getOrThrow())
        assertEquals((FIRST + SECOND).toLong(), counted)
    }

    private companion object {
        const val FIRST = 3_055
        const val SECOND = 16_384
    }
}
