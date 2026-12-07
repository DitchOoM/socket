package com.ditchoom.socket

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * [SealingLane]'s races, each forced: a writer's seal is held at a gate, or the holder's look at an empty queue is held,
 * while the test puts the other party exactly where the race needs it. No timing decides an outcome; the one timeout is
 * a guard that turns a stranded writer into a failure instead of a hung build.
 */
class SealingLaneInterleavingTest {
    /** Records each writer's label as its seal finishes; a label's seal can wait at a gate. */
    private class GatedSealer : RecordSealer {
        val sealed: MutableList<Char> = Collections.synchronizedList(ArrayList())
        private val gates = HashMap<Char, CompletableDeferred<Unit>>()
        private val entered = HashMap<Char, CompletableDeferred<Unit>>()

        fun hold(label: Char) {
            gates[label] = CompletableDeferred()
            entered[label] = CompletableDeferred()
        }

        suspend fun entered(label: Char) = entered.getValue(label).await()

        fun release(label: Char) = gates.getValue(label).complete(Unit)

        fun releaseAll() = gates.values.forEach { it.complete(Unit) }

        override suspend fun seal(
            sealing: Sealing,
            plainText: BaseJvmBuffer,
            timeout: Duration,
        ): Int {
            val label =
                plainText.byteBuffer
                    .get(plainText.byteBuffer.position())
                    .toInt()
                    .toChar()
            entered[label]?.complete(Unit)
            gates[label]?.await()
            sealed += label
            plainText.byteBuffer.position(plainText.byteBuffer.limit())
            return 1
        }
    }

    /** Runs [test]; whatever it leaves parked (a gate never opened, a writer stranded) is freed, so a red test fails, not hangs. */
    private fun forced(
        sealer: GatedSealer,
        test: suspend kotlinx.coroutines.CoroutineScope.() -> Unit,
    ) = runBlocking {
        try {
            test()
        } finally {
            sealer.releaseAll()
            coroutineContext.cancelChildren()
        }
    }

    private fun plain(label: Char): BaseJvmBuffer {
        val buffer = BufferFactory.managed().allocate(1)
        buffer.writeByte(label.code.toByte())
        buffer.resetForRead()
        return buffer.unwrapFully() as BaseJvmBuffer
    }

    private fun kotlinx.coroutines.CoroutineScope.writer(
        lane: SealingLane,
        label: Char,
    ): Job = launch(start = CoroutineStart.UNDISPATCHED) { lane.submit(Sealing.Write, plain(label), Duration.INFINITE) }

    /** b is cancelled while queued behind a's held seal: b is never sealed, and c, queued after it, follows a with no hole. */
    @Test
    fun aWriterCancelledWhileQueuedIsNeverSealed() {
        val sealer = GatedSealer().apply { hold('a') }
        forced(sealer) {
            val lane = SealingLane(sealer)
            val a = writer(lane, 'a')
            val b = writer(lane, 'b')
            val c = writer(lane, 'c')
            b.cancel()
            sealer.release('a')
            a.join()
            b.join()
            c.join()
            assertEquals(listOf('a', 'c'), sealer.sealed)
            assertTrue(b.isCancelled)
        }
    }

    /** b is cancelled while the holder seals b's turn: b waits for that record (its buffer is in use), sealed once. */
    @Test
    fun aWriterCancelledWhileItsTurnIsSealedWaitsForIt() {
        val sealer = GatedSealer().apply { hold('a') }.apply { hold('b') }
        forced(sealer) {
            val lane = SealingLane(sealer)
            val a = writer(lane, 'a')
            val b = writer(lane, 'b')
            sealer.release('a')
            sealer.entered('b')
            b.cancel()
            yield()
            assertFalse(b.isCompleted, "b returned while the holder was still sealing its buffer")
            sealer.release('b')
            a.join()
            b.join()
            assertEquals(listOf('a', 'b'), sealer.sealed)
            assertTrue(b.isCancelled)
        }
    }

    /** The holder a is cancelled inside its own seal with b and c queued: b takes the lane, seals its own and serves c. */
    @Test
    fun aCancelledHolderHandsTheLaneToTheNextWriter() {
        val sealer = GatedSealer().apply { hold('a') }
        forced(sealer) {
            val lane = SealingLane(sealer)
            val a = writer(lane, 'a')
            val b = writer(lane, 'b')
            val c = writer(lane, 'c')
            a.cancel()
            a.join()
            assertNotNull(withTimeoutOrNull(10.seconds) { c.join() }, "b and c were left queued with the lane held")
            b.join()
            assertEquals(listOf('b', 'c'), sealer.sealed)
        }
    }

    /**
     * The lost wakeup. The holder looks at the queue, finds it empty, and is held there; the writer then finds the lane
     * held, queues its turn and waits. When the holder lets the lane go it must see that turn: else it is stranded,
     * with the lane idle and nobody to serve it.
     */
    @Test
    fun aTurnQueuedWhileTheHolderLetsGoIsServed() {
        val sealer = GatedSealer()
        val queue = HeldQueue()
        val lane = SealingLane(sealer, queue)
        check(lane.tryHold())
        val holder =
            thread(name = "holder") {
                runBlocking { if (lane.finishTurn()) lane.serve() }
            }
        assertTrue(queue.sawEmpty.await(10, TimeUnit.SECONDS))
        val waiting = CountDownLatch(1)
        val writer =
            thread(name = "writer", isDaemon = true) {
                runBlocking {
                    launch(start = CoroutineStart.UNDISPATCHED) { lane.submit(Sealing.Write, plain('w'), Duration.INFINITE) }
                    waiting.countDown() // the submit suspended: its turn is queued and its second try for the lane failed
                }
            }
        assertTrue(waiting.await(10, TimeUnit.SECONDS))
        queue.resume.countDown()
        holder.join(10_000)
        assertFalse(holder.isAlive)
        assertEquals(listOf('w'), sealer.sealed, "the writer's turn was stranded when the holder let the lane go")
        writer.join(10_000)
    }

    /** A queue whose first look at an empty queue waits, then answers "empty", as a holder that looked just before. */
    private class HeldQueue : ConcurrentLinkedQueue<SealingLane.Turn>() {
        private val holdOnce = AtomicBoolean(true)
        val sawEmpty = CountDownLatch(1)
        val resume = CountDownLatch(1)

        override fun peek(): SealingLane.Turn? {
            val head = super.peek()
            if (head == null && holdOnce.compareAndSet(true, false)) {
                sawEmpty.countDown()
                resume.await(10, TimeUnit.SECONDS)
            }
            return head
        }
    }
}
