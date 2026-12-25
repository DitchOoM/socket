@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * A message of two pieces is in its turn, its first piece waiting on the wire, when a record of the peer's is refused. What the writer is
 * told for the second piece, which the engine can seal no more (all it has left to send is its alert), is the refusal's cause, the one the
 * reads fail with: not that our write side is finished, which says nothing of why. The first piece was sealed and sent before the alert, so
 * it is the peer's, and its count stands.
 */
class TlsRecordsWriteBesideRefusalTests {
    private fun scenario(version: String) {
        val client =
            SSLContext
                .getInstance("TLS")
                .apply { init(null, arrayOf(TrustAll), null) }
                .createSSLEngine("localhost", 443)
                .apply {
                    useClientMode = true
                    enabledProtocols = arrayOf(version)
                }
        val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
        handshakeEngines(client, server)
        val bad = seal(server, "a record that will not open").also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        val inFirstWrite = CompletableDeferred<Unit>()
        val firstGoes = CompletableDeferred<Unit>()
        val refusalMarked = CompletableDeferred<Unit>()
        var writes = 0
        val records =
            TlsRecords(
                client,
                rawRead = { room, _ ->
                    val into = room.room()
                    into.byteBuffer.put(bad)
                    bad.size
                },
                rawWrite = { sealed, _ ->
                    if (writes++ == 0) {
                        inFirstWrite.complete(Unit)
                        firstGoes.await()
                    }
                    val sent = sealed.byteBuffer.remaining()
                    sealed.byteBuffer.position(sealed.byteBuffer.limit())
                    sent
                },
                bufferFactory = BufferFactory.managed(),
                plaintexts = plaintextsOf(BufferFactory.managed()),
                ciphertextBytes = RECORD_ROOM,
                clock = HandClock(),
                answerWithin = Duration.INFINITE,
                // Set once the refusal is marked, which is what makes the order forced; the alert is the writer's to send.
                startAnswer = { refusalMarked.complete(Unit) },
            )

        fun piece(text: String): BaseJvmBuffer =
            (BufferFactory.managed().allocate(text.length.bytes) as BaseJvmBuffer).also {
                it.byteBuffer.put(text.toByteArray())
                it.resetForRead()
            }
        runBlocking {
            var first = -1
            var second: Throwable? = null
            val writer =
                launch {
                    records.wrapAll(Duration.INFINITE) { write ->
                        first = write(piece("first piece")).count
                        second = runCatching { write(piece("second piece")) }.exceptionOrNull()
                    }
                }
            inFirstWrite.await()
            val refusal = runCatching { records.unwrap(Duration.INFINITE) }.exceptionOrNull()
            refusalMarked.await()
            assertTrue(refusal is TransportException, "the read: $refusal")
            firstGoes.complete(Unit)
            writer.join()
            assertEquals("first piece".length, first, version)
            val told = second
            assertTrue(told is TransportException, "$version: the second piece's write: $told")
            assertSame(refusal.failure::class, told.failure::class, "$version: the write is told what the read was told")
            assertEquals(refusal.failure.description, told.failure.description, version)
        }
    }

    @Test
    fun aSecondPieceIsToldTheCauseOfTheRefusalUnderTls13() = scenario("TLSv1.3")

    @Test
    fun aSecondPieceIsToldTheCauseOfTheRefusalUnderTls12() = scenario("TLSv1.2")
}
