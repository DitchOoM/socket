@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.writeFully
import com.ditchoom.io.wroteBytes
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A graceful close with writers on other threads parked mid-write, over a real loopback socket, on every platform: the
 * close returns well inside its limit, the peer receives exactly the bytes accepted before the close point, and every
 * write parked at the close point is refused with [QuicCloseCircumstance.Ended].
 */
class CoreClosePointTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun writersOnOtherThreadsStopAtTheClosePointAndThePeerGetsExactlyWhatWasAccepted() =
        recordedBlocking {
            val received = AtomicLong(0L)
            val reading = AtomicInt(WRITERS)
            // The server reads nothing until the close is asked: each stream's flow window fills, so every writer is
            // parked at the close point. quiche acknowledges what arrives whether or not it is read.
            val closing = CompletableDeferred<Unit>()
            withCoreServer(realClock, options = OPTIONS.forServer(), onConnection = { connection ->
                repeat(WRITERS) {
                    val stream = connection.acceptStream()
                    launch {
                        try {
                            closing.await()
                            while (stream.read(
                                    10.seconds,
                                ) { received.addAndFetch(it.remaining().toLong()) } is ScopedReadResult.Data<*>
                            ) {
                                Unit
                            }
                        } catch (ended: QuicCloseException) {
                            // The connection ended with nothing more held for this stream.
                        } finally {
                            reading.addAndFetch(-1)
                        }
                    }
                }
                awaitCancellation()
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = OPTIONS)
                val streams = List(WRITERS) { client.connection.openCounted() }
                for (stream in streams) {
                    stream.bytes.writeFully(
                        BufferFactory
                            .deterministic()
                            .allocate(1.bytes)
                            .apply { writeByte(1) }
                            .also { it.resetForRead() },
                        10.seconds,
                    )
                }
                val writers = streams.map { Writer(it) }
                val writing = writers.map { writer -> async(Dispatchers.Default) { writer.writeUntilRefused() } }
                assertTrue(eventually(within = 10.seconds) { allParked(writers) }, "every writer parked on its stream's full window")

                closing.complete(Unit)
                val outcome = client.connection.close(CloseChoice.Graceful(LIMIT.inWholeNanoseconds, DrainUntil.Acknowledged))
                val written = writing.map { it.await() }

                // Drained, not the limit expiring: the close ended by the peer's acknowledgement of everything accepted.
                assertSame(CloseOutcome.Drained, outcome, "everything accepted before the close point was acknowledged")
                for (writer in written) {
                    assertEquals<QuicCloseCircumstance>(QuicCloseCircumstance.Ended, writer.refusal, "a write parked at the close point")
                }
                assertTrue(written.all { it.accepted > 0 }, "every writer wrote before the close")
                assertTrue(eventually(within = 10.seconds) { reading.load() == 0 }, "the server read every stream to its end")
                val taken = streams.sumOf { it.writes.queued() }
                assertEquals(taken, received.load(), "the peer received exactly the bytes taken before the close point")
            }
        }

    /** What one writer had written when its write was refused. */
    private class Written(
        val accepted: Long,
        val refusal: QuicCloseCircumstance,
    )

    /** Writes one stream in a loop until a write is refused; any thread reads whether it is inside a write, and how far it got. */
    private class Writer(
        private val stream: CountedStream,
    ) {
        val inWrite = AtomicInt(0)
        val accepted = AtomicLong(0L)

        /** Whether it waits inside a write: quiche took the stream's whole window, and bytes wait in the queue behind it. */
        fun parked(): Boolean = inWrite.load() == 1 && stream.writes.handedOver() == WINDOW && stream.writes.queued() > WINDOW

        suspend fun writeUntilRefused(): Written {
            val chunk = BufferPool.io.allocate(CHUNK.bytes)
            try {
                while (true) {
                    chunk.position(0)
                    chunk.setLimit(CHUNK)
                    inWrite.store(1)
                    try {
                        accepted.addAndFetch(
                            stream.bytes
                                .writeAvailable(chunk, 10.seconds)
                                .wroteBytes()
                                .toLong(),
                        )
                    } catch (refused: QuicCloseException) {
                        return Written(accepted.load(), refused.circumstance)
                    } finally {
                        inWrite.store(0)
                    }
                }
            } finally {
                chunk.freeNativeMemory()
            }
        }
    }

    private fun allParked(writers: List<Writer>): Boolean = writers.all { it.parked() }

    private companion object {
        const val WRITERS = 4
        const val CHUNK = 16 * 1024
        const val WINDOW = 256L * 1024
        val LIMIT = 10.seconds
        val OPTIONS =
            coreTestOptions.withFlowControl(
                FlowControl.Default
                    .withInitialMaxStreamDataBidiLocal(
                        WINDOW.bytes,
                    ).withInitialMaxStreamDataBidiRemote(WINDOW.bytes),
            )
    }
}
