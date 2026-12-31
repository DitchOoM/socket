package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.write
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A short stream (a request with its FIN, echoed with its FIN) as a program writes it: the server's handler runs on the
 * loop of its connection, the client reads in place. A read that took the bytes together with the peer's FIN leaves its
 * buffer spent as its block returns, so the next read is answered the end without another turn of the loop; and the
 * operations each end queued for its loop for the one stream are printed (they vary with who found whom inside, so they are
 * not asserted).
 */
@OptIn(InternalIoApi::class)
class StreamFinWithDataTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private class Seen {
        val state = CompletableDeferred<ReadHold>()
        val operations = CompletableDeferred<Long>()
    }

    private fun CoreConnection.queued(): Long = conn.counts.let { it.handedToLoop + it.leftForHolder + it.enteredInPlace }

    @Test
    fun aShortStreamsFinComesWithItsBytesOnBothEndsAndQueuesFewOperations() =
        recordedBlocking {
            val server = Seen()
            val serverOps = CompletableDeferred<Long>()
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    val policy = Deadline.Within(10.seconds)
                    val before = core.queued()
                    var first = true
                    while (true) {
                        val read = stream.receive.read(policy) { stream.send.write(unguarded(), policy).also { skip() } }
                        if (first) {
                            first = false
                            server.state.complete((stream.receive as CoreReceiveStream).inbox().holdNow())
                        }
                        if (read.fold({ false }, { true })) break
                    }
                    serverOps.complete(core.queued() - before)
                }
            }) { listener ->
                val client = connectCore(realClock, listener.port, loops = loops)
                val connection = client.connection.public()
                val (send, receive) = connection.open().getOrElse { error("no stream: $it") }
                val stream = receive as CoreReceiveStream
                val before = client.connection.queued()
                send.write(request(), SendEnd.Finish)
                var got = 0
                var firstState: ReadHold? = null
                var ended: Any? = null
                withTimeout(WAIT) {
                    while (ended == null) {
                        stream
                            .read {
                                got += remaining
                                skip()
                            }.fold({
                                if (firstState ==
                                    null
                                ) {
                                    firstState = stream.inbox().holdNow()
                                }
                            }, { ended = it })
                    }
                }
                val clientOps = client.connection.queued() - before
                assertIs<End.PeerFinished>(ended)
                assertEquals(REQUEST, got)
                assertTrue(firstState is ReadHold.Spent, "the client's buffer after the read of the bytes and the FIN: $firstState")
                println(
                    "[stream fin with data] server: first read left ${withTimeout(
                        WAIT,
                    ) { server.state.await() }}; queued operations server ${withTimeout(
                        WAIT,
                    ) { serverOps.await() }}, client $clientOps; client first read left $firstState",
                )
                assertTrue(
                    withTimeout(WAIT) { server.state.await() } is ReadHold.Spent,
                    "the server's buffer after the read of the bytes and the FIN",
                )
                connection.close()
            }
        }

    private fun request() =
        BufferFactory.deterministic().allocate(REQUEST.bytes).apply {
            repeat(REQUEST) { writeByte(1) }
            resetForRead()
        }

    private companion object {
        const val REQUEST = 64
        val WAIT = 10.seconds
    }
}
