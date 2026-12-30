package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.testkit.isPeerFinished
import com.ditchoom.io.testkit.isPeerReset
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.HandlerObservation
import com.ditchoom.quic.quiche.core.sched.HandlerSite
import com.ditchoom.quic.quiche.core.sched.PoolLife
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** Stream handlers on a server's pool, end to end over loopback, under both send rules. */
class StreamHandlersTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private val rules = listOf(SendRule.ByLoop, SendRule.InPlace)

    @Test
    fun handlersOnTheWorkersRunOnThePoolAndTheCallReturnsTheEndOnceTheConnectionEnds() =
        recordedBlocking {
            skipOnMissingNativeLib(StreamHandlersTests::class) {
                for (rule in rules) {
                    val threads = ConcurrentHashMap.newKeySet<String>()
                    val handled = CompletableDeferred<StreamsHandled>()
                    withCoreServer(
                        realClock,
                        sends = rule,
                        config =
                            ServerConfig(
                                handlers = HandlerChoice.Workers,
                                clocks = realClock.clocks,
                            ),
                        onConnection = { connection ->
                            handled.complete(
                                connection.acceptEachStream { stream ->
                                    threads.add(Thread.currentThread().name)
                                    echo(stream)
                                },
                            )
                        },
                    ) { server ->
                        val client = connectCore(realClock, server.port, loops = loops)
                        repeat(STREAMS) {
                            val stream = client.connection.openStream()
                            assertContentEquals(PAYLOAD, echoOver(stream, PAYLOAD), "$rule")
                            stream.close()
                        }
                        client.connection.close(QuicError.NoError)
                        assertIs<StreamsHandled.Ended>(withTimeout(10.seconds) { handled.await() }, "$rule")
                    }
                    assertTrue(threads.isNotEmpty() && threads.all { it.startsWith(SERVER_HANDLER_THREAD) }, "$rule: $threads")
                }
            }
        }

    @Test
    fun aSecondCallForTheSameConnectionIsRefusedAsMisuse() =
        recordedBlocking {
            skipOnMissingNativeLib(StreamHandlersTests::class) {
                val second = CompletableDeferred<StreamsHandled>()
                withCoreServer(realClock, onConnection = { connection ->
                    launch(start = CoroutineStart.UNDISPATCHED) { connection.acceptEachStream { echo(it) } }
                    second.complete(connection.acceptEachStream { echo(it) })
                }) { server ->
                    val client = connectCore(realClock, server.port, loops = loops)
                    assertEquals(StreamsHandled.AlreadyHandling, withTimeout(10.seconds) { second.await() })
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aHandlerThatThrowsResetsOnlyItsStreamAndIsReported() =
        recordedBlocking {
            skipOnMissingNativeLib(StreamHandlersTests::class) {
                for (rule in rules) {
                    val seen = CopyOnWriteArrayList<HandlerObservation>()
                    withCoreServer(realClock, sends = rule, onConnection = { connection ->
                        connection.acceptEachStream { stream ->
                            var first = true
                            while (stream.read(10.seconds) { chunk ->
                                    if (first && chunk.get(chunk.position()) == BOOM) throw IllegalStateException()
                                    first = false
                                    stream.writeFully(chunk, 10.seconds)
                                } is ScopedReadResult.Data<*>
                            ) {
                                Unit
                            }
                            stream.close()
                        }
                    }) { server ->
                        server.handlers.observe { seen.add(it) }
                        val client = connectCore(realClock, server.port, loops = loops)
                        val failing = client.connection.openStream()
                        failing.writeAvailableAndFree(bufferOf(byteArrayOf(BOOM, 1, 2)), 10.seconds)
                        val answer = failing.read(10.seconds)
                        assertTrue(answer.isPeerReset(), "$rule: the failed handler's stream is reset")
                        val other = client.connection.openStream()
                        assertContentEquals(PAYLOAD, echoOver(other, PAYLOAD), "$rule: the other streams go on")
                        val failed = assertIs<HandlerObservation.Failed>(seen.single(), "$rule")
                        assertEquals(failing.streamId.id, assertIs<HandlerSite.Stream>(failed.site).stream)
                        assertIs<IllegalStateException>(failed.thrown.throwable)
                        client.connection.close(QuicError.NoError)
                    }
                }
            }
        }

    @Test
    fun anAcceptorThatResumesWhereItIsResumedNeverRunsOnTheServerLoop() =
        recordedBlocking {
            skipOnMissingNativeLib(StreamHandlersTests::class) {
                val server =
                    coreServe(
                        mismatch = MismatchResponse.Fail,
                        bind = loopbackV4(),
                        tls = platformTlsConfig(),
                        options = coreTestOptions.forServer(),
                        factory = leakedMemory(),
                        api = platformQuicheApi(),
                        readPolicy = Deadline.Within(10.seconds),
                        writePolicy = Deadline.Within(10.seconds),
                        stack = testNetStack,
                        config = ServerConfig(clocks = realClock.clocks),
                        clock = realClock,
                    )
                try {
                    val acceptedOn = CompletableDeferred<String>()
                    launch(Dispatchers.Unconfined) {
                        server.accept()
                        acceptedOn.complete(Thread.currentThread().name)
                    }
                    val client = connectCore(realClock, server.port, loops = loops)
                    val thread = withTimeout(10.seconds) { acceptedOn.await() }
                    assertNotEquals(SERVER_THREAD, thread)
                    assertTrue(thread.startsWith(SERVER_HANDLER_THREAD), thread)
                    client.connection.close(QuicError.NoError)
                } finally {
                    server.close()
                }
            }
        }

    @Test
    fun aCallerThatResumesWhereItIsResumedIsNeverResumedOnTheLoopAfterHandleStreams() =
        recordedBlocking {
            skipOnMissingNativeLib(StreamHandlersTests::class) {
                val server = plainServer()
                try {
                    val after = CompletableDeferred<String>()
                    launch(Dispatchers.Unconfined) {
                        val connection = server.accept()
                        connection.acceptEachStream { echo(it) }
                        after.complete(Thread.currentThread().name)
                    }
                    val client = connectCore(realClock, server.port, loops = loops)
                    val stream = client.connection.openStream()
                    assertContentEquals(PAYLOAD, echoOver(stream, PAYLOAD))
                    client.connection.close(QuicError.NoError)
                    val thread = withTimeout(10.seconds) { after.await() }
                    assertNotEquals(SERVER_THREAD, thread, "the code after acceptEachStream ran on the server's loop")
                    assertTrue(thread.startsWith(SERVER_HANDLER_THREAD), thread)
                } finally {
                    server.close()
                }
            }
        }

    @Test
    fun aHandlerThatThrowsAnErrorResetsOnlyItsStreamIsReportedAndTheConnectionGoesOn() =
        recordedBlocking {
            skipOnMissingNativeLib(StreamHandlersTests::class) {
                val seen = CopyOnWriteArrayList<HandlerObservation>()
                val uncaught = CopyOnWriteArrayList<Throwable>()
                val before = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { _, failure -> uncaught.add(failure) }
                try {
                    withCoreServer(realClock, onConnection = { connection ->
                        connection.acceptEachStream { stream ->
                            when (stream.read(10.seconds) { it.get(it.position()) }) {
                                ScopedReadResult.Data(BOOM) -> throw AssertionError()
                                else -> Unit
                            }
                            stream.close()
                        }
                    }) { server ->
                        server.handlers.observe { seen.add(it) }
                        val client = connectCore(realClock, server.port, loops = loops)
                        val failing = client.connection.openStream()
                        failing.writeAvailableAndFree(bufferOf(byteArrayOf(BOOM)), 10.seconds)
                        assertTrue(failing.read(10.seconds).isPeerReset(), "the stream of a handler that threw an Error is reset")
                        assertIs<AssertionError>(assertIs<HandlerObservation.Failed>(seen.single()).thrown.throwable)
                        assertIs<AssertionError>(uncaught.single(), "an Error also reaches the thread's uncaught handler")
                        val other = client.connection.openStream()
                        other.writeAvailableAndFree(bufferOf(byteArrayOf(1)), 10.seconds)
                        assertTrue(other.read(10.seconds).isPeerFinished(), "the connection and its other streams go on")
                        client.connection.close(QuicError.NoError)
                    }
                } finally {
                    Thread.setDefaultUncaughtExceptionHandler(before)
                }
            }
        }

    @Test
    fun aConnectionWhoseHandshakeFailsStartsNoHandlerThread() =
        recordedBlocking {
            skipOnMissingNativeLib(StreamHandlersTests::class) {
                val server = plainServer()
                try {
                    val refused =
                        runCatching {
                            connectCore(
                                realClock,
                                server.port,
                                loops = loops,
                                options = coreTestOptions.withApplicationProtocols(listOf(ApplicationProtocol("other"))),
                            )
                        }
                    assertTrue(refused.isFailure, "a client offering no protocol the server speaks does not connect")
                    assertIs<PoolLife.Unstarted>(server.handlers.life(), "nothing was offered, so the pool did not start")
                    assertEquals(0, server.handlers.liveThreads())
                    val client = connectCore(realClock, server.port, loops = loops)
                    server.accept()
                    assertIs<PoolLife.Running>(server.handlers.life(), "the first offer starts the pool")
                    client.connection.close(QuicError.NoError)
                } finally {
                    server.close()
                }
            }
        }

    private suspend fun plainServer(): CoreServer =
        coreServe(
            mismatch = MismatchResponse.Fail,
            bind = loopbackV4(),
            tls = platformTlsConfig(),
            options = coreTestOptions.forServer(),
            factory = leakedMemory(),
            api = platformQuicheApi(),
            readPolicy = Deadline.Within(10.seconds),
            writePolicy = Deadline.Within(10.seconds),
            stack = testNetStack,
            config = ServerConfig(clocks = realClock.clocks),
            clock = realClock,
        )

    private suspend fun echo(stream: QuicByteStream) {
        while (stream.read(10.seconds) { stream.writeFully(it, 10.seconds) } is ScopedReadResult.Data<*>) Unit
        stream.close()
    }

    private fun bufferOf(bytes: ByteArray) =
        BufferPool.io.allocate(bytes.size.bytes).apply {
            writeBytes(bytes)
            resetForRead()
        }

    private companion object {
        const val STREAMS = 3
        const val BOOM: Byte = 0x42
        val PAYLOAD = ByteArray(256) { it.toByte() }
    }
}
