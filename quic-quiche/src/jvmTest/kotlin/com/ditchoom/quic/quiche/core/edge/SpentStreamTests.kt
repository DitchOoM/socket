package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.testkit.isPeerFinished
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A stream whose two sides both finished is spent: the connection lets its entry go, so its stream table holds the live
 * streams only and does not grow (and allocate its growth on whichever thread opens the next stream) with every stream a
 * connection ever opened. A read of a spent stream still answers its end.
 */
class SpentStreamTests {
    @Test
    fun streamsFinishedBothWaysLeaveTheTableAndAReadAfterTheEndStillAnswersIt() =
        recordedBlocking {
            skipOnMissingNativeLib(SpentStreamTests::class) {
                CoreQuicAllocationTests().withClosingEchoServer { port ->
                    val client = connectCore(realClock, port, factory = leakedMemory(), loops = realClock.loops)
                    val payload = BufferFactory.Default.allocate(PAYLOAD.bytes).apply { repeat(PAYLOAD) { writeByte(1) } }
                    repeat(STREAMS) {
                        val stream = client.connection.openStream()
                        payload.resetForRead()
                        stream.writeAvailable(payload, 10.seconds)
                        val back = stream.read(10.seconds)
                        val backBytes = back.bufferOrNull() ?: fail("no echo: $back")
                        backBytes.freeIfNeeded()
                        (stream as OwnedHalfCloseable).finishWriting()
                        if (!stream.read(10.seconds).isPeerFinished()) fail("the echo did not end")
                        assertTrue(stream.read(10.seconds).isPeerFinished(), "a read after the end")
                    }
                    val live = LiveProbe()
                    client.conn.submit(live, CallerPlace.HandToLoop)
                    val count = live.count.get(10, TimeUnit.SECONDS)
                    assertTrue(count <= 1, "$count of $STREAMS finished streams still hold an entry")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * The public shape: `writeAndFinish`, then scoped reads to the peer's FIN. A read that parked once and later met the
     * FIN while parked again is spent too.
     */
    @Test
    fun publicStreamsWrittenAndFinishedThenReadToTheirEndLeaveTheTable() =
        recordedBlocking {
            skipOnMissingNativeLib(SpentStreamTests::class) {
                CoreQuicAllocationTests().withClosingEchoServer { port ->
                    val client = connectCore(realClock, port, factory = leakedMemory(), loops = realClock.loops)
                    val connection = client.connection.public()
                    val payload = BufferFactory.Default.allocate(PAYLOAD.bytes).apply { repeat(PAYLOAD) { writeByte(1) } }
                    repeat(STREAMS) {
                        val (send, receive) = connection.open().getOrElse { fail("not opened: $it") }
                        payload.resetForRead()
                        if (send.seam.write(payload, SendEnd.Finish) !== StreamWrite.Written) fail("the request was not written")
                        while (true) {
                            when (val read = receive.seam.read { it.position(it.limit()) }.fold({ Unit }, { it })) {
                                is ScopedRead.End.PeerFinished -> break
                                is Unit -> Unit
                                else -> fail("the echo ended with $read")
                            }
                        }
                    }
                    val live = LiveProbe()
                    client.conn.submit(live, CallerPlace.HandToLoop)
                    val count = live.count.get(10, TimeUnit.SECONDS)
                    assertTrue(count <= 1, "$count of $STREAMS finished streams still hold an entry")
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
        const val STREAMS = 64
        const val PAYLOAD = 32
    }
}
