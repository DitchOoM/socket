package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Unidirectional streams over a real loopback socket, on every platform: the client's send-only stream reaches the
 * server as receive-only with its bytes and FIN, and the server answers on a send-only stream of its own.
 */
class CoreUniStreamTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun eachSideSendsOnASendOnlyStreamThatThePeerReceivesAsReceiveOnly() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { connection ->
                val request = assertIs<IncomingStream.ReceiveOnly>(connection.halves.accept()).receive
                val got = readToEnd(request)
                val reply = connection.halves.openSendOnly()
                sendAll(reply, got)
                awaitCancellation()
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = acceptingClientOptions)
                val request = client.connection.halves.openSendOnly()
                assertEquals(2L, request.id.id, "the client's first unidirectional stream")
                sendAll(request, payload())
                val reply = assertIs<IncomingStream.ReceiveOnly>(client.connection.halves.accept()).receive
                assertEquals(3L, reply.id.id, "the server's first unidirectional stream")
                assertContentEquals(payload(), readToEnd(reply))
                client.connection.close(QuicError.NoError)
            }
        }

    private suspend fun sendAll(
        send: SendHalf,
        bytes: ByteArray,
    ) {
        val source = BufferFactory.deterministic().allocate(bytes.size.bytes)
        source.writeBytes(bytes)
        source.resetForRead()
        val writes = OwnedWrites(send)
        writes.write(source, 10.seconds)
        writes.finish()
    }

    private suspend fun readToEnd(receive: ReceiveHalf): ByteArray {
        val out = ArrayList<Byte>()
        val reads = OwnedReads(receive)
        while (true) {
            when (val r = reads.read(10.seconds).bufferOrNull()) {
                is ReadBuffer -> {
                    while (r.remaining() > 0) out += r.readByte()
                    r.freeIfNeeded()
                }
                else -> return out.toByteArray()
            }
        }
    }

    private fun payload() = ByteArray(PAYLOAD) { it.toByte() }

    private companion object {
        const val PAYLOAD = 5_000
    }
}
