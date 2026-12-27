package com.ditchoom.io.loop

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.CoroutineContext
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

    /** What the seats and the wakes of one turn did, in order; written on the loop. */
    private class Log {
        val lines = ArrayList<String>()
    }

    /** A caller that waits on a dispatcher which logs its wake where the loop makes it. */
    private fun waiter(
        name: String,
        log: Log,
    ): CancellableContinuation<Unit> {
        var waiting: CancellableContinuation<Unit>? = null
        val logs =
            object : CoroutineDispatcher() {
                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    log.lines += "woke $name"
                }
            }
        CoroutineScope(logs).launch(start = CoroutineStart.UNDISPATCHED) { suspendCancellableCoroutine { waiting = it } }
        return waiting!!
    }

    /** [count] channels, all ready at the loop's next look, whose seats wake a caller each; [then] is what a seat does after its wake. */
    private fun readyTogether(
        count: Int,
        log: Log,
        then: (Int) -> Unit = {},
    ) = onLoop { on ->
        repeat(count) { n ->
            val pipe = pipe()
            val caller = waiter("$n", log)
            on.attach(
                pipe.source,
                Ops.READ,
                object : ChannelSeat {
                    private var told = 0

                    override fun ready(ops: Int) {
                        if (told++ != 0) return
                        log.lines += "read"
                        on.wake(caller)
                        then(n)
                    }

                    override fun loopStopped(end: LoopStopped) = Unit
                },
            )
            // Written before the loop looks: this is its own thread.
            pipe.write()
        }
    }

    @Test
    fun theCallersOfOneTurnAreWokenOnceEveryReadyChannelWasRead() {
        val log = Log()
        readyTogether(3, log)
        onLoop { }
        onLoop { assertEquals(listOf("read", "read", "read", "woke", "woke", "woke"), log.lines.map { it.substringBefore(' ') }) }
    }

    /** With no poller, which says for itself how many ready channels one wait answers. */
    @Test
    fun aLongTurnHandsItsCallersOnBeforeItsEnd() {
        val log = Log()
        val held = HeldWakes()
        held.during {
            repeat(HeldWakes.MOST + 1) {
                log.lines += "read"
                held.wake(waiter("$it", log))
            }
        }
        val kinds = log.lines.map { it.substringBefore(' ') }
        assertEquals(HeldWakes.MOST, kinds.indexOf("woke"), "the first wake waited for more reads than the bound")
        assertEquals(HeldWakes.MOST + 1, kinds.count { it == "woke" })
    }

    /** A caller waiting on a dispatcher that runs [dispatched] where the loop wakes it, and answers [needed] to whether it must be asked at all. */
    private fun callerOn(
        needed: () -> Boolean = { true },
        dispatched: () -> Unit,
    ): CancellableContinuation<Unit> {
        var waiting: CancellableContinuation<Unit>? = null
        val dispatcher =
            object : CoroutineDispatcher() {
                override fun isDispatchNeeded(context: CoroutineContext): Boolean = needed()

                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) = dispatched()
            }
        CoroutineScope(dispatcher).launch(start = CoroutineStart.UNDISPATCHED) { suspendCancellableCoroutine { waiting = it } }
        return waiting!!
    }

    /** An executor that runs what it is handed at once: the woken caller goes on inside its wake, and closes a connection whose reader waits. */
    @Test
    fun aCallerWokenFromInsideAnothersWakeIsWokenToo() {
        val woken = ArrayList<String>()
        val held = HeldWakes()
        val second = callerOn { woken += "second" }
        held.during {
            held.wake(
                callerOn {
                    woken += "first"
                    held.wake(second)
                },
            )
            held.handOn()
        }
        assertEquals(listOf("first", "second"), woken)
    }

    /** One caller's own dispatcher fails: that is its caller's loss, and nobody else's. */
    @Test
    fun aDispatcherThatThrowsKeepsNobodyElseHeld() {
        val woken = ArrayList<String>()
        val held = HeldWakes()
        var broken = false
        held.during {
            held.wake(callerOn(needed = { if (broken) throw IllegalStateException("dispatcher broke") else true }) { })
            held.wake(callerOn { woken += "second" })
            broken = true
        }
        assertEquals(listOf("second"), woken)
    }

    @Test
    fun aSeatThatTookLongHandsOnTheCallersHeldUntilThen() {
        val log = Log()
        readyTogether(3, log) { if (log.lines.size == 2) loop.wakeHeld() }
        onLoop { }
        onLoop { assertEquals("read, read, woke, woke, read, woke", log.lines.joinToString { it.substringBefore(' ') }) }
    }

    /** A seat that throws ends the loop: the callers whose bytes were read before it still learn of them. */
    @Test
    fun aTurnThatThrowsStillWakesTheCallersOfTheChannelsReadBefore() {
        val log = Log()
        val stopped = Mailbox<String>()
        onLoop {
            it.attach(
                pipe().source,
                Ops.READ,
                object : ChannelSeat {
                    override fun ready(ops: Int) = Unit

                    override fun loopStopped(end: LoopStopped) = stopped.put(log.lines.joinToString { line -> line.substringBefore(' ') })
                },
            )
        }
        readyTogether(1, log) { throw IllegalStateException("seat broke") }
        assertEquals("read, woke", stopped.next())
    }

    @Test
    fun aWakeOutsideATurnAtTheChannelsIsMadeAtOnce() {
        val log = Log()
        onLoop {
            it.wake(waiter("task", log))
            assertEquals(listOf("woke task"), log.lines)
        }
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
