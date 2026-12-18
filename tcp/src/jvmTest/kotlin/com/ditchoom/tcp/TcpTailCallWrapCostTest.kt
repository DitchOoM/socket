@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.TcpFrameHandler
import com.ditchoom.transport.TcpReceiving
import com.ditchoom.transport.TcpReply
import com.ditchoom.transport.handleFrames
import com.ditchoom.transport.receiveFrames
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test

/**
 * Measurement only (design note tailcall-wrap-cost-2026-12-18): what a USER-style handler whose last line is `reply.send(...)`
 * costs the loop thread per echo, with this source set compiled with Kotlin 2.5's default (`-PuserTailWrap=on`) or with our
 * flag (off, the default of this build). Prints `ALLOC <shape> <bytes per echo>`; asserts nothing.
 */
class TcpTailCallWrapCostTest {
    private val codec = TickCodec(WireSize.exact(32.bytes), DecodeCost.Parse)

    /** The user's lambda, SAM-converted: the last line is the send. */
    @Test
    fun lambdaTailSend() =
        measure("lambda-tail-send") { wire, thread ->
            wire.served.handleFrames(codec) { t: Tick, reply ->
                thread.mark()
                reply.send(t, codec)
            }
        }

    /** The user's class: the last line is the send. */
    @Test
    fun classTailSend() =
        measure("class-tail-send") { wire, thread ->
            wire.served.handleFrames(
                codec,
                handler =
                    object : TcpFrameHandler<Tick> {
                        override suspend fun onFrame(
                            value: Tick,
                            reply: TcpReply,
                        ) {
                            thread.mark()
                            reply.send(value, codec)
                        }
                    },
            )
        }

    /** The user's own suspend helper, called last, which itself ends with the send (two tail frames). */
    @Test
    fun helperTailSend() =
        measure("helper-tail-send") { wire, thread ->
            wire.served.handleFrames(codec) { t: Tick, reply ->
                thread.mark()
                answer(t, reply)
            }
        }

    private suspend fun answer(
        t: Tick,
        reply: TcpReply,
    ) {
        t.payload = t.payload + 1
        reply.send(t, codec)
    }

    /** Code after the send: a state machine (the cost without the wrap, for comparison). */
    @Test
    fun lambdaSendThenMore() =
        measure("lambda-send-then-more") { wire, thread ->
            wire.served.handleFrames(codec) { t: Tick, reply ->
                thread.mark()
                reply.send(t, codec)
                sink.incrementAndGet()
            }
        }

    private val sink = AtomicLong(0L)

    private class LoopThread {
        val id = AtomicLong(-1L)

        fun mark() {
            id.set(Thread.currentThread().threadId())
        }
    }

    private fun measure(
        shape: String,
        install: (Wire, LoopThread) -> TcpReceiving,
    ) = runTestNoTimeSkipping {
        val wire = Wire(leakedConfig())
        wire.open()
        try {
            val thread = LoopThread()
            check(install(wire, thread) == TcpReceiving.Receiving)
            val echoed = AtomicLong(0L)
            val clientCodec = TickCodec(WireSize.exact(32.bytes), DecodeCost.Parse)
            check(wire.client.receiveFrames(clientCodec) { _: Tick, _ -> echoed.incrementAndGet() } == TcpReceiving.Receiving)
            val out =
                Tick().also {
                    it.id = 1
                    it.payload = 24
                }

            suspend fun roundTrip() {
                val before = echoed.get()
                wire.client.write(out, codec).orReturn { error("send $it") }
                while (echoed.get() == before) yield()
            }
            repeat(WARM_UP) { roundTrip() }
            val id = thread.id.get()
            var smallest = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                smallest = minOf(smallest, AllocationWindows.bytesOn(id) { repeat(ROUNDS) { roundTrip() } })
            }
            println("ALLOC\t$shape\t${"%.1f".format(smallest.toDouble() / ROUNDS)}\tB/echo\tsmallest=$smallest over $ROUNDS")
        } finally {
            wire.close()
        }
    }

    private companion object {
        const val WARM_UP = 20_000
        const val ROUNDS = 2_000
    }
}
