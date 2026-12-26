package com.ditchoom.io.loop

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The loop's contract on whichever poller the platform has: NIO's selector on the JVM and Android, epoll on Linux. */
class ChannelLoopTests {
    private val loop = ChannelLoop("test-loop").also { it.start() }
    private val pipes = ArrayList<TestPipe>()

    @AfterTest
    fun closePipes() {
        for (p in pipes) p.close()
    }

    private fun pipe(): TestPipe = TestPipe().also { pipes += it }

    private fun onLoop(block: (ChannelLoop) -> Unit) {
        val done = Mailbox<Result<Unit>>()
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
        done.next()!!.getOrThrow()
    }

    private class Recorder(
        private val loop: ChannelLoop,
    ) : ChannelSeat {
        val events = Mailbox<String>()

        override fun ready(ops: Int) {
            events.put("ready $ops on the loop: ${loop.onLoop}")
        }

        override fun loopStopped(end: LoopStopped) {
            events.put("stopped ${end.cause.message}")
        }

        fun next(): String = events.next() ?: "nothing in 10 s"
    }

    @Test
    fun aTaskSubmittedFromAnotherThreadRunsOnTheLoop() {
        // Seen asleep first: a task submitted before the loop's first sleep runs without a wake (the test below).
        while (!loop.port.asleep) Unit
        val wakesBefore = loop.wakes
        var ranOnLoop = false
        onLoop { ranOnLoop = it.onLoop }
        assertTrue(ranOnLoop)
        assertEquals(1, loop.wakes - wakesBefore, "the sleeping loop was woken once for the task")
    }

    @Test
    fun aTaskSubmittedWhileTheLoopIsAwakeRunsWithoutAWake() {
        // The loop is held in a pass while the task is submitted: the state a just-started loop is in on a slow runner.
        val started = Gate()
        val hold = Gate()
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    started.open()
                    hold.await()
                }

                override fun gone(end: LoopStopped) = Unit
            },
        )
        assertTrue(started.await())
        // Counted after the holder is running: its own wake, if any, is counted by then.
        val wakesBefore = loop.wakes
        val done = Mailbox<Boolean>()
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) = done.put(loop.onLoop)

                override fun gone(end: LoopStopped) = Unit
            },
        )
        hold.open()
        assertEquals(true, done.next())
        assertEquals(0, loop.wakes - wakesBefore, "a loop that was awake is not woken: it sees the task before it sleeps")
    }

    @Test
    fun aSeatedChannelsReadinessReachesItsSeatOnTheLoop() {
        val p = pipe()
        val seat = Recorder(loop)
        onLoop { it.attach(p.source, Ops.READ, seat) }
        p.write()
        assertEquals("ready ${Ops.READ} on the loop: true", seat.next())
    }

    @Test
    fun aDetachedChannelsTokenGoesToTheNextAndItsOldSeatHearsNothing() {
        val first = pipe()
        val second = pipe()
        val gone = Recorder(loop)
        val next = Recorder(loop)
        var firstKey: SeatKey? = null
        var secondKey: SeatKey? = null
        onLoop { firstKey = it.attach(first.source, Ops.READ, gone) }
        onLoop {
            it.detach(firstKey!!)
            secondKey = it.attach(second.source, Ops.READ, next)
        }
        first.write()
        second.write()
        assertEquals("ready ${Ops.READ} on the loop: true", next.next())
        assertTrue(gone.events.isEmpty, "a detached seat heard something")
        assertNotSame(firstKey, secondKey)
    }

    @Test
    fun aPassThatThrowsStopsTheLoopAndEverySeatAndLaterTaskIsToldWhy() {
        val p = pipe()
        val bystander = Recorder(loop)
        val other = pipe()
        onLoop {
            it.attach(other.source, Ops.READ, bystander)
            it.attach(
                p.source,
                Ops.READ,
                object : ChannelSeat {
                    override fun ready(ops: Int) = throw IllegalStateException("seat broke")

                    override fun loopStopped(end: LoopStopped) = Unit
                },
            )
        }
        p.write()
        assertEquals("stopped seat broke", bystander.next())
        val after = Mailbox<Throwable>()
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) = error("ran on a stopped loop")

                override fun gone(end: LoopStopped) = after.put(end.cause)
            },
        )
        assertEquals("seat broke", after.next()?.message)
        assertTrue(!loop.isRunning)
    }

    @Test
    fun aGroupReplacesALoopThatStopped() {
        val group = ChannelLoopGroup(1, "group-test")
        val first = group.next { throw it }
        assertSame(first, group.next { throw it })
        val p = pipe()
        val stopped = Mailbox<Unit>()
        first.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    loop.attach(
                        p.source,
                        Ops.READ,
                        object : ChannelSeat {
                            override fun ready(ops: Int) = throw IllegalStateException("broke")

                            override fun loopStopped(end: LoopStopped) = stopped.put(Unit)
                        },
                    )
                }

                override fun gone(end: LoopStopped) = Unit
            },
        )
        p.write()
        assertEquals(Unit, stopped.next())
        while (first.isRunning) Unit
        val replacement = group.next { throw it }
        assertNotSame(first, replacement)
        assertTrue(replacement.isRunning)
    }

    private class NoneLeft : RuntimeException("no descriptor is left")

    @Test
    fun aPlaceWhoseLoopCannotBeMadeGivesTheLoopOfAnotherAndIsTriedAgain() {
        var left = 1
        val group = ChannelLoopGroup(3, "short") { name -> if (left-- > 0) ChannelLoop(name) else throw NoneLeft() }
        val first = group.next { throw it }
        repeat(5) { assertSame(first, group.next { throw it }) }
        left = 2
        // Places 0, 1 and 2 again: the two that had none have one now.
        assertEquals(3, List(3) { group.next { throw it } }.toSet().size)
    }

    @Test
    fun connectionsOpenedInAShortageAreSpreadOverTheLoopsThereAre() {
        var left = 2
        val group = ChannelLoopGroup(4, "spread") { name -> if (left-- > 0) ChannelLoop(name) else throw NoneLeft() }
        val given = List(16) { group.next { throw it } }.groupingBy { it }.eachCount()
        // Places 0 and 1 have a loop and give 4 each; the 8 that places 2 and 3 cannot serve are shared out evenly.
        assertEquals(listOf(8, 8), given.values.toList())
    }

    @Test
    fun aGroupWithNoLoopTellsItsCallerWhyAndHasOneOnceTheSystemGivesIt() {
        var left = 0
        val group = ChannelLoopGroup(2, "none") { name -> if (left-- > 0) ChannelLoop(name) else throw NoneLeft() }
        var told = 0
        assertFailsWith<NoneLeft> {
            group.next {
                told++
                throw it
            }
        }
        assertEquals(1, told)
        left = 1
        assertTrue(group.next { throw it }.isRunning)
    }
}
