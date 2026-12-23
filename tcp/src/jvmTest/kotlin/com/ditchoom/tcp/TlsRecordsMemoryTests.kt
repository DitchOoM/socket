@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.readText
import com.ditchoom.io.Clocks
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import com.ditchoom.buffer.bytes as byteCount

/**
 * What [TlsRecords] holds between reads: nothing while it waits for the peer, and while it waits for the rest of a record only
 * the part that came, in the partials' pool, never in the plaintext pool whose buffers are a read's (64 KiB). The buffers a
 * source has out are counted by taking as many as it ever allocated: each one still out costs a fresh allocation.
 */
class TlsRecordsMemoryTests {
    private val engines =
        listOf("JSSE" to { SSLContext.getInstance("TLS") }, "Conscrypt" to { SSLContext.getInstance("TLS", Conscrypt.newProvider()) })

    private fun everyEngine(block: (where: String, client: SSLEngine, server: SSLEngine) -> Unit) {
        for ((name, context) in engines) {
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                val client = context().apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
                val server = testServerTlsContext().createSSLEngine()
                client.useClientMode = true
                server.useClientMode = false
                client.enabledProtocols = arrayOf(version)
                handshakeEngines(client, server)
                block("$name $version", client, server)
            }
        }
    }

    /**
     * [wire] arriving in [pieces] (cut where [cuts] say), each read first asking [beforeRoom] what the connection holds while
     * it waits. Returns the text of the first record.
     */
    private fun readCut(
        client: SSLEngine,
        wire: ByteArray,
        cuts: List<Int>,
        plaintexts: ReadBufferSource,
        partials: ReadBufferSource,
        waiting: (read: Int) -> Unit,
    ): String {
        val bounds = listOf(0) + cuts + wire.size
        var read = 0
        val records =
            TlsRecords(
                client,
                rawRead = { room, _ ->
                    waiting(read)
                    if (read + 1 >= bounds.size) throw TransportException(TransportFailure.Closed.EndOfStream)
                    val piece = ByteBuffer.wrap(wire, bounds[read], bounds[read + 1] - bounds[read])
                    read++
                    room.room().byteBuffer.put(piece)
                    piece.capacity().let { bounds[read] - bounds[read - 1] }
                },
                rawWrite = { _, _ -> error("nothing is written here") },
                bufferFactory = BufferFactory.Default,
                plaintexts = plaintexts,
                ciphertextBytes = 64 * 1024,
                partials = partials,
                clock = Clocks.System.monotonic,
                answerWithin = Duration.INFINITE,
            )
        return runBlocking {
            val bytes = records.unwrap(Duration.INFINITE)
            val text = bytes.readText(bytes.remaining())
            records.giveBack(bytes)
            // Idle after its echo: the read that waits for the next bytes holds nothing in either pool.
            assertFailsWithFailure<TransportFailure.Closed> { records.unwrap(Duration.INFINITE) }
            assertEquals(0, plaintexts.out(), "plaintext buffers out once the connection is idle")
            assertEquals(0, partials.out(), "partial-record buffers out once the connection is idle")
            text
        }
    }

    @Test
    fun anIdleConnectionHoldsNoBufferWhileItWaitsForBytes() =
        everyEngine { where, client, server ->
            val plaintexts = plaintextsOf(BufferFactory.Default)
            val partials = plaintextsOf(BufferFactory.Default)
            val wire = seal(server, "hello")
            val text =
                readCut(client, wire, emptyList(), plaintexts, partials) { read ->
                    assertEquals(0, plaintexts.out(), "$where: plaintext buffers out while waiting, read $read")
                    assertEquals(0, partials.out(), "$where: partial buffers out while waiting, read $read")
                }
            assertEquals("hello", text, where)
        }

    @Test
    fun aRecordSplitAtEveryOffsetDecryptsAndWhileItWaitsOnlyItsPartIsKept() =
        everyEngine { where, client, server ->
            val text = "a record that arrives in two pieces"
            val wire = seal(server, text)
            // The engine numbers records: one engine opens each of these once, so a split gets its own engine pair.
            check(wire.size > 8)
            for (offset in 1 until wire.size) {
                val plaintexts = plaintextsOf(BufferFactory.Default)
                val partials = plaintextsOf(BufferFactory.Default)
                val (c, s) = freshPair(where)
                val got =
                    readCut(c, seal(s, text), listOf(offset), plaintexts, partials) { read ->
                        // Waiting for the first piece holds nothing; for the second, the part that came and no plaintext room.
                        assertEquals(0, plaintexts.out(), "$where @$offset: plaintext buffers out while waiting, read $read")
                        assertEquals(if (read == 1) 1 else 0, partials.out(), "$where @$offset: partial buffers out, read $read")
                    }
                assertEquals(text, got, "$where @$offset")
            }
        }

    @Test
    fun aRecordOfSixteenKiBSplitAcrossReadsDecrypts() =
        everyEngine { where, _, _ ->
            val text = "x".repeat(16_000)
            for (offset in listOf(1, 3, 4, 5, 6, 100, 8_000, 15_990, 16_000, 16_020)) {
                val plaintexts = plaintextsOf(BufferFactory.Default)
                val partials = plaintextsOf(BufferFactory.Default)
                val (c, s) = freshPair(where)
                val wire = seal(s, text)
                if (offset >= wire.size) continue
                val got =
                    readCut(c, wire, listOf(offset), plaintexts, partials) { read ->
                        assertEquals(0, plaintexts.out(), "$where @$offset: plaintext buffers out while waiting, read $read")
                        assertEquals(if (read == 1) 1 else 0, partials.out(), "$where @$offset: partial buffers out, read $read")
                    }
                assertEquals(text, got, "$where @$offset")
            }
        }

    private fun freshPair(where: String): Pair<SSLEngine, SSLEngine> {
        val (name, version) = where.split(" ")
        val context = engines.first { it.first == name }.second
        val client = context().apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
        val server = testServerTlsContext().createSSLEngine()
        client.useClientMode = true
        server.useClientMode = false
        client.enabledProtocols = arrayOf(version)
        handshakeEngines(client, server)
        return client to server
    }
}

/** Buffers this source has lent and not had back: taking as many as it ever allocated makes each one still out a fresh allocation. */
internal fun ReadBufferSource.out(): Int {
    val had = allocated
    val taken = List(had.toInt()) { takeRaw(1.byteCount) }
    val missing = (allocated - had).toInt()
    taken.forEach { giveBackRaw(it) }
    return missing
}
