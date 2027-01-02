@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.orReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * How long a handler's reply waits for a peer that reads nothing, on every engine: as long as the connection's write policy says, whether the
 * peer has finished sending or not. The server reads its limits on a clock the test moves; the 60 s bound only stops a hang.
 */
class ReplyLimitTests {
    private enum class Peer { Finishes, SendsOn }

    private fun aPeerThatReadsNothing(peer: Peer) =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val clock = HandClock()
            val wire = Wire(clock.config().withWritePolicy(Deadline.Within(LIMIT)).leaked())
            // First: a target without sockets says so here, and holds nothing.
            wire.open(leakedConfig())
            // More than the buffers of both ends hold.
            val big = BufferFactory.Default.allocate(BIG.bytes)
            big.position(BIG)
            big.resetForRead()
            val ask = BufferFactory.Default.allocate(TickCodec.HEADER.bytes)
            TickCodec().encode(ask, Tick(), EncodeContext.Empty)
            ask.resetForRead()
            try {
                withTimeout(60.seconds) {
                    val told = CompletableDeferred<End>()
                    val handler =
                        object : TcpFrameHandler<Tick> {
                            override suspend fun onFrame(
                                value: Tick,
                                reply: TcpReply,
                            ) = reply.send(big)

                            override fun onEnd(end: End) {
                                check(told.complete(end)) { "told twice" }
                            }
                        }
                    assertEquals(TcpReceiving.Receiving, wire.served.receiveFrames(TickCodec(), handler = handler))
                    wire.client.write(ask).orReturn { error("not asked: $it") }
                    if (peer == Peer.Finishes) wire.client.closeWrite().orReturn { error("not finished: $it") }
                    while (clock.sleeps.receive().raw != LIMIT.inWholeNanoseconds) Unit
                    assertEquals(false, told.isCompleted, "told before the limit")
                    clock.advance(LIMIT)
                    assertIs<DeadlinePassed>(((told.await() as End.Lost).cause as LossCause.Failed).failure)
                    assertEquals(false, wire.served.life() == TcpConnectionLife.Open, "whether the connection goes on without its reply")
                }
            } finally {
                wire.close()
                ask.freeIfNeeded()
                big.freeIfNeeded()
            }
        }

    @Test
    fun aPeerThatFinishedAndReadsNothing() = aPeerThatReadsNothing(Peer.Finishes)

    @Test
    fun aPeerThatSendsOnAndReadsNothing() = aPeerThatReadsNothing(Peer.SendsOn)

    private companion object {
        val LIMIT = 7.seconds
        const val BIG = 32 * 1024 * 1024
    }
}
