package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.QuicAbortCodes
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicCloseOutcome
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicConnectionLife
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicIncomingStream
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamLimit
import com.ditchoom.socket.quic.QuicStreamsAlreadyHandledException
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamOpen
import com.ditchoom.socket.quic.StreamOpenPolicy
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.read
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.quic.trySend
import com.ditchoom.socket.testkit.flight.recordedBlocking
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

/**
 * The core through its public types, over a real loopback socket on every platform: streams by direction, reads and
 * writes whose every outcome is a value, the handler forms, and the close choice.
 */
class CorePublicSurfaceTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aBlockFormOpenIsEchoedByAHandlerAndBothEndWithValues() =
        recordedBlocking {
            val serverEnd = CompletableDeferred<QuicConnectionEnd>()
            withCoreServer(onConnection = { core -> serverEnd.complete(core.public().handleStreams(::echo)) }) { server ->
                val client = connect(server.port)
                assertEquals(ApplicationProtocol("test"), client.handshake.applicationProtocol)
                val reply =
                    client
                        .openStream { (send, receive) ->
                            assertIs<StreamWrite.Written>(send.seam.write(bytes(payload()), SendEnd.Finish))
                            assertIs<StreamWrite.Written>(send.seam.writeEnd(), "finishing twice answers the same")
                            collect(receive, ScopedRead.End.PeerFinished)
                        }.orFail()
                assertContentEquals(payload(), reply)
                assertIs<QuicConnectionLife.Open>(client.life())
                assertIs<QuicCloseOutcome.Drained>(client.close())
                assertIs<QuicConnectionEnd.ByASide.ByLocal>(assertIs<QuicConnectionLife.Ended>(client.life()).end)
                assertIs<QuicConnectionEnd.ByASide.ByPeerTransport>(
                    withTimeout(WAIT) { serverEnd.await() },
                    "handleStreams returns the end",
                )
            }
        }

    @Test
    fun aSendOnlyStreamReachesThePeersHandlerAsAReceiveStream() =
        recordedBlocking {
            val got = CompletableDeferred<ByteArray>()
            val shape = CompletableDeferred<QuicIncomingStream>()
            withCoreServer(onConnection = { core ->
                core.public().handleStreams { incoming ->
                    shape.complete(incoming)
                    when (incoming) {
                        is QuicStream -> Unit
                        is QuicReceiveStream -> got.complete(collect(incoming, ScopedRead.End.PeerFinished))
                    }
                }
            }) { server ->
                val client = connect(server.port)
                client.openSendStream { send -> assertIs<StreamWrite.Written>(send.seam.write(bytes(payload()))) }.orFail()
                assertContentEquals(payload(), withTimeout(WAIT) { got.await() }, "the block's return finished the stream")
                assertIs<QuicReceiveStream>(shape.await())
                client.close(QuicCloseChoice.Immediate())
            }
        }

    @Test
    fun aPassedReadDeadlineIsAValueAndTheStreamStillReads() =
        recordedBlocking {
            withCoreServer(onConnection = { core -> core.public().handleStreams(::echo) }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.openStream().orFail()
                val early = receive.seam.read(ReadPolicy.Bounded(150.milliseconds)) { it.remaining() }
                assertSame<Any>(ScopedRead.DeadlinePassed, early.fold({ it }, { it }))
                assertIs<StreamWrite.Written>(send.seam.write(bytes(payload())))
                assertEquals(true, receive.seam.read { it.remaining() }.getOrElse { 0 } > 0, "the stream reads after its deadline passed")
                client.close(QuicCloseChoice.Immediate())
            }
        }

    @Test
    fun thePeersResetReachesTheReaderWithItsCode() =
        recordedBlocking {
            withCoreServer(onConnection = { core ->
                core.public().handleStreams { incoming ->
                    when (incoming) {
                        is QuicStream -> incoming.send.reset(QuicAppErrorCode(RESET_CODE))
                        is QuicReceiveStream -> Unit
                    }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.openStream().orFail()
                assertIs<StreamWrite.Written>(send.seam.write(bytes(payload())))
                val why = withTimeout(WAIT) { receive.seam.readEach { } }
                assertEquals(QuicAppErrorCode(RESET_CODE), assertIs<ScopedRead.End.PeerReset>(why).code)
                client.close(QuicCloseChoice.Immediate())
            }
        }

    @Test
    fun aHandlerThatThrowsResetsItsStreamWithTheApplicationsCodeAndTheConnectionGoesOn() =
        recordedBlocking {
            val codes = QuicAbortCodes(handlerFailed = QuicAppErrorCode(HANDLER_CODE))
            withCoreServer(options = coreTestOptions.copy(abortCodes = codes), onConnection = { core ->
                core.public().handleStreams { incoming ->
                    when (incoming.id.id) {
                        0L -> throw IllegalStateException("the first stream's handler fails")
                        else -> echo(incoming)
                    }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.openStream().orFail()
                send.seam.write(bytes(payload()))
                val why = withTimeout(WAIT) { receive.seam.readEach { } }
                assertEquals(QuicAppErrorCode(HANDLER_CODE), assertIs<ScopedRead.End.PeerReset>(why).code)
                val reply =
                    client
                        .openStream { (again, echoed) ->
                            again.seam.write(bytes(payload()), SendEnd.Finish)
                            collect(echoed, ScopedRead.End.PeerFinished)
                        }.orFail()
                assertContentEquals(payload(), reply, "the next stream is served")
                client.close(QuicCloseChoice.Immediate())
            }
        }

    @Test
    fun thePeersStopReachesTheWriterWithItsCodeAndStays() =
        recordedBlocking {
            withCoreServer(onConnection = { core ->
                core.public().handleStreams { incoming ->
                    when (incoming) {
                        is QuicStream -> incoming.receive.stop(QuicAppErrorCode(STOP_CODE))
                        is QuicReceiveStream -> Unit
                    }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.openStream().orFail()
                val stopped =
                    withTimeout(WAIT) {
                        var result = send.seam.write(bytes(payload()))
                        while (result is StreamWrite.Written) {
                            delay(10.milliseconds)
                            result = send.seam.write(bytes(payload()))
                        }
                        result
                    }
                assertEquals(QuicAppErrorCode(STOP_CODE), assertIs<Gone.PeerStopped>(stopped).code)
                assertSame(stopped, send.seam.write(bytes(payload())), "a later write answers the same failure at once")
                assertSame(stopped, send.seam.writeEnd(), "and finish gives it as the verdict")
                client.close(QuicCloseChoice.Immediate())
            }
        }

    @Test
    fun aWriteAfterOurFinAnswersFinishedAsAValueAsTrySendDoes() =
        recordedBlocking {
            // The handler reads to our FIN: one that returned at once would stop the stream, racing our finish.
            withCoreServer(onConnection = { core -> core.public().handleStreams(::readToEnd) }) { server ->
                val client = connect(server.port)
                val (send, _) = client.openStream().orFail()
                assertSame(StreamWrite.Written, send.seam.write(bytes(payload())))
                assertSame(StreamWrite.Written, send.seam.writeEnd())
                assertSame(Gone.Finished, send.seam.tryWriteValue(bytes(payload())), "the try-send answers a value")
                assertSame(Gone.Finished, send.seam.write(bytes(payload())), "so does the write")
                assertSame(Gone.Finished, send.seam.write(bytes(payload()), SendEnd.Finish), "and the finishing write")
                assertSame(StreamWrite.Written, send.seam.writeEnd(), "finishing twice is still the same answer")
                client.close(QuicCloseChoice.Immediate())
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
            withCoreServer(onConnection = { core ->
                core.public().handleStreams { incoming ->
                    when (incoming) {
                        is QuicStream -> incoming.receive.stop(QuicAbortCodes().leftUnread)
                        is QuicReceiveStream -> Unit
                    }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.openStream().orFail()
                assertSame(StreamWrite.Written, send.seam.write(bytes(payload())))
                assertEquals(ScopedRead.End.PeerFinished, withTimeout(WAIT) { receive.seam.readEach { } })
                assertEquals(QuicAppErrorCode(0x0L), assertIs<Gone.PeerStopped>(send.seam.writeEnd()).code)
                client.close(QuicCloseChoice.Immediate())
            }
        }

    @Test
    fun aConnectionThePeerClosedEndsItsReadsAndWritesWithTheEndAsAValue() =
        recordedBlocking {
            withCoreServer(onConnection = { core ->
                val connection = core.public()
                connection.handleStreams { connection.close(QuicCloseChoice.Immediate(QuicError.ApplicationError(CLOSE_CODE))) }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.openStream().orFail()
                send.seam.write(bytes(payload()))
                val why = withTimeout(WAIT) { receive.seam.readEach { } }
                val end = assertIs<ScopedRead.End.ConnectionEnded>(why).end
                assertEquals(QuicAppErrorCode(CLOSE_CODE), assertIs<QuicConnectionEnd.ByASide.ByPeerApplication>(end).code)
                val refused = assertIs<Gone.ConnectionEnded>(send.seam.write(bytes(payload())))
                assertIs<QuicConnectionEnd.ByASide.ByPeerApplication>(refused.end)
                assertSame<StreamWrite>(refused, send.seam.writeEnd())
                assertIs<QuicConnectionEnd.ByASide.ByPeerApplication>(withTimeout(WAIT) { client.awaitEnd() })
                assertIs<QuicCloseOutcome.EndedFirst>(client.close())
                val notOpened = client.openStream().fold({ throw AssertionError("opened on an ended connection") }, { it })
                assertIs<QuicConnectionEnd.ByASide.ByPeerApplication>(assertIs<StreamOpen.NotOpened.ConnectionEnded>(notOpened).end)
                var ran = 0
                assertIs<StreamOpen.NotOpened.ConnectionEnded>(client.openSendStream { ran++ }.fold({ null }, { it }))
                assertEquals(0, ran, "the block of an open that made no stream does not run")
            }
        }

    @Test
    fun aSecondHandleStreamsIsATypedMisuseWhileTheFirstHandles() =
        recordedBlocking {
            withCoreServer(onConnection = { core -> core.public().handleStreams(::echo) }) { server ->
                val client = connect(server.port)
                val first = CompletableDeferred<QuicConnectionEnd>()
                launch(start = CoroutineStart.UNDISPATCHED) { first.complete(client.handleStreams { }) }
                assertFailsWith<QuicStreamsAlreadyHandledException> { client.handleStreams { } }
                assertIs<QuicCloseOutcome.Immediate>(client.close(QuicCloseChoice.Immediate()))
                assertIs<QuicConnectionEnd.ByASide.ByLocal>(withTimeout(WAIT) { first.await() })
            }
        }

    @Test
    fun anOpenWhoseBoundPassesAtThePeersStreamLimitIsAValueAndTheConnectionGoesOn() =
        recordedBlocking {
            val oneStream = coreTestOptions.copy(incomingStreams = IncomingStreams.Accept(bidirectional = QuicStreamLimit(1u)))
            val bounded = coreTestOptions.copy(streamOpenPolicy = StreamOpenPolicy.Bounded(200.milliseconds))
            withCoreServer(options = oneStream, onConnection = { core -> core.public().handleStreams(::echo) }) { server ->
                val client = connectCore(server.port, loops = loops, options = bounded).connection.public()
                val (send, receive) = client.openStream().orFail()
                val second = client.openStream().fold({ throw AssertionError("opened past the peer's limit") }, { it })
                assertSame<StreamOpen.NotOpened>(StreamOpen.NotOpened.DeadlinePassed, second)
                assertIs<StreamWrite.Written>(send.seam.write(bytes(payload()), SendEnd.Finish))
                assertContentEquals(payload(), collect(receive, ScopedRead.End.PeerFinished), "the open stream is unaffected")
                client.close(QuicCloseChoice.Immediate())
            }
        }

    private suspend fun connect(port: Int): QuicConnection = connectCore(port, loops = loops).connection.public()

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
        BufferFactory.network().allocate(content.size).apply {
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
