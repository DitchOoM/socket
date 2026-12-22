@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.time.Duration

/**
 * What a suspend frame handler costs the connection's thread per echo: the bytes the loop's thread
 * allocated over [ROUNDS] echoes, smallest of [AllocationWindows.WINDOWS] windows, divided by [ROUNDS]. Each shape is its own test,
 * on its own connection. Prints one `ALLOC <shape> <bytes per echo>` line per shape; the gates hold
 * the shapes the design promises at 0 B (see the design note suspend-handler-on-loop-2026-12-18).
 */
class TcpSuspendHandlerAllocationTest {
    private val codec = TickCodec(WireSize.exact(32.bytes), DecodeCost.Parse)
    private val counted = AtomicLong(0L)

    /** A suspend handler (lambda, SAM-converted) that calls no suspend function. */
    @Test
    fun suspendHandlerCallingNothingSuspending() =
        gate("suspend-no-call", 0L) { wire, thread ->
            wire.served.receiveFrames(codec) { t: Tick, reply ->
                thread.mark()
                reply.trySend(t, codec)
            }
        }

    /** The same as a named class: variant (a), `fun interface` with `suspend fun onFrame`. */
    @Test
    fun suspendHandlerClassCallingNothingSuspending() =
        gate("suspend-class-no-call", 0L) { wire, thread ->
            wire.served.receiveFrames(
                codec,
                handler =
                    object : TcpFrameHandler<Tick> {
                        override suspend fun onFrame(
                            value: Tick,
                            reply: TcpReply,
                        ) {
                            thread.mark()
                            reply.trySend(value, codec)
                        }
                    },
            )
        }

    /** A handler whose last call is a suspend `send` that finds room: the compiler makes it a tail call, no state machine. */
    @Test
    fun suspendHandlerTailCallingSend() =
        gate("suspend-send-tail", 0L) { wire, thread ->
            wire.served.receiveFrames(codec) { t: Tick, reply ->
                thread.mark()
                reply.send(t, codec)
            }
        }

    /** A handler whose last call is a direct-write `send` (a lambda that captures nothing) that finds room: a tail call, 0 B. */
    @Test
    fun suspendHandlerTailCallingDirectWriteSend() =
        gate("suspend-send-direct-tail", 0L) { wire, thread ->
            wire.served.receiveFrames(codec) { _: Tick, reply ->
                thread.mark()
                reply.send(32.bytes, WRITE_FRAME)
            }
        }

    /** A handler whose only call is the non-suspending direct write: 0 B. */
    @Test
    fun suspendHandlerTryingDirectWrite() =
        gate("suspend-trysend-direct", 0L) { wire, thread ->
            wire.served.receiveFrames(codec) { _: Tick, reply ->
                thread.mark()
                reply.trySend(32.bytes, WRITE_FRAME)
            }
        }

    /** A handler that calls a suspend `send` that finds room, and does more after it: a state machine. */
    @Test
    fun suspendHandlerCallingSendThatDoesNotSuspend() =
        gate("suspend-send-then-more", null) { wire, thread ->
            wire.served.receiveFrames(codec) { t: Tick, reply ->
                thread.mark()
                reply.send(t, codec)
                counted.incrementAndGet()
            }
        }

    /** Variant (b): a `suspend (T, TcpReply) -> Unit` lambda, called through a handler that tail-calls it. */
    @Test
    fun suspendLambdaCallingSend() =
        gate("suspend-lambda-send", null) { wire, thread ->
            val f: suspend (Tick, TcpReply) -> Unit = { t, reply ->
                thread.mark()
                reply.send(t, codec)
                counted.incrementAndGet()
            }
            wire.served.receiveFrames(codec, handler = { t: Tick, reply -> f(t, reply) })
        }

    /** Variant (b) with no suspend call in the lambda at all. */
    @Test
    fun suspendLambdaCallingNothing() =
        gate("suspend-lambda-no-call", null) { wire, thread ->
            val f: suspend (Tick, TcpReply) -> Unit = { t, reply ->
                thread.mark()
                reply.trySend(t, codec)
            }
            wire.served.receiveFrames(codec, handler = { t: Tick, reply -> f(t, reply) })
        }

    /** A handler that really suspends on every frame (yield): the slow path, measured on the loop's thread only. */
    @Test
    fun suspendHandlerThatSuspendsEveryFrame() =
        gate("suspend-yield-every-frame", null) { wire, thread ->
            wire.served.receiveFrames(codec) { t: Tick, reply ->
                thread.markOnce()
                yield()
                reply.send(t, codec)
            }
        }

    /** The loop's thread, as the first frame's handler saw it. */
    private class LoopThread {
        val id = AtomicLong(-1L)

        fun mark() {
            id.set(Thread.currentThread().id)
        }

        /** For a handler that suspends: only the start of the first one is on the loop's thread for sure. */
        fun markOnce() {
            id.compareAndSet(-1L, Thread.currentThread().id)
        }
    }

    private fun gate(
        shape: String,
        expected: Long?,
        install: (Wire, LoopThread) -> TcpReceiving,
        // No time limit: what is asserted is bytes, and 5 windows of 2,000 echoes after 20,000 take a loaded host as long as they take.
    ) = runTestNoTimeSkipping(timeout = Duration.INFINITE) {
        val wire = Wire(leakedConfig())
        wire.open()
        try {
            val thread = LoopThread()
            check(install(wire, thread) == TcpReceiving.Receiving)
            // The client takes the echo with a callback too, on its own codec (see TcpLoopCallbackAllocationTest).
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
            val perEcho = smallest.toDouble() / ROUNDS
            println("ALLOC\t$shape\t${"%.1f".format(perEcho)}\tB/echo\tsmallest=$smallest over $ROUNDS")
            if (expected != null) {
                AllocationWindows.assertLoopBytes(expected, smallest, ROUNDS, "$shape: bytes the loop thread allocated over $ROUNDS echoes")
            }
        } finally {
            wire.close()
        }
    }

    private companion object {
        /** A 32-byte frame the peer's codec reads: written by a lambda that captures nothing, so the call allocates nothing. */
        val WRITE_FRAME: (WriteBuffer) -> Unit = { out ->
            out.writeInt(32)
            out.writeInt(1)
            out.writeLong(0L)
            out.writeLong(0L)
            out.writeLong(0L)
        }

        const val WARM_UP = 20_000
        const val ROUNDS = 2_000
    }
}
