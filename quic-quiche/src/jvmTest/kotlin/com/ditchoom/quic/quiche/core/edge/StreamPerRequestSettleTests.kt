package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.read
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.write
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.delay
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A stream whose one read took every byte together with the peer's FIN, and which is then dropped with no second read and no
 * close, goes back whole: its read buffer is freed and its stream-table entry leaves, without waiting for more traffic.
 */
class StreamPerRequestSettleTests {
    @Test
    fun aStreamWhoseOnlyReadTookEveryByteAndTheFinGivesBackItsBufferAndItsEntry() =
        recordedBlocking {
            skipOnMissingNativeLib(StreamPerRequestSettleTests::class) {
                CoreQuicAllocationTests().withClosingEchoServer { port ->
                    val client = connectCore(realClock, port, factory = leakedMemory(), loops = realClock.loops)
                    val connection = client.connection.public()
                    val payload = BufferFactory.Default.allocate(PAYLOAD.bytes).apply { repeat(PAYLOAD) { writeByte(1) } }
                    // One echo first: the server's handler has the connection, however late it was accepted, before a stream is timed.
                    val (warmSend, warmReceive) = connection.open().getOrElse { fail("not opened: $it") }
                    payload.position(0)
                    warmSend.write(payload, SendEnd.Finish)
                    while ((warmReceive as CoreReceiveStream).read { skip() }.fold({ true }, { false })) Unit
                    val inboxes = ArrayList<ReadInbox>()
                    repeat(STREAMS) {
                        val (send, receive) = connection.open().getOrElse { fail("not opened: $it") }
                        payload.position(0)
                        send.write(payload, SendEnd.Finish)
                        // The echo and its FIN have both arrived when the read is made, so one read has them together.
                        delay(WAIT_MILLIS)
                        val read = (receive as CoreReceiveStream).read { skip() }
                        if (read.fold({ false }, { end -> end == End.PeerFinished })) fail("the echo's FIN was read without its bytes")
                        inboxes += receive.inbox()
                    }
                    // Nothing more is read, closed or sent on any of them; the connection only gets its next loop pass.
                    delay(SETTLE_MILLIS)
                    val probe = LiveProbe()
                    client.conn.submit(probe, CallerPlace.HandToLoop)
                    val live = probe.count.get(10, TimeUnit.SECONDS)
                    val holding = inboxes.count { it.holdNow() !is ReadHold.Spent && it.holdNow() !is ReadHold.Left }
                    assertTrue(live <= 1, "$live of $STREAMS finished streams still hold an entry")
                    val states = inboxes.map { it.holdNow() }.distinct()
                    assertTrue(holding == 0, "$holding of $STREAMS finished streams still hold their read buffer: $states")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    private class LiveProbe : ConnWork() {
        val count = CompletableFuture<Int>()

        override fun run(inside: Inside) {
            count.complete(inside.streams.liveStreams())
        }

        override fun gone(end: ConnEnd) {
            count.complete(-1)
        }
    }

    private companion object {
        const val STREAMS = 24
        const val PAYLOAD = 64
        const val WAIT_MILLIS = 60L
        const val SETTLE_MILLIS = 200L
    }
}
