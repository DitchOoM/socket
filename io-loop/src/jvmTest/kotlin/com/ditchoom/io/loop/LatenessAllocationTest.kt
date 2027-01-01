package com.ditchoom.io.loop

import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Recording lateness costs the loop nothing: the fire path's record, the pass's begin and end,
 * the cell allocate 0 B on the loop thread, round after round. The C1 lane runs this again with C2 off
 * (`:io-loop:jvmAllocationC1Test`), so a pass that only escape analysis earns shows as bytes there. The deadlines
 * are armed before the window opens: arming a one-off node allocates the node, and is not the recording path.
 */
class LatenessAllocationTest {
    private val port =
        LoopPort<Item, Unit>(
            object : Poller {
                override fun add(
                    socket: SocketRef,
                    token: Int,
                ) = error("no sockets")

                override fun remove(token: Int) = error("no sockets")

                override fun interest(
                    token: Int,
                    write: WriteInterest,
                ) = error("no sockets")

                override fun await(
                    until: NextDue,
                    ready: ReadyTokens,
                    now: Nanos,
                ): WakeCause = error("never sleeps")

                override fun wake() = Unit

                override fun close() = Unit
            },
            {},
            object : PortWork<Item, Unit> {
                override fun run(
                    work: Item,
                    port: LoopPort<Item, Unit>,
                ) = Unit

                override fun gone(
                    work: Item,
                    end: Unit,
                ) = Unit
            },
            time = { Nanos(0L) },
        )

    private class Item : InboxItem<Item>() {
        override fun self() = this
    }

    @Test
    fun recordingLatenessAllocatesNothingOnTheLoop() {
        val fired = IntArray(1)
        val rearmable = port.rearmable { fired[0]++ }
        val nodes = Array((ROUNDS + WARM_UP) * FIRES) { port.node(Nanos(1L)) { fired[0]++ } }
        var next = 0
        val bytes = LongArray(ROUNDS)
        val me = Thread.currentThread().id
        var clock = 1_000L

        fun round() {
            repeat(FIRES) {
                clock += 7
                // Due earlier than now: each fire is late, and recorded.
                port.arm(rearmable, Nanos(clock - 3))
                port.arm(nodes[next++])
                port.fireDue(Nanos(clock))
                port.endPass()
            }
        }
        repeat(WARM_UP) { round() }
        AllocationWindows.roundsOn(longArrayOf(me), ROUNDS) { round() }.all(0).forEachIndexed { i, b -> bytes[i] = b }
        assertTrue(fired[0] > 0)
        val seen = port.lateness(Nanos(clock + 1))
        assertTrue(seen.lateFires > 0 && seen.worst.isPositive(), "the fires were recorded: $seen")
        assertEquals(0L, bytes.min(), "bytes per round of $FIRES fires: ${bytes.toList()}")
    }

    /** Every step of a turn with a seat to serve and somebody who listens for a stuck loop: the ring, the turn's look at the watch, and the wait's. */
    @Test
    fun aTurnsStepsAllocateNothingWithAListenerOrWithout() {
        val ready = ReadyTokens(4).also { it.add(1, 1) }
        var clock = 1_000L

        fun round() {
            repeat(FIRES) {
                clock += 7
                port.fireDue(Nanos(clock))
                port.runWork()
                port.endPass()
                port.beginSleep(NextDue.None)
                port.endSleep()
                port.waited(ready, WakeCause.Readable, Nanos(clock))
                port.serves(SeatNumber.of(1), 1, 0)
            }
        }
        port.started(Nanos(clock))
        val me = longArrayOf(Thread.currentThread().id)
        for (listens in listOf(false, true)) {
            if (listens) port.watch.tell(com.ditchoom.io.LateLoopSink { })
            repeat(WARM_UP) { round() }
            val bytes = AllocationWindows.roundsOn(me, ROUNDS) { round() }.all(0)
            assertEquals(0L, bytes.min(), "bytes per round of $FIRES turns, a listener: $listens: ${bytes.toList()}")
        }
        assertEquals(
            LoopStepKind.SeatServed,
            port.recorder
                .read()
                .steps
                .last()
                .kind,
        )
    }

    private companion object {
        const val WARM_UP = 20
        const val ROUNDS = 8
        const val FIRES = 256
    }
}
