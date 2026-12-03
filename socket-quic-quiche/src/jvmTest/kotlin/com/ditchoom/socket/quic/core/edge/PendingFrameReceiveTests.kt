package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicAbortCodes
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.receive
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Pending: a receive whose stream grows its kept buffer to the caller's bound (A5): a frame larger than one read holds
 * arrives whole, and a broken frame stops the stream with the connection's own code. Run by `pendingTest`, not the gate.
 */
class PendingFrameReceiveTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aFrameLargerThanOneReadHoldsArrivesWholeUnderTheCallersBound() =
        recordedBlocking {
            val large = "z".repeat(LARGE)
            val got = CompletableDeferred<String>()
            withCoreServer(onConnection = { core ->
                core.public().handleStreams { incoming ->
                    got.complete(ValueSendTests.receiveOf(incoming).receive(Framed, BOUND).toString())
                }
            }) { server ->
                val client = connectCore(server.port, loops = loops).connection.public()
                val (send, _) = client.openStream().getOrElse { fail("no stream was opened: $it") }
                send.send(large, Framed, SendEnd.Finish)
                assertEquals("Data($large)", withTimeout(ValueSendTests.WAIT) { got.await() })
                client.close()
            }
        }

    @Test
    fun aBrokenFrameStopsTheStreamWithTheConnectionsOwnCode() =
        recordedBlocking {
            val own = QuicAbortCodes(brokenFrame = CODE)
            withCoreServer(options = coreTestOptions.copy(abortCodes = own), onConnection = { core ->
                core.public().handleStreams { incoming -> ValueSendTests.receiveOf(incoming).receive(Framed, SMALL_BOUND) }
            }) { server ->
                val client = connectCore(server.port, loops = loops).connection.public()
                val (send, _) = client.openStream().getOrElse { fail("no stream was opened: $it") }
                val refused =
                    withTimeout(ValueSendTests.WAIT) {
                        var written: StreamWrite = StreamWrite.Written
                        while (written === StreamWrite.Written) {
                            written = send.write(ValueSendTests.bytes(Framed.bytesOf("y".repeat(SMALL_BOUND))))
                            delay(PAUSE)
                        }
                        written
                    }
                assertEquals<StreamWrite>(StreamWrite.NotWritten.PeerStopped(CODE), refused)
                client.close()
            }
        }

    private companion object {
        const val LARGE = 40_000
        const val BOUND = 1_048_576
        const val SMALL_BOUND = 100
        const val PAUSE = 100L
        val CODE = QuicAppErrorCode(0x77)
    }
}
