package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamReadError
import com.ditchoom.quic.QuicStreamReadException
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The suspend read, layered on the receiver's lent buffer: a deadline that passes, a cancelled read, a second read while
 * one is out, and a read that hands the stream to a receiver part way, each losing no byte, on every platform.
 */
class CoreReadInboxTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** The server echoes what it is told to, once the client asks: each line of [gate] lets one message go. */
    private suspend fun echoOnCue(
        incoming: QuicIncomingStream,
        cue: Channel<Unit>,
    ) {
        val stream = incoming as QuicStream
        stream.receive.seam.readEach { bytes ->
            cue.receive()
            stream.send.seam.write(bytes)
        }
        stream.send.closeWrite()
    }

    @Test
    fun aReadWhoseDeadlinePassesLosesNothingOfWhatComesAfter() =
        recordedBlocking {
            val cue = Channel<Unit>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream { echoOnCue(this, cue) } }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(message(0))))
                assertSame<Any>(
                    ScopedRead.DeadlinePassed,
                    receive.seam.read(Deadline.Within(SHORT)) { fail("no bytes yet") }.fold({ it }, { it }),
                )
                cue.send(Unit)
                assertContentEquals(message(0), readExactly(receive, MESSAGE))
                send.closeWrite()
                assertSame<ScopedRead.NoData>(ScopedRead.End.PeerFinished, receive.seam.readEach { })
                client.close()
            }
        }

    @Test
    fun aCancelledReadLosesNoBytes() =
        recordedBlocking {
            val cue = Channel<Unit>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream { echoOnCue(this, cue) } }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                repeat(ROUNDS) { round ->
                    assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(message(round))))
                    coroutineScope {
                        val parked = launch { receive.seam.read { fail("a cancelled read ran its block") } }
                        delay(1)
                        parked.cancel()
                    }
                    cue.send(Unit)
                    assertContentEquals(message(round), readExactly(receive, MESSAGE), "round $round")
                }
                send.closeWrite()
                assertSame<ScopedRead.NoData>(ScopedRead.End.PeerFinished, receive.seam.readEach { })
                client.close()
            }
        }

    @Test
    fun aSecondReadWhileOneIsOutIsRefusedAndTheFirstGetsTheBytes() =
        recordedBlocking {
            val cue = Channel<Unit>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream { echoOnCue(this, cue) } }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(message(0))))
                coroutineScope {
                    val first = async(start = CoroutineStart.UNDISPATCHED) { readExactly(receive, MESSAGE) }
                    val refused = assertFailsWith<QuicStreamReadException> { receive.seam.read { } }
                    assertSame<QuicStreamReadError>(QuicStreamReadError.ReadInProgress, refused.error)
                    cue.send(Unit)
                    assertContentEquals(message(0), withTimeout(WAIT) { first.await() })
                }
                client.close()
            }
        }

    @Test
    fun aStreamReadThenHandedToAReceiverLosesNoBytes() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    stream.receive.seam.readEach { stream.send.seam.write(it) }
                    stream.send.closeWrite()
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(message(0))))
                assertContentEquals(message(0), readExactly(receive, MESSAGE))
                val rest = Collect()
                assertSame(StreamReceive.Receiving, receive.receive(rest))
                repeat(ROUNDS) { assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(message(it + 1)))) }
                send.closeWrite()
                assertSame<End>(End.PeerFinished, withTimeout(WAIT) { rest.end.await() })
                val expected = (1..ROUNDS).flatMap { message(it).asList() }.toByteArray()
                assertContentEquals(expected, rest.bytes())
                client.close()
            }
        }

    /** The receiver came after reads, and its app stops the stream: it hears nothing more, not the connection's end either. */
    @Test
    fun aReceiverAfterReadsHearsNothingOnceItsAppStopped() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    stream.receive.seam.readEach { stream.send.seam.write(it) }
                }
            }) { server ->
                val client = connect(server.port)
                val stopped = Collect()
                val goesOn = Collect()
                for (receiver in listOf(stopped, goesOn)) {
                    val (send, receive) = client.open().orFail()
                    assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(message(0))))
                    assertContentEquals(message(0), readExactly(receive, MESSAGE))
                    assertSame(StreamReceive.Receiving, receive.receive(receiver))
                    if (receiver === stopped) receive.stop(QuicAppErrorCode(7L))
                }
                client.close()
                // The lane makes both calls in the order the end found the streams: the second is told, so the first would have been.
                withTimeout(WAIT) { goesOn.end.await() }
                assertFalse(stopped.end.isCompleted, "it was stopped by its app")
            }
        }

    @Test
    fun readsAfterTheEndAnswerTheEndAgain() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    stream.receive.seam.readEach { stream.send.seam.write(it) }
                    stream.send.closeWrite()
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(message(0)), SendEnd.Finish))
                assertContentEquals(message(0), readExactly(receive, MESSAGE))
                repeat(
                    3,
                ) { assertSame<Any>(ScopedRead.End.PeerFinished, receive.seam.read { fail("bytes after the end") }.fold({ it }, { it })) }
                client.close()
            }
        }

    private suspend fun connect(port: Int): QuicConnection = connectCore(realClock, port, loops = loops).connection.public()

    private fun <S> Outcome<S, StreamNotOpened>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

    private class Collect : QuicStreamReceiver {
        private val got = ArrayList<Byte>()
        val end = CompletableDeferred<End>()

        override fun onBytes(bytes: ReadBuffer) {
            while (bytes.remaining() > 0) got.add(bytes.readByte())
        }

        override fun onEnd(end: End) {
            this.end.complete(end)
        }

        fun bytes(): ByteArray = got.toByteArray()
    }

    private suspend fun readExactly(
        receive: QuicReceiveStream,
        length: Int,
    ): ByteArray {
        val out = ArrayList<Byte>()
        while (out.size < length) {
            receive
                .seam
                .read { while (it.remaining() > 0) out.add(it.readByte()) }
                .getOrElse { throw AssertionError("the stream ended after ${out.size} B: $it") }
        }
        assertEquals(length, out.size)
        return out.toByteArray()
    }

    private fun fail(why: String): Nothing = throw AssertionError(why)

    private fun message(round: Int) = ByteArray(MESSAGE) { (it * 7 + round).toByte() }

    private fun bytes(content: ByteArray): ReadBuffer =
        BufferPool.io.allocate(content.size.bytes).apply {
            writeBytes(content)
            resetForRead()
        }

    private companion object {
        const val MESSAGE = 1_000
        const val ROUNDS = 50
        val SHORT = 50.milliseconds
        val WAIT = 10.seconds
    }
}
