@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.readText
import com.ditchoom.io.Clocks
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/**
 * Every buffer the record layer took from a factory that frees by hand ([CountingFactory]) is given back, exactly once, whichever
 * way the connection ends and whichever way a read is in flight when it does. The pools are the connection's: they are closed
 * as the socket closes them (`releaseBuffers`), so what is idle in them goes back to the factory too.
 */
class TlsRecordsReleaseTests {
    private class Fixture {
        val factory = CountingFactory()
        val plaintexts = plaintextsOf(factory)
        val partials = plaintextsOf(factory)
        val client: SSLEngine
        val server: SSLEngine

        init {
            client = SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
            server = testServerTlsContext().createSSLEngine()
            client.useClientMode = true
            server.useClientMode = false
            client.enabledProtocols = arrayOf("TLSv1.3")
            handshakeEngines(client, server)
        }

        /** The answers the record layer started (the alert for a record it refused): they take buffers too, so the test ends them before it counts. */
        private val answers = ArrayList<Job>()

        fun records(rawRead: suspend (CiphertextRoom, Duration) -> Int) =
            TlsRecords(
                client,
                rawRead = rawRead,
                rawWrite = { _, _ -> error("nothing is written here") },
                bufferFactory = factory,
                plaintexts = plaintexts,
                ciphertextBytes = 64 * 1024,
                partials = partials,
                clock = Clocks.System.monotonic,
                answerWithin = Duration.INFINITE,
                startAnswer = { send -> answers += CoroutineScope(Dispatchers.IO).launch { runCatching { send() } } },
            )

        /** What the socket does when it ends: the record layer lets go, then the pools. */
        suspend fun end(records: TlsRecords) {
            answers.joinAll()
            records.release()
            plaintexts.close()
            partials.close()
        }

        fun assertAllBack(why: String) {
            assertEquals(0, factory.outstanding, "$why: buffers the factory made and nobody gave back")
            assertEquals(0, factory.doubleFrees, "$why: buffers freed twice")
        }
    }

    /** [pieces] of the wire arrive one per read; a read after them waits until [gate] opens, then the stream ends. */
    private fun Fixture.wireOf(
        pieces: List<ByteArray>,
        gate: CompletableDeferred<Unit>? = null,
        waiting: CompletableDeferred<Unit>? = null,
    ): suspend (CiphertextRoom, Duration) -> Int {
        var next = 0
        return { room, _ ->
            if (next >= pieces.size) {
                waiting?.complete(Unit)
                gate?.await()
                throw TransportException(TransportFailure.Closed.EndOfStream)
            }
            val piece = pieces[next++]
            room.room().byteBuffer.put(ByteBuffer.wrap(piece))
            piece.size
        }
    }

    @Test
    fun aConnectionThatReadAndClosedReturnsEveryBuffer() =
        runBlocking {
            val f = Fixture()
            val records = f.records(f.wireOf(listOf(seal(f.server, "hello"))))
            val bytes = records.unwrap(Duration.INFINITE)
            assertEquals("hello", bytes.readText(bytes.remaining()))
            records.giveBack(bytes)
            f.end(records)
            f.assertAllBack("a clean read, then the close")
        }

    @Test
    fun aRecordThatFailedItsCheckReturnsEveryBuffer() =
        runBlocking {
            val f = Fixture()
            val wire = seal(f.server, "hello")
            wire[wire.size - 1] = (wire[wire.size - 1] + 1).toByte()
            val records = f.records(f.wireOf(listOf(wire)))
            assertFailsWith<TransportException> { records.unwrap(Duration.INFINITE) }
            f.end(records)
            f.assertAllBack("a record that failed its check")
        }

    @Test
    fun aStreamThatEndedMidRecordReturnsEveryBuffer() =
        runBlocking {
            val f = Fixture()
            val wire = seal(f.server, "a record that is cut")
            val records = f.records(f.wireOf(listOf(wire.copyOf(10))))
            assertFailsWithFailure<TransportFailure.Closed> { records.unwrap(Duration.INFINITE) }
            f.end(records)
            f.assertAllBack("the stream ended in the middle of a record")
        }

    /** The close finds a read waiting for the rest of a record: the part it holds goes back when the read ends, not never. */
    @Test
    fun aCloseWhileAReadWaitsForTheRestOfARecordReturnsThePartItHolds() =
        runBlocking {
            val f = Fixture()
            val wire = seal(f.server, "a record that is cut")
            val gate = CompletableDeferred<Unit>()
            val waiting = CompletableDeferred<Unit>()
            val records = f.records(f.wireOf(listOf(wire.copyOf(10)), gate, waiting))
            val reading = async { runCatching { records.unwrap(Duration.INFINITE) } }
            waiting.await()
            f.end(records)
            gate.complete(Unit)
            assertEquals(true, reading.await().isFailure)
            f.assertAllBack("a close while a read waited for the rest of a record")
        }

    @Test
    fun aConnectionClosedBeforeAnyReadHoldsNothing() =
        runBlocking {
            val f = Fixture()
            val records = f.records(f.wireOf(emptyList()))
            f.end(records)
            f.assertAllBack("closed before a read")
        }
}
