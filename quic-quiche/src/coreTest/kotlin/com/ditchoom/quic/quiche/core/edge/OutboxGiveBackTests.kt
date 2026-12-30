@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * A stream's send queue keeps its last chunk of copied bytes out of the pool while more may join it, and the chunks quiche
 * has not taken. Whichever way the connection or the stream ends, every chunk goes back to the factory that made it: the
 * rig counts what the client's factory made and what was freed, with one case for each way to end.
 */
class OutboxGiveBackTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /**
     * What the counted factory still holds once the ending is over: nothing when the connection ended, and what the live
     * connection holds when only the stream's send side did, since the connection's own memory goes at its end.
     */
    private sealed interface Stays {
        fun after(connectionHolds: Int): Int

        data object Empty : Stays {
            override fun after(connectionHolds: Int) = 0
        }

        data object TheConnections : Stays {
            override fun after(connectionHolds: Int) = connectionHolds
        }
    }

    private class Ending(
        val connection: QuicConnection,
        val stream: QuicStream,
        val serverSide: CompletableDeferred<CoreConnection>,
    )

    /** A client whose factory counts, on a server that never reads: [queued] queues bytes first; [end] ends it; then every chunk is back. */
    private fun rig(
        queued: suspend (QuicStream) -> Unit,
        within: Duration = 10.seconds,
        stays: Stays = Stays.Empty,
        idle: Duration? = null,
        end: suspend Ending.() -> Unit,
    ) = recordedBlocking {
        val tracked = TrackedFactory()
        val options =
            if (idle ==
                null
            ) {
                coreTestOptions
            } else {
                coreTestOptions.withIdleTimeout((IdleTimeout.After.of(idle) as IdleTimeout.After.Made.Ok).timeout)
            }
        val serverSide = CompletableDeferred<CoreConnection>()
        // The port the counted client's socket is bound to: connections are offered to the server from lanes of their own, so
        // which of two is accepted first is not known, and the counted client's peer is the one whose remote port is this.
        val clientPort = CompletableDeferred<Int>()
        withCoreServer(
            realClock,
            config = ServerConfig(handlers = HandlerChoice.ConnectionLoop, clocks = realClock.clocks),
            onConnection = { core ->
                launch { if (clientPort.await() == core.remoteAddress.port.number) serverSide.complete(core) }
                core.public().acceptEachStream { awaitCancellation() }
            },
        ) { server ->
            withTimeout(60.seconds) {
                // The loop takes its own memory from the factory of the first connection placed on it: not the counted one.
                val first = connectCore(realClock, server.port, loops = loops)
                val client = connectCore(realClock, server.port, loops = loops, factory = tracked, options = options)
                // Closed only now: a port given back earlier could be the counted client's next, and the server would know two by it.
                first.connection.close(QuicError.NoError)
                clientPort.complete(client.socket.localPort)
                val connection = client.connection.public()
                val stream = connection.open().getOrElse { fail("$it") }
                // What the connection itself holds (its ids, socket, address and setup memory) is not the queue's.
                val connectionHolds = tracked.live()
                queued(stream)
                assertTrue(tracked.live() > 0, "the send queue holds a chunk before the end, or this proves nothing")
                Ending(connection, stream, serverSide).end()
                assertTrue(
                    eventually(within = within) { tracked.live() == stays.after(connectionHolds) },
                    "${tracked.live() - stays.after(connectionHolds)} chunk(s) of the send queue never went back",
                )
            }
        }
    }

    /**
     * The stream's window fills while the server reads nothing, the writer is cancelled with its bytes queued, then the server
     * reads: the loop's feed, parked on the window, wakes, takes everything and settles with the queue's last chunk still open.
     * The connection then ends: it is the only thing left to give that chunk back.
     */
    private fun parkedFeedThatSettlesLater(end: suspend QuicConnection.() -> Unit) =
        recordedBlocking {
            val tracked = TrackedFactory()
            val open = CompletableDeferred<Unit>()
            val received = AtomicLong(0L)
            withCoreServer(
                realClock,
                config = ServerConfig(handlers = HandlerChoice.ConnectionLoop, clocks = realClock.clocks),
                onConnection = { core ->
                    core.public().acceptEachStream {
                        open.await()
                        val stream = this as QuicStream
                        while (stream.receive.seam
                                .read(WRITE) {
                                    received.addAndFetch(it.remaining().toLong())
                                    it.position(it.limit())
                                }.fold({ true }, { false })
                        ) {
                            // reads until the stream ends or the connection does
                        }
                    }
                },
            ) { server ->
                withTimeout(60.seconds) {
                    connectCore(realClock, server.port, loops = loops).connection.close(QuicError.NoError)
                    val c = connectCore(realClock, server.port, loops = loops, factory = tracked).connection.public()
                    val s = c.open().getOrElse { fail("$it") }
                    val done = AtomicLong(0L)
                    val writer =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            while (true) {
                                s.send.seam.writeAndFree(bytes(OUTBOX_CAPACITY), policy = WRITE)
                                done.incrementAndFetch()
                            }
                        }
                    // The writer stops making progress once the window is full and the queue holds a full chunk's worth.
                    var seen = -1L
                    var still = 0
                    while (still < 5) {
                        delay(100.milliseconds)
                        val now = done.load()
                        still = if (now == seen) still + 1 else 0
                        seen = now
                    }
                    writer.cancelAndJoin()
                    val wrote = done.load() * OUTBOX_CAPACITY
                    open.complete(Unit)
                    assertTrue(
                        eventually(within = 10.seconds) { received.load() >= wrote },
                        "the server got ${received.load()} of the $wrote bytes the writer's calls returned for",
                    )
                    c.end()
                    assertTrue(eventually(within = 10.seconds) { tracked.live() == 0 }, "${tracked.live()} chunk(s) never went back")
                }
            }
        }

    @Test
    fun aFeedParkedOnTheWindowThatSettlesAfterTheWriterWentThenImmediateClose() = parkedFeedThatSettlesLater { close(Shutdown.Immediate) }

    @Test
    fun aFeedParkedOnTheWindowThatSettlesAfterTheWriterWentThenGracefulClose() = parkedFeedThatSettlesLater { close(Shutdown.Graceful()) }

    private fun bytes(size: Int): PlatformBuffer =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(1) }
            resetForRead()
        }

    /** A little that quiche takes at once, so the queue's last chunk is a copy chunk more bytes may join. */
    private val aLittle: suspend (QuicStream) -> Unit = { it.send.seam.writeAndFree(bytes(64), policy = WRITE) }

    /** More than the peer's window while it reads nothing: the write parks, then its caller is cancelled with chunks queued. */
    private val pastTheRoom: suspend (QuicStream) -> Unit = { stream ->
        coroutineScope {
            val writer =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    while (true) stream.send.seam.writeAndFree(bytes(256 * 1024), policy = WRITE)
                }
            delay(300.milliseconds)
            writer.cancelAndJoin()
        }
    }

    @Test
    fun aLittleThenImmediateClose() = rig(aLittle) { connection.close(Shutdown.Immediate) }

    @Test
    fun aLittleThenGracefulClose() = rig(aLittle) { connection.close(Shutdown.Graceful()) }

    @Test
    fun aLittleThenPeerClose() = rig(aLittle) { serverSide.await().close(QuicError.NoError) }

    @Test
    fun aLittleThenStreamReset() = rig(aLittle, stays = Stays.TheConnections) { stream.send.reset(QuicAppErrorCode(7L)) }

    @Test
    fun aLittleThenLoopStopped() = rig(aLittle) { loops.close() }

    @Test
    fun pastTheRoomCancelledThenImmediateClose() = rig(pastTheRoom) { connection.close(Shutdown.Immediate) }

    @Test
    fun pastTheRoomCancelledThenGracefulClose() =
        // The peer reads nothing, so a graceful close waits its whole limit: the limit is short, what is proved is the give-back after it.
        rig(pastTheRoom) { connection.close(Shutdown.Graceful(300.milliseconds)) }

    @Test
    fun pastTheRoomCancelledThenPeerClose() = rig(pastTheRoom) { serverSide.await().close(QuicError.NoError) }

    @Test
    fun pastTheRoomCancelledThenStreamReset() = rig(pastTheRoom, stays = Stays.TheConnections) { stream.send.reset(QuicAppErrorCode(7L)) }

    @Test
    fun pastTheRoomCancelledThenLoopStopped() = rig(pastTheRoom) { loops.close() }

    @Test
    fun pastTheRoomCancelledThenIdleTimeout() = rig(pastTheRoom, within = 40.seconds, idle = 1.seconds) { }

    private companion object {
        val WRITE = Deadline.Within(20.seconds)
        const val LARGE = 4 * 1024 * 1024
    }
}
