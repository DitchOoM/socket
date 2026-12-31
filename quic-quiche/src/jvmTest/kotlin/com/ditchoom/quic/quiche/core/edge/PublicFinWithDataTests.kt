package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamSendStep
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The public `writeAndFinish` hands quiche its FIN with its last bytes, on the real loop: the loop drains the send
 * queue the moment bytes are queued, so a FIN asked for after them would reach quiche alone, in a packet of its own.
 * Counted on the client's quiche calls over many small requests: no stream's FIN is offered without bytes.
 */
class PublicFinWithDataTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** One stream send the client asked of quiche: how many bytes it offered and whether with the FIN. */
    private class Offer(
        val stream: Long,
        val bytes: Int,
        val fin: Boolean,
    )

    private class Recording(
        private val inner: QuicheApi,
        private val offers: ConcurrentLinkedQueue<Offer>,
    ) : QuicheApi by inner {
        override fun connStreamSendStep(
            conn: QuicheConn,
            streamId: QuicStreamId,
            buf: Long,
            bufLen: Int,
            fin: Boolean,
        ): StreamSendStep = inner.connStreamSendStep(conn, streamId, buf, bufLen, fin).also { offers += Offer(streamId.id, bufLen, fin) }
    }

    @Test
    fun aWriteAndFinishNeverSendsItsFinAlone() =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(PublicFinWithDataTests::class) {
                    withCoreServer(realClock, onConnection = { core ->
                        core.public().acceptEachStream {
                            val stream = this as QuicStream
                            stream.receive.seam.readEach { }
                            stream.send.closeWrite()
                        }
                    }) { server ->
                        val offers = ConcurrentLinkedQueue<Offer>()
                        val client =
                            connectCore(
                                realClock,
                                server.port,
                                loops = loops,
                                api = Recording(platformQuicheApi(), offers),
                            ).connection.public()
                        val request =
                            BufferFactory.Default.allocate(REQUEST.bytes).apply {
                                repeat(REQUEST) { writeByte(it.toByte()) }
                                resetForRead()
                            }
                        repeat(REQUESTS) {
                            val stream = client.open().getOrElse { fail("not opened: $it") }
                            request.position(0)
                            if (stream.send.seam.write(request, SendEnd.Finish) !== StreamWrite.Written) fail("request $it was not written")
                            stream.receive.seam.readEach { }
                        }
                        val alone = offers.filter { it.fin && it.bytes == 0 }
                        val withBytes = offers.filter { it.fin && it.bytes > 0 }
                        println("[public fin] $REQUESTS requests: FIN with the last bytes ${withBytes.size}, FIN alone ${alone.size}")
                        assertEquals(0, alone.size, "a FIN went alone on streams ${alone.map { it.stream }.take(10)}")
                        assertTrue(withBytes.size >= REQUESTS, "every request's FIN went with its bytes: ${withBytes.size}")
                        client.close()
                    }
                }
            }
        }

    private companion object {
        const val REQUEST = 512
        const val REQUESTS = 200
    }
}
