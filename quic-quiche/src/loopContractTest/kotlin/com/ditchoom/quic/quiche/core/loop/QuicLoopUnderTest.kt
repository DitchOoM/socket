@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.testkit.Armed
import com.ditchoom.io.loop.testkit.HandedWork
import com.ditchoom.io.loop.testkit.LoopUnderTest
import com.ditchoom.io.loop.testkit.waitUntil
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** QUIC's [Loop], with no connection on it, on a thread of its own as a loop set starts one: what [com.ditchoom.io.loop.testkit.LoopContract] drives. */
internal class QuicLoopUnderTest(
    poller: Poller,
) : LoopUnderTest {
    private val loop =
        Loop(
            id = 7,
            name = "quic-loop-contract",
            poller = poller,
            clock = MonotonicClock,
            receive = ReceiveBatch(FixedPool(1) { ReceiveBuffer(it, nativeBytes(1500)) }, BatchLimits(1, 1500)),
            freeOnStop = { },
        )
    private val stopped = AtomicInt(RUNNING)

    init {
        when (val start = startLoop(loop, "quic-loop-contract")) {
            LoopStart.Started -> Unit
            is LoopStart.Refused -> throw AssertionError("the platform refused the loop's thread", start.thrown.throwable)
        }
    }

    override fun work(
        onLoop: () -> Unit,
        gone: () -> Unit,
    ): HandedWork {
        val work =
            object : LoopWork() {
                override fun run(port: LoopPort<LoopWork, ConnEnd>) = onLoop()

                override fun gone(end: ConnEnd) = gone()
            }
        return HandedWork { loop.port.submit(work) }
    }

    override fun now(): Nanos = loop.clock.now()

    override fun arm(
        due: Nanos,
        action: () -> Unit,
    ): Armed {
        val node = loop.port.arm(due, Runnable { action() })
        return Armed { node.disarm() }
    }

    override fun stop() {
        if (stopped.load() == STOPPED) return
        loop.close(Runnable { stopped.store(STOPPED) })
        waitUntil("QUIC's loop stopped") { stopped.load() == STOPPED }
    }

    private companion object {
        const val RUNNING = 0
        const val STOPPED = 1
    }
}
