package com.ditchoom.io.loop

import com.ditchoom.io.loop.edge.ReadinessSeat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.channels.ClosedSelectorException
import java.nio.channels.Pipe
import java.nio.channels.SelectionKey
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** How a loop stops (every seat and task told, the selector closed, whatever throws) and how it measures its sleep. */
class LoopStopAndClockTests {
    private val pipes = ArrayList<Pipe>()

    @AfterTest
    fun closePipes() {
        for (p in pipes) {
            p.source().close()
            p.sink().close()
        }
    }

    private fun pipe(): Pipe = Pipe.open().also { it.source().configureBlocking(false) }.also { pipes += it }

    private fun onLoop(
        loop: ChannelLoop,
        block: (ChannelLoop) -> Unit,
    ) {
        val done = ArrayBlockingQueue<Result<Unit>>(1)
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    done.put(runCatching { block(loop) })
                }

                override fun gone(end: LoopStopped) {
                    done.put(Result.failure(end.cause))
                }
            },
        )
        done.poll(10, TimeUnit.SECONDS)!!.getOrThrow()
    }

    @Test
    fun aSeatThatThrowsWhenToldTheLoopStoppedDoesNotKeepTheRestFromHearingIt() {
        val loop = ChannelLoop("stop-loop").also { it.start() }
        val trigger = pipe()
        val bystander = pipe()
        val heard = ArrayBlockingQueue<String>(4)
        val loopThread = ArrayBlockingQueue<Thread>(1)
        onLoop(loop) {
            loopThread.put(Thread.currentThread())
            // Token 0: throws when the loop stops; token 1 must still be told.
            it.attach(
                trigger.source(),
                SelectionKey.OP_READ,
                object : ChannelSeat {
                    override fun ready(ops: Int) = throw IllegalStateException("seat broke")

                    override fun loopStopped(end: LoopStopped) = throw IllegalStateException("told badly")
                },
            )
            it.attach(
                bystander.source(),
                SelectionKey.OP_READ,
                object : ChannelSeat {
                    override fun ready(ops: Int) = Unit

                    override fun loopStopped(end: LoopStopped) = heard.put("stopped: ${end.cause.message}")
                },
            )
        }
        trigger.sink().write(ByteBuffer.wrap(byteArrayOf(1)))
        assertEquals("stopped: seat broke", heard.poll(10, TimeUnit.SECONDS))
        val after = ArrayBlockingQueue<String>(1)
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) = after.put("ran on a stopped loop")

                override fun gone(end: LoopStopped) = after.put("gone: ${end.cause.message}")
            },
        )
        assertEquals("gone: seat broke", after.poll(10, TimeUnit.SECONDS), "the inbox was never shut")
        // The selector closes last, after the inbox was handed back: once the loop's thread has ended, it is closed or was left open.
        val ended = loopThread.take().apply { join(10_000) }
        assertFalse(ended.isAlive, "the loop's thread is still there")
        assertFailsWith<ClosedSelectorException>("the selector was left open") {
            loop.attach(pipe().source(), SelectionKey.OP_READ, Silent)
        }
    }

    @Test
    fun aGroupThatLosesTheRaceForASlotClosesTheLoopItMade() {
        val made = ArrayList<ChannelLoop>()
        val firstMade = CountDownLatch(1)
        val otherWon = CountDownLatch(1)
        val group =
            ChannelLoopGroup(1, "race") { name ->
                val loop = ChannelLoop(name)
                synchronized(made) { made += loop }
                if (name == "race-1") {
                    firstMade.countDown()
                    // Held until the other caller has filled the slot: this caller's compare-and-set then loses.
                    otherWon.await(10, TimeUnit.SECONDS)
                }
                loop
            }
        var slow: ChannelLoop? = null
        val loser = thread(name = "slow-next") { slow = group.next { throw it } }
        assertTrue(firstMade.await(10, TimeUnit.SECONDS))
        val fast = group.next { throw it }
        otherWon.countDown()
        loser.join(10_000)
        assertSame(fast, slow, "both callers got the loop in the slot")
        val dropped = made.single { it !== fast }
        assertFailsWith<ClosedSelectorException>("the dropped loop's selector was left open") {
            dropped.attach(pipe().source(), SelectionKey.OP_READ, Silent)
        }
    }

    /** The system gives no thread: whoever got the loop from the group meanwhile is told that it stopped, and waits for nothing. */
    @Test
    fun aLoopTheSystemGivesNoThreadIsStoppedAndItsPlaceIsTriedAgain() {
        val threads = AtomicInteger()
        val unstarted = AtomicReference<ChannelLoop>()
        val group =
            ChannelLoopGroup(1, "threadless") { name ->
                ChannelLoop(name, SelectorPoller(selectedKeysOfThisRuntime()), { 0L }, Long.MAX_VALUE) { thread, body ->
                    // A thread that was started already refuses its start, as one refuses that the system has no room for.
                    if (threads.getAndIncrement() == 0) LoopThread(thread, {}).also { it.start() } else LoopThread(thread, body)
                }.also { unstarted.compareAndSet(null, it) }
            }
        assertFailsWith<IllegalThreadStateException> { group.next { throw it } }
        val told = ArrayBlockingQueue<String>(1)
        unstarted.get().submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) = told.put("ran")

                override fun gone(end: LoopStopped) = told.put("gone")
            },
        )
        assertEquals("gone", told.poll(10, TimeUnit.SECONDS), "a task handed to a loop without a thread waits for ever")
        assertTrue(group.next { throw it }.isRunning)
    }

    @Test
    fun aPassSleepsUntilADeadlineMeasuredFromAfterItsWorkNotFromItsStart() {
        val offset = AtomicLong()
        val clock = LoopClock { System.nanoTime() + offset.get() }
        val loop = ChannelLoop("clock-loop", clock).also { it.start() }
        val fired = CountDownLatch(1)
        val ranWork = AtomicInteger()
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    // Due 10 s and 20 ms from now; this task then "works" for 10 s of the loop's clock.
                    loop.port.arm(Nanos(clock.nanos() + WORK + DUE_AFTER_WORK)) { fired.countDown() }
                    offset.addAndGet(WORK)
                    ranWork.incrementAndGet()
                }

                override fun gone(end: LoopStopped) = Unit
            },
        )
        // Measured from the pass's start, the loop would sleep the 10 s of work as well: far past this bound.
        assertTrue(fired.await(5, TimeUnit.SECONDS), "the deadline fired late by the pass's own work")
        assertEquals(1, ranWork.get())
        assertNotNull(loop)
    }

    @Test
    fun aSeatIsToldItsLoopStoppedOnceHoweverManyOfItsTasksWereQueued() =
        runBlocking {
            val loop = ChannelLoop("once-loop").also { it.start() }
            val told = AtomicInteger()
            val seat = ReadinessSeat(pipe().source(), loop) { told.incrementAndGet() }
            val hold = CountDownLatch(1)
            loop.submit(
                object : LoopTask() {
                    override fun run(loop: ChannelLoop) {
                        hold.await(10, TimeUnit.SECONDS)
                        throw IllegalStateException("pass broke")
                    }

                    override fun gone(end: LoopStopped) = Unit
                },
            )
            // Both sides' arm tasks queue behind the held task, so the stop hands both back to the seat.
            val incoming = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { seat.awaitIncoming() }
            val writable = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { seat.awaitWritable() }
            hold.countDown()
            assertEquals(Readiness.Closed, incoming.await())
            assertEquals(Readiness.Closed, writable.await())
            assertEquals(1, told.get(), "onLoopStopped calls")
        }

    @Test
    fun aSeatsOwnerHearsTheLoopStoppedBeforeAnyWaitEndsClosed() =
        runBlocking {
            val loop = ChannelLoop("heard-first-loop").also { it.start() }
            // A waiter's resume is handed to its dispatcher on the thread that ends the wait, so this count says, at
            // the moment the owner hears, how many waits have already ended: an ordering, not a timing.
            val wakes = AtomicInteger()
            val counting =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        wakes.incrementAndGet()
                        Dispatchers.Default.dispatch(context, block)
                    }
                }
            val wakesWhenTold = AtomicInteger(-1)
            val seat = ReadinessSeat(pipe().source(), loop) { wakesWhenTold.set(wakes.get()) }
            val hold = CountDownLatch(1)
            loop.submit(
                object : LoopTask() {
                    override fun run(loop: ChannelLoop) {
                        hold.await(10, TimeUnit.SECONDS)
                        throw IllegalStateException("pass broke")
                    }

                    override fun gone(end: LoopStopped) = Unit
                },
            )
            val incoming = async(counting, start = CoroutineStart.UNDISPATCHED) { seat.awaitIncoming() }
            val writable = async(counting, start = CoroutineStart.UNDISPATCHED) { seat.awaitWritable() }
            hold.countDown()
            assertEquals(Readiness.Closed, incoming.await())
            assertEquals(Readiness.Closed, writable.await())
            assertEquals(0, wakesWhenTold.get(), "waits already ended Closed when the owner heard the loop stopped")
        }

    private object Silent : ChannelSeat {
        override fun ready(ops: Int) = Unit

        override fun loopStopped(end: LoopStopped) = Unit
    }

    private companion object {
        const val WORK = 10_000_000_000L
        const val DUE_AFTER_WORK = 20_000_000L
    }
}
