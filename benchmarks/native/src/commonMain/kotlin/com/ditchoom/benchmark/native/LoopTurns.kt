@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.benchmark.native

import com.ditchoom.io.loop.InboxItem
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.PortWork
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SeatNumber
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest

/**
 * What a loop's own part of a turn costs, without a system call: a thousand turns an operation, each with one socket ready and one item of
 * work, the calls a loop makes of its port and nothing else. The loop's recorder is in it: what a step costs shows here first.
 */
internal class LoopTurns : Bench("loopTurns", Bench.Kind.Throughput, unitsPerOp = TURNS, unit = "turns") {
    private class Item : InboxItem<Item>() {
        override fun self() = this
    }

    private val nowhere =
        object : Poller {
            override fun add(
                socket: SocketRef,
                token: Int,
            ) = PollerAnswer.Taken

            override fun remove(token: Int) = Unit

            override fun interest(
                token: Int,
                write: WriteInterest,
            ) = PollerAnswer.Taken

            override fun await(
                until: NextDue,
                ready: ReadyTokens,
                now: Nanos,
            ) = WakeCause.Readable

            override fun wake() = Unit

            override fun close() = Unit
        }

    private val port =
        LoopPort<Item, Unit>(
            nowhere,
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
            time = { Nanos(clock) },
        )
    private val ready = ReadyTokens(4).also { it.add(1, 1) }
    private var clock = 0L

    override suspend fun setUp(config: Config) = port.started(Nanos(clock))

    override suspend fun op() {
        repeat(TURNS) {
            clock += 1_000
            val now = Nanos(clock)
            port.submit(Item())
            port.fireDue(now)
            port.runWork()
            port.endPass()
            port.beginSleep(NextDue.None)
            port.endSleep()
            port.waited(ready, WakeCause.Readable, now)
            port.serves(SeatNumber.of(1), 1, 0)
        }
    }

    override suspend fun tearDown() = Unit
}

private const val TURNS = 1_000
