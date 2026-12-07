package com.ditchoom.socket.loop

import java.nio.ByteBuffer
import java.nio.channels.Pipe
import java.nio.channels.SelectionKey
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ChannelLoopTests {
    private val loop = ChannelLoop("test-loop").also { it.start() }
    private val pipes = ArrayList<Pipe>()

    @AfterTest
    fun closePipes() {
        for (p in pipes) {
            p.source().close()
            p.sink().close()
        }
    }

    private fun pipe(): Pipe = Pipe.open().also { it.source().configureBlocking(false) }.also { pipes += it }

    private fun onLoop(block: (ChannelLoop) -> Unit) {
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

    private class Recorder : ChannelSeat {
        val events = ArrayBlockingQueue<String>(16)

        override fun ready(ops: Int) {
            events.put("ready $ops on ${Thread.currentThread().name}")
        }

        override fun loopStopped(end: LoopStopped) {
            events.put("stopped ${end.cause.message}")
        }

        fun next(): String = events.poll(10, TimeUnit.SECONDS) ?: "nothing in 10 s"
    }

    @Test
    fun aTaskSubmittedFromAnotherThreadRunsOnTheLoop() {
        // Seen asleep first: a task submitted before the loop's first sleep runs without a wake (the test below).
        while (!loop.port.asleep) Thread.onSpinWait()
        val wakesBefore = loop.wakes
        var ranOn = ""
        onLoop { ranOn = Thread.currentThread().name }
        assertEquals("test-loop", ranOn)
        assertEquals(1, loop.wakes - wakesBefore, "the sleeping loop was woken once for the task")
    }

    @Test
    fun aTaskSubmittedWhileTheLoopIsAwakeRunsWithoutAWake() {
        // The loop is held in a pass while the task is submitted: the state a just-started loop is in on a slow runner.
        val hold = CountDownLatch(1)
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    hold.await(10, TimeUnit.SECONDS)
                }

                override fun gone(end: LoopStopped) = Unit
            },
        )
        // Counted after the holder's submit returned: its own wake, if any, is counted by then.
        val wakesBefore = loop.wakes
        var ranOn = ""
        val ran = Thread { onLoop { ranOn = Thread.currentThread().name } }.apply { start() }
        while (ran.state != Thread.State.TIMED_WAITING) Thread.onSpinWait()
        hold.countDown()
        ran.join()
        assertEquals("test-loop", ranOn)
        assertEquals(0, loop.wakes - wakesBefore, "a loop that was awake is not woken: it sees the task before it sleeps")
    }

    @Test
    fun aSeatedChannelsReadinessReachesItsSeatOnTheLoop() {
        val p = pipe()
        val seat = Recorder()
        onLoop { it.attach(p.source(), SelectionKey.OP_READ, seat) }
        p.sink().write(ByteBuffer.wrap(byteArrayOf(1)))
        assertEquals("ready ${SelectionKey.OP_READ} on test-loop", seat.next())
    }

    @Test
    fun aDetachedChannelsTokenGoesToTheNextAndItsOldSeatHearsNothing() {
        val first = pipe()
        val second = pipe()
        val gone = Recorder()
        val next = Recorder()
        var firstKey: SelectionKey? = null
        var secondKey: SelectionKey? = null
        onLoop { firstKey = it.attach(first.source(), SelectionKey.OP_READ, gone) }
        onLoop {
            it.detach(firstKey!!)
            secondKey = it.attach(second.source(), SelectionKey.OP_READ, next)
        }
        first.sink().write(ByteBuffer.wrap(byteArrayOf(1)))
        second.sink().write(ByteBuffer.wrap(byteArrayOf(2)))
        assertEquals("ready ${SelectionKey.OP_READ} on test-loop", next.next())
        assertTrue(gone.events.isEmpty(), "a detached seat heard ${gone.events}")
        assertNotSame(firstKey, secondKey)
    }

    @Test
    fun aPassThatThrowsStopsTheLoopAndEverySeatAndLaterTaskIsToldWhy() {
        val p = pipe()
        val bystander = Recorder()
        val other = pipe()
        onLoop {
            it.attach(other.source(), SelectionKey.OP_READ, bystander)
            it.attach(
                p.source(),
                SelectionKey.OP_READ,
                object : ChannelSeat {
                    override fun ready(ops: Int) = throw IllegalStateException("seat broke")

                    override fun loopStopped(end: LoopStopped) = Unit
                },
            )
        }
        p.sink().write(ByteBuffer.wrap(byteArrayOf(1)))
        assertEquals("stopped seat broke", bystander.next())
        val after = ArrayBlockingQueue<Throwable>(1)
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) = error("ran on a stopped loop")

                override fun gone(end: LoopStopped) = after.put(end.cause)
            },
        )
        assertEquals("seat broke", after.poll(10, TimeUnit.SECONDS)?.message)
        assertTrue(!loop.isRunning)
    }

    @Test
    fun aGroupReplacesALoopThatStopped() {
        val group = ChannelLoopGroup(1, "group-test")
        val first = group.next()
        assertSame(first, group.next())
        val p = pipe()
        val stopped = ArrayBlockingQueue<Unit>(1)
        first.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    loop.attach(
                        p.source(),
                        SelectionKey.OP_READ,
                        object : ChannelSeat {
                            override fun ready(ops: Int) = throw IllegalStateException("broke")

                            override fun loopStopped(end: LoopStopped) = stopped.put(Unit)
                        },
                    )
                }

                override fun gone(end: LoopStopped) = Unit
            },
        )
        p.sink().write(ByteBuffer.wrap(byteArrayOf(1)))
        stopped.poll(10, TimeUnit.SECONDS)!!
        while (first.isRunning) Thread.onSpinWait()
        val replacement = group.next()
        assertNotSame(first, replacement)
        assertTrue(replacement.isRunning)
    }
}
