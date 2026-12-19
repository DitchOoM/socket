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
import com.ditchoom.transport.TcpReceiving
import com.ditchoom.transport.receiveFrames
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test

/**
 * A frame callback's echo on the loop costs the loop's thread nothing: reading the chunk, finding and decoding the frame, the
 * callback, queuing the reply and sending it allocate no bytes once warm. Gate: the smallest window of round trips is 0 B on the
 * loop's thread, whose id the first callback records.
 */
class TcpLoopCallbackAllocationTest {
    @Test
    fun anEchoCallbackOnTheLoopAllocatesNothingOnTheLoopThread() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec(WireSize.exact(32.bytes), DecodeCost.Parse)
                val loopThread = AtomicLong(-1L)
                wire.served.receiveFrames(codec) { t: Tick, reply ->
                    loopThread.set(Thread.currentThread().threadId())
                    reply.trySend(t, codec)
                }
                // The client takes the echo with a callback too. A client parked in a suspending read is resumed by the loop's thread
                // whenever client and served connection share one (a host with fewer than 4 CPUs has a single loop), and that resume
                // is the test coroutine's dispatcher allocating a task, not the connection's: the gate measures the connection.
                // Its own codec: a view codec's value is reused, and two loops may decode at once. The wait yields (never blocks): the
                // test's one worker also flushes the client's write.
                val echoed = AtomicLong(0L)
                val clientCodec = TickCodec(WireSize.exact(32.bytes), DecodeCost.Parse)
                val receiving = wire.client.receiveFrames(clientCodec) { _: Tick, _ -> echoed.incrementAndGet() }
                check(receiving == TcpReceiving.Receiving) { "client receive: $receiving" }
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
                val id = loopThread.get()
                var smallest = Long.MAX_VALUE
                repeat(AllocationWindows.WINDOWS) {
                    // The loop's thread allocates while the client's round trips drive it; the client's own bytes are not this thread's.
                    smallest = minOf(smallest, AllocationWindows.bytesOn(id) { repeat(ROUNDS) { roundTrip() } })
                }
                AllocationWindows.assertLoopBytes(
                    0L,
                    smallest,
                    ROUNDS,
                    "bytes the loop thread allocated over $ROUNDS echoes (smallest window)",
                )
            } finally {
                wire.close()
            }
        }

    private companion object {
        const val WARM_UP = 20_000
        const val ROUNDS = 2_000
    }
}
