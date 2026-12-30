package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quicError
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.echoStream
import com.ditchoom.quic.quiche.core.demux.withCoreStreamServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** The public stream and connection API on the run-to-completion core, against today's server over a real socket. */
class CoreEdgeTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    @Test
    fun smallAndLargeEchoesAreByteExact() =
        withCoreClient { connection ->
            for (size in listOf(1, 1_200, 1 shl 20)) {
                val payload = Random(size).nextBytes(size)
                assertContentEquals(payload, echo(connection.openStream(), payload), "echo of $size bytes")
            }
        }

    @Test
    fun eightConcurrentStreamsEachEchoTheirOwnBytes() =
        withCoreClient { connection ->
            val payloads = List(8) { Random(it).nextBytes(64 * 1024) }
            val echoed = payloads.map { payload -> async { echo(connection.openStream(), payload) } }.awaitAll()
            payloads.zip(echoed).forEachIndexed { i, (sent, back) -> assertContentEquals(sent, back, "stream $i") }
        }

    @Test
    fun aReadPastItsDeadlineRaisesTheSameTimeoutAs4x() =
        withCoreClient(serverHolds = true) { connection ->
            val stream = connection.openStream()
            stream.writeFully(bytes(byteArrayOf(1)), 5.seconds)
            assertFailsWith<TimeoutCancellationException> { stream.read(200.milliseconds) }
        }

    @Test
    fun aCancelledReadLeavesTheStreamUsable() =
        withCoreClient { connection ->
            val stream = connection.openStream()
            val pending = launch { stream.read(10.seconds) }
            delay(100.milliseconds)
            pending.cancel()
            pending.join()
            val payload = Random(3).nextBytes(4_000)
            assertContentEquals(payload, echo(stream, payload), "echo after a cancelled read")
        }

    @Test
    fun closeReportsALocalGracefulClose() =
        withCoreClient(closeAtEnd = false) { connection ->
            connection.close(QuicError.NoError)
            assertEquals<QuicConnectionEnd>(
                QuicConnectionEnd.Closed.ByUs.App(QuicError.NoError),
                assertIs<ConnectionPhase.Closed>(connection.state.value).end,
            )
        }

    @Test
    fun aReadOnAClosedStreamRaisesAStreamClosedExceptionForTheReadSide() =
        withCoreClient { connection ->
            val stream = connection.openStream()
            stream.close()
            val failure = assertFailsWith<QuicStreamClosedException> { stream.read(1.seconds) { } }
            assertEquals(QuicStreamSide.Read, failure.side)
            assertEquals(stream.streamId.id, failure.streamId)
        }

    @Test
    fun aWriteOnAClosedOrFinishedStreamRaisesAStreamClosedExceptionForTheWriteSide() =
        withCoreClient { connection ->
            val closed = connection.openStream()
            closed.close()
            val afterClose = assertFailsWith<QuicStreamClosedException> { closed.writeFully(bytes(byteArrayOf(1)), 1.seconds) }
            assertEquals(QuicStreamSide.Write, afterClose.side)
            assertEquals(closed.streamId.id, afterClose.streamId)

            val finished = connection.openStream()
            finished.finishWriting()
            val afterFinish = assertFailsWith<QuicStreamClosedException> { finished.writeFully(bytes(byteArrayOf(1)), 1.seconds) }
            assertEquals(QuicStreamSide.Write, afterFinish.side)
        }

    @Test
    fun aHandshakeTheClientRejectsRaisesTheHandshakeFailedCircumstanceWithTheCloseReason() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreEdgeTests::class) {
                withCoreStreamServer(realClock, options = options.forServer(), onStream = {}) { server ->
                    val failure =
                        assertFailsWith<QuicCloseException> {
                            withContext(Dispatchers.IO) {
                                coreConnect(
                                    mismatch = MismatchResponse.Fail,
                                    host = Host("127.0.0.1"),
                                    port = server.port,
                                    identity = Host("localhost"),
                                    options = options.withCertificateCheck(QuicCertificateCheck.Required.Default),
                                    factory = BufferFactory.Default,
                                    api = loadQuicheApi(),
                                    deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                                    readPolicy = Deadline.Within(10.seconds),
                                    writePolicy = Deadline.Within(10.seconds),
                                    loops = realClock.loops,
                                )
                            }
                        }
                    assertEquals(QuicCloseCircumstance.HandshakeFailed, failure.circumstance)
                    assertTrue(
                        failure.end !is QuicConnectionEnd.Closed || failure.quicError !is QuicError.NoError,
                        "the end says why: ${failure.end}",
                    )
                }
            }
        }

    private suspend fun echo(
        stream: QuicByteStream,
        payload: ByteArray,
    ): ByteArray {
        val received = ByteArrayOutputStream()
        coroutineScopeOf {
            val reader =
                async {
                    while (received.size() < payload.size) {
                        if (stream.read(10.seconds) { received.write(it.readByteArray(it.remaining())) } !is ScopedReadResult.Data<*>) break
                    }
                }
            stream.writeFully(bytes(payload), 10.seconds)
            reader.await()
        }
        return received.toByteArray()
    }

    private fun withCoreClient(
        serverHolds: Boolean = false,
        closeAtEnd: Boolean = true,
        body: suspend kotlinx.coroutines.CoroutineScope.(CoreConnection) -> Unit,
    ) = recordedBlocking {
        skipOnMissingNativeLib(CoreEdgeTests::class) {
            val release = CompletableDeferred<Unit>()
            val serve: suspend (QuicByteStream) -> Unit = { stream ->
                if (serverHolds) release.await()
                echoStream(stream)
            }
            withCoreStreamServer(realClock, options = options.forServer(), onStream = serve) { server ->
                withContext(Dispatchers.IO) {
                    val connection =
                        coreConnect(
                            mismatch = MismatchResponse.Fail,
                            host = Host("127.0.0.1"),
                            port = server.port,
                            identity = Host("localhost"),
                            options = options,
                            factory = BufferFactory.Default,
                            api = loadQuicheApi(),
                            deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                            readPolicy = Deadline.Within(10.seconds),
                            writePolicy = Deadline.Within(10.seconds),
                            loops = realClock.loops,
                        ).connection
                    try {
                        body(connection)
                    } finally {
                        release.complete(Unit)
                        if (closeAtEnd) connection.close(QuicError.NoError)
                    }
                }
            }
        }
    }

    private fun bytes(payload: ByteArray) =
        BufferFactory.Default.allocate(payload.size.bytes).apply {
            writeBytes(payload)
            resetForRead()
        }
}

private suspend fun <T> coroutineScopeOf(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T =
    kotlinx.coroutines.coroutineScope(block)
