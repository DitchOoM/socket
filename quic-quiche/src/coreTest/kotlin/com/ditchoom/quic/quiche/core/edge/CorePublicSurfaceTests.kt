package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.outcome.End
import com.ditchoom.quic.Gone
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.QuicStreamsAlreadyHandledException
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openSendStream
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The core through its public types, over a real loopback socket on every platform: streams by direction, reads and
 * writes whose every outcome is a value, the handler forms, and the close choice.
 */
class CorePublicSurfaceTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aBlockFormOpenIsEchoedByAHandlerAndBothEndWithValues() =
        recordedBlocking {
            val serverEnd = CompletableDeferred<End>()
            withCoreServer(realClock, onConnection = { core -> serverEnd.complete(core.public().acceptEachStream(::echo)) }) { server ->
                val client = connect(server.port)
                assertEquals(ApplicationProtocol("test"), client.handshake.applicationProtocol)
                val reply =
                    client
                        .openStream {
                            assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(payload()), SendEnd.Finish))
                            assertIs<StreamWrite.Written>(send.seam.writeEnd(), "finishing twice answers the same")
                            collect(receive, ScopedRead.End.PeerFinished)
                        }.orFail()
                assertContentEquals(payload(), reply)
                assertIs<QuicConnectionLife.Open>(client.life())
                assertEquals(ShutdownReport.Clean, client.close())
                assertIs<QuicConnectionEnd.Closed.ByUs.App>(assertIs<QuicConnectionLife.Ended>(client.life()).end)
                assertIs<End.PeerClosed>(
                    withTimeout(WAIT) { serverEnd.await() },
                    "acceptEachStream returns the end",
                )
            }
        }

    @Test
    fun aSendOnlyStreamReachesThePeersHandlerAsAReceiveStream() =
        recordedBlocking {
            val got = CompletableDeferred<ByteArray>()
            val shape = CompletableDeferred<QuicIncomingStream>()
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    shape.complete(this)
                    when (this) {
                        is QuicStream -> Unit
                        is QuicReceiveStream -> got.complete(collect(this, ScopedRead.End.PeerFinished))
                    }
                }
            }) { server ->
                val client = connect(server.port)
                client.openSendStream { assertIs<StreamWrite.Written>(seam.write(bytes(payload()))) }.orFail()
                assertContentEquals(payload(), withTimeout(WAIT) { got.await() }, "the block's return finished the stream")
                assertIs<QuicReceiveStream>(shape.await())
                client.close(Shutdown.Immediate)
            }
        }

    @Test
    fun aPassedReadDeadlineIsAValueAndTheStreamStillReads() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream(::echo) }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                val early = receive.seam.read(Deadline.Within(150.milliseconds)) { it.remaining() }
                assertSame<Any>(ScopedRead.DeadlinePassed, early.fold({ it }, { it }))
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(payload())))
                assertEquals(true, receive.seam.read { it.remaining() }.getOrElse { 0 } > 0, "the stream reads after its deadline passed")
                client.close(Shutdown.Immediate)
            }
        }

    @Test
    fun thePeersResetReachesTheReaderWithItsCode() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    when (this) {
                        is QuicStream -> this.send.reset(QuicAppErrorCode(RESET_CODE))
                        is QuicReceiveStream -> Unit
                    }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(payload())))
                val why = withTimeout(WAIT) { receive.seam.readEach { } }
                assertEquals(QuicAppErrorCode(RESET_CODE), assertIs<ScopedRead.End.PeerReset>(why).code)
                client.close(Shutdown.Immediate)
            }
        }

    @Test
    fun aHandlerThatThrowsResetsItsStreamWithTheApplicationsCodeAndTheConnectionGoesOn() =
        recordedBlocking {
            val codes = QuicAbortCodes.Default.withHandlerFailed(QuicAppErrorCode(HANDLER_CODE))
            withCoreServer(realClock, options = coreTestOptions.withAbortCodes(codes).forServer(), onConnection = { core ->
                core.public().acceptEachStream {
                    when (id.id) {
                        0L -> throw IllegalStateException("the first stream's handler fails")
                        else -> echo(this)
                    }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                send.seam.writeAndFree(bytes(payload()))
                val why = withTimeout(WAIT) { receive.seam.readEach { } }
                assertEquals(QuicAppErrorCode(HANDLER_CODE), assertIs<ScopedRead.End.PeerReset>(why).code)
                val reply =
                    client
                        .openStream {
                            this.send.seam.writeAndFree(bytes(payload()), SendEnd.Finish)
                            collect(this.receive, ScopedRead.End.PeerFinished)
                        }.orFail()
                assertContentEquals(payload(), reply, "the next stream is served")
                client.close(Shutdown.Immediate)
            }
        }

    @Test
    fun thePeersStopReachesTheWriterWithItsCodeAndStays() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    when (this) {
                        is QuicStream -> this.receive.stop(QuicAppErrorCode(STOP_CODE))
                        is QuicReceiveStream -> Unit
                    }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                val stopped =
                    withTimeout(WAIT) {
                        var result = send.seam.writeAndFree(bytes(payload()))
                        while (result is StreamWrite.Written) {
                            delay(10.milliseconds)
                            result = send.seam.writeAndFree(bytes(payload()))
                        }
                        result
                    }
                assertEquals(QuicAppErrorCode(STOP_CODE), assertIs<Gone.PeerStopped>(stopped).code)
                assertSame(stopped, send.seam.writeAndFree(bytes(payload())), "a later write answers the same failure at once")
                assertSame(stopped, send.seam.writeEnd(), "and finish gives it as the verdict")
                client.close(Shutdown.Immediate)
            }
        }

    @Test
    fun aWriteAfterOurFinAnswersFinishedAsAValueAsTrySendDoes() =
        recordedBlocking {
            // The handler reads to our FIN: one that returned at once would stop the stream, racing our finish.
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream(::readToEnd) }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                assertSame(StreamWrite.Written, send.seam.writeAndFree(bytes(payload())))
                assertSame(StreamWrite.Written, send.seam.writeEnd())
                assertSame(Gone.Finished, send.seam.tryWriteValue(bytes(payload())), "the try-send answers a value")
                assertSame(Gone.Finished, send.seam.writeAndFree(bytes(payload())), "so does the write")
                assertSame(Gone.Finished, send.seam.writeAndFree(bytes(payload()), SendEnd.Finish), "and the finishing write")
                assertSame(StreamWrite.Written, send.seam.writeEnd(), "finishing twice is still the same answer")
                client.close(Shutdown.Immediate)
            }
        }

    /**
     * A handler that returns at once stops the stream with [QuicAbortCodes.leftUnread]; a FIN that reaches quiche after
     * that STOP_SENDING is not sent, and finish answers the stop. Forced: the peer stops, then finishes its own
     * direction, and we finish only once we read that FIN, so its STOP_SENDING came in the same packet or before.
     */
    @Test
    fun ourFinAfterThePeersStopAnswersTheStop() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    when (this) {
                        is QuicStream -> this.receive.stop(QuicAbortCodes.Default.leftUnread)
                        is QuicReceiveStream -> Unit
                    }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                assertSame(StreamWrite.Written, send.seam.writeAndFree(bytes(payload())))
                assertEquals(ScopedRead.End.PeerFinished, withTimeout(WAIT) { receive.seam.readEach { } })
                assertEquals(QuicAppErrorCode(0x0L), assertIs<Gone.PeerStopped>(send.seam.writeEnd()).code)
                client.close(Shutdown.Immediate)
            }
        }

    @Test
    fun aConnectionThePeerClosedEndsItsReadsAndWritesWithTheEndAsAValue() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                val connection = core.public()
                // The close comes on the first arrival; what the client's close then reports depends on whether the
                // server's ACKs got there first, so that report is pinned in PeerAbortReportVirtualTests, not here.
                connection.acceptEachStream { connection.abort(QuicError.ApplicationError(CLOSE_CODE)) }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                send.seam.writeAndFree(bytes(payload()))
                val why = withTimeout(WAIT) { receive.seam.readEach { } }
                val end = assertIs<ScopedRead.End.ConnectionEnded>(why).end
                assertEquals(QuicAppErrorCode(CLOSE_CODE), assertIs<QuicConnectionEnd.Closed.ByPeer.App>(end).code)
                val refused = assertIs<Gone.ConnectionEnded>(send.seam.writeAndFree(bytes(payload())))
                assertIs<QuicConnectionEnd.Closed.ByPeer.App>(refused.end)
                assertSame<StreamWrite>(refused, send.seam.writeEnd())
                assertIs<QuicConnectionEnd.Closed.ByPeer.App>(withTimeout(WAIT) { client.awaitQuicEnd() })
                client.close()
                val notOpened = client.open().fold({ throw AssertionError("opened on an ended connection") }, { it })
                // The io open names the end as the io vocabulary does: the peer closed it, with its application code.
                assertEquals(
                    QuicAppErrorCode(CLOSE_CODE),
                    assertIs<End.PeerClosed>(assertIs<StreamNotOpened.ConnectionEnded>(notOpened).end).code,
                )
                var ran = 0
                assertIs<StreamNotOpened.ConnectionEnded>(client.openSendStream { ran++ }.fold({ null }, { it }))
                assertEquals(0, ran, "the block of an open that made no stream does not run")
            }
        }

    @Test
    fun aSecondHandleStreamsIsATypedMisuseWhileTheFirstHandles() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream(::echo) }) { server ->
                val client = connect(server.port)
                val first = CompletableDeferred<End>()
                launch(start = CoroutineStart.UNDISPATCHED) { first.complete(client.acceptEachStream { }) }
                assertFailsWith<QuicStreamsAlreadyHandledException> { client.acceptEachStream { } }
                assertEquals(ShutdownReport.Clean, client.close(Shutdown.Immediate))
                assertIs<End.WeClosed>(withTimeout(WAIT) { first.await() })
            }
        }

    @Test
    fun anOpenWhoseBoundPassesAtThePeersStreamLimitIsAValueAndTheConnectionGoesOn() =
        recordedBlocking {
            val oneStream = coreTestOptions.withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1u)))
            withCoreServer(realClock, options = oneStream.forServer(), onConnection = { core ->
                core.public().acceptEachStream(::echo)
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = coreTestOptions).connection.public()
                val (send, receive) = client.open().orFail()
                val second =
                    client
                        .open(
                            Deadline.Within(200.milliseconds),
                        ).fold({ throw AssertionError("opened past the peer's limit") }, { it })
                assertSame<StreamNotOpened>(StreamNotOpened.DeadlinePassed, second)
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(payload()), SendEnd.Finish))
                assertContentEquals(payload(), collect(receive, ScopedRead.End.PeerFinished), "the open stream is unaffected")
                client.close(Shutdown.Immediate)
            }
        }

    private suspend fun connect(port: Int): QuicConnection = connectCore(realClock, port, loops = loops).connection.public()

    private fun <S> StreamOpen<S>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

    /** Echoes a bidirectional stream until its peer finishes; a receive-only one is read to its end. */
    private suspend fun echo(incoming: QuicIncomingStream) {
        when (incoming) {
            is QuicStream -> incoming.receive.seam.readEach { incoming.send.seam.write(it) }
            is QuicReceiveStream -> incoming.seam.readEach { }
        }
    }

    /** Reads the peer's direction to its end, so the handler's return stops nothing. */
    private suspend fun readToEnd(incoming: QuicIncomingStream) {
        when (incoming) {
            is QuicStream -> incoming.receive.seam.readEach { }
            is QuicReceiveStream -> incoming.seam.readEach { }
        }
    }

    /** Everything [receive] gives until it stops, which must be for [expected]. */
    private suspend fun collect(
        receive: QuicReceiveStream,
        expected: ScopedRead.NoData,
    ): ByteArray {
        val got = ReceivedBytes(PAYLOAD)
        assertEquals(expected, withTimeout(WAIT) { receive.seam.readEach { got.add(it) } })
        return got.toByteArray()
    }

    private fun bytes(content: ByteArray): ReadBuffer =
        BufferFactory.deterministic().allocate(content.size.bytes).apply {
            writeBytes(content)
            resetForRead()
        }

    private fun payload() = ByteArray(PAYLOAD) { it.toByte() }

    private companion object {
        const val PAYLOAD = 5_000
        const val RESET_CODE = 0x33L
        const val HANDLER_CODE = 0x55L
        const val STOP_CODE = 0x42L
        const val CLOSE_CODE = 0x77L
        val WAIT = 10.seconds
    }
}
