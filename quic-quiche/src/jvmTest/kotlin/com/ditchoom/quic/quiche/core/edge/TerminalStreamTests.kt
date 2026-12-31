package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Resettable
import com.ditchoom.io.testkit.isPeerReset
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.demux.withCoreStreamServer
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.freeIfData
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A stream reset either way lets its entry go once both directions ended and nothing waits on it: the peer resetting
 * it after reading our side to its end, and our reset of it. A connection
 * whose streams end those ways keeps only its live streams, however many it opened.
 */
class TerminalStreamTests {
    @Test
    fun streamsThePeerResetsLeaveTheTable() =
        withServer(handle = { stream ->
            // An HTTP/3-style cancel of the response: the request is read to its end, the answer is reset.
            while (stream.read(10.seconds) { } is ScopedReadResult.Data<*>) Unit
            (stream as Resettable).reset(PEER_CODE)
        }) { client ->
            repeat(STREAMS) {
                val stream = client.connection.openStream()
                stream.writeAvailableAndFree(payload(), 10.seconds)
                (stream as OwnedHalfCloseable).finishWriting()
                val got = stream.read(10.seconds)
                got.release()
                assertTrue(got.isPeerReset(), "the peer's reset reached the reader: $got")
            }
            assertLiveAtMost(client)
        }

    @Test
    fun streamsWeResetLeaveTheTable() =
        withServer(handle = ::echo) { client ->
            repeat(STREAMS) {
                val stream = client.connection.openStream()
                stream.writeAvailableAndFree(payload(), 10.seconds)
                stream.read(10.seconds).release()
                (stream as Resettable).reset(OUR_CODE)
            }
            assertLiveAtMost(client)
        }

    @Test
    fun streamsClosedWhileThePeerStillWritesDropWhatArrivesAndLeaveTheTable() {
        val failures =
            java.util.concurrent.atomic
                .AtomicInteger()
        val finished =
            java.util.concurrent.atomic
                .AtomicInteger()
        withServer(handle = { stream ->
            try {
                stream.read(10.seconds) { }
                repeat(PEER_WRITES) { stream.writeAvailableAndFree(payload(), 10.seconds) }
                stream.close()
                finished.incrementAndGet()
            } catch (failure: Exception) {
                failures.incrementAndGet()
                throw failure
            }
        }) { client ->
            repeat(STREAMS) {
                val stream = client.connection.openStream()
                stream.writeAvailableAndFree(payload(), 10.seconds)
                (stream as OwnedHalfCloseable).finishWriting()
                // Closed with the peer's answer unread, while the peer is still writing it.
                stream.close()
            }
            assertLiveAtMost(client)
            val giveUp = System.nanoTime() + 10.seconds.inWholeNanoseconds
            while (finished.get() + failures.get() < STREAMS && System.nanoTime() < giveUp) Thread.sleep(20)
            assertTrue(
                failures.get() == 0 && finished.get() == STREAMS,
                "peer writes: ${finished.get()} finished, ${failures.get()} failed of $STREAMS",
            )
        }
    }

    private fun assertLiveAtMost(client: CoreClient) {
        val live = liveOnceSettled(client)
        assertTrue(live <= LIVE_AT_MOST, "$live of $STREAMS ended streams still hold an entry")
    }

    /** The peer's frames for the last streams may still be in flight: the live count once it settles under the bound. */
    private fun liveOnceSettled(client: CoreClient): Int {
        val giveUp = System.nanoTime() + 10.seconds.inWholeNanoseconds
        var live: Int
        while (true) {
            val probe = LiveProbe()
            client.conn.submit(probe, CallerPlace.HandToLoop)
            live = probe.count.get(10, TimeUnit.SECONDS)
            if (live <= LIVE_AT_MOST || System.nanoTime() >= giveUp) return live
            Thread.sleep(20)
        }
    }

    private fun Outcome<ReadBuffer, Failure>.release() {
        freeIfData()
    }

    private fun payload(): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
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

    private fun withServer(
        handle: suspend (QuicByteStream) -> Unit,
        body: suspend CoroutineScope.(CoreClient) -> Unit,
    ) = recordedBlocking {
        skipOnMissingNativeLib(TerminalStreamTests::class) {
            withCoreStreamServer(realClock, onStream = { stream -> runCatching { handle(stream) } }) { server ->
                val client = connectCore(realClock, server.port, factory = leakedMemory(), loops = realClock.loops)
                body(client)
                client.connection.close(QuicError.NoError)
            }
        }
    }

    private companion object {
        const val STREAMS = 40
        const val LIVE_AT_MOST = 2
        const val PAYLOAD = 32
        const val PEER_CODE = 7L
        const val OUR_CODE = 9L
        const val PEER_WRITES = 64

        suspend fun echo(stream: QuicByteStream) {
            while (stream.read(10.seconds) { stream.writeFully(it, 10.seconds) } is ScopedReadResult.Data<*>) Unit
            stream.close()
        }
    }
}
