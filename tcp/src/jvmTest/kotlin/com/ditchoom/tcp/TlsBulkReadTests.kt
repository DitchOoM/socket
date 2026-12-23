@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.Clocks
import com.ditchoom.io.LocalStall
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * A bulk response read through [TlsRecords] to its end, with the client's engine as JSSE (the JVM) and as Conscrypt
 * (Android's engine). Each socket read ends exactly at a record boundary and holds two records whose plaintext does
 * not fit one plaintext buffer, the shape a busy link gives when the server writes whole records.
 *
 * Where the second record overflows, JSSE answers BUFFER_OVERFLOW and consumes nothing. Conscrypt consumes the record, hands over
 * what fits, and keeps the rest of its plaintext inside the engine: the read then holds no ciphertext, but the engine
 * still holds plaintext that only another unwrap call hands over. A read path that calls the engine only when it has
 * ciphertext never asks for it (and spun on its empty buffer). The stream ends after the last record, so a read path
 * that leaves plaintext behind ends short.
 */
class TlsBulkReadTests {
    @Test
    fun aBulkResponseIsReadWholeThroughJsse() = readsWhole(SSLContext.getInstance("TLSv1.3"))

    @Test
    fun aBulkResponseIsReadWholeThroughConscrypt() = readsWhole(SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()))

    @Test
    fun theReadAfterCloseNotifyEndsThroughJsse() = endsAtCloseNotify(SSLContext.getInstance("TLSv1.3"))

    @Test
    fun theReadAfterCloseNotifyEndsThroughConscrypt() = endsAtCloseNotify(SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()))

    /**
     * The last record and the server's close_notify arrive in one read, and the server keeps the connection open (as
     * `openssl s_server` does, waiting for ours). The read after the last record is the end of the stream: the peer said
     * it will send nothing more, so reading the socket again waits forever.
     */
    private fun endsAtCloseNotify(clientContext: SSLContext) =
        runBlocking {
            clientContext.init(null, arrayOf(TrustAll), null)
            val client = clientContext.createSSLEngine("localhost", 443).apply { useClientMode = true }
            val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
            handshake(client, server)
            val record = seal(server, 0)
            server.closeOutbound()
            val closeNotify = ByteBuffer.allocate(server.session.packetBufferSize)
            server.wrap(ByteBuffer.allocate(0), closeNotify)
            closeNotify.flip()
            val last = record + ByteArray(closeNotify.remaining()).also { closeNotify.get(it) }
            var delivered = false
            val records =
                TlsRecords(
                    client,
                    rawRead = { room, _ ->
                        // The room is asked for when bytes are given, as the socket does.
                        val buffer by lazy(LazyThreadSafetyMode.NONE) { room.room() }
                        if (delivered) awaitCancellation()
                        delivered = true
                        buffer.byteBuffer.put(last)
                        last.size
                    },
                    rawWrite = { _, _ -> error("nothing is written here") },
                    bufferFactory = BufferFactory.Default,
                    plaintexts = plaintextsOf(BufferFactory.Default),
                    ciphertextBytes = RECORD_ROOM,
                    clock = Clocks.System.monotonic,
                    answerWithin = Duration.INFINITE,
                )
            withTimeout(READ_BOUND_MS) {
                val last = records.unwrap(Duration.INFINITE)
                assertEquals(HALF, last.remaining(), "the last record")
                records.giveBack(last)
                assertEquals(0, records.unwrap(Duration.INFINITE).remaining(), "the read after close_notify")
            }
        }

    @Test
    fun aLentReadsPlaintextIsNotReusedUntilGivenBackThroughJsse() = lentUntilGivenBack(SSLContext.getInstance("TLSv1.3"))

    @Test
    fun aLentReadsPlaintextIsNotReusedUntilGivenBackThroughConscrypt() =
        lentUntilGivenBack(SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()))

    /**
     * A scoped read's plaintext is a pooled chunk lent to it: no later read writes into it before it is given back, one
     * given back is the next read's (so steady reads allocate none), and a read that fails gives its own back.
     */
    private fun lentUntilGivenBack(clientContext: SSLContext) =
        runBlocking {
            clientContext.init(null, arrayOf(TrustAll), null)
            val client = clientContext.createSSLEngine("localhost", 443).apply { useClientMode = true }
            val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
            handshake(client, server)
            val reads = ArrayDeque(List(LIFETIME_READS) { seal(server, it) })
            val plaintexts = plaintextsOf(BufferFactory.Default)
            val records =
                TlsRecords(
                    client,
                    rawRead = { room, _ ->
                        // The room is asked for when bytes are given, as the socket does.
                        val buffer by lazy(LazyThreadSafetyMode.NONE) { room.room() }
                        val bytes = reads.removeFirstOrNull() ?: throw TransportException(TransportFailure.Closed.EndOfStream)
                        buffer.byteBuffer.put(bytes)
                        bytes.size
                    },
                    rawWrite = { _, _ -> error("nothing is written here") },
                    bufferFactory = BufferFactory.Default,
                    plaintexts = plaintexts,
                    ciphertextBytes = RECORD_ROOM,
                    clock = Clocks.System.monotonic,
                    answerWithin = Duration.INFINITE,
                )
            val held = records.unwrap(Duration.INFINITE) as PlatformBuffer
            val second = records.unwrap(Duration.INFINITE) as PlatformBuffer
            val heldStorage = held.unwrapFully()
            assertTrue(heldStorage !== second.unwrapFully(), "a lent chunk not given back was lent to the next read")
            assertEquals(HALF, held.remaining())
            for (i in 0 until HALF) assertEquals(i.toByte(), held[i], "the held read's byte $i, after the next read")
            records.giveBack(held)
            val allocatedBefore = plaintexts.allocated
            val third = records.unwrap(Duration.INFINITE) as PlatformBuffer
            // The ciphertext room comes from the same pool, so the chunk given back may be the room and not the plaintext:
            // what matters is that the read took the given-back chunk from the pool instead of allocating one.
            assertEquals(allocatedBefore, plaintexts.allocated, "a chunk given back is the next read's: the read allocated none")
            // Only the two chunks the caller still holds are out of the pool: the connection keeps none between reads.
            assertEquals(2, plaintexts.out(), "chunks out with two lent and none kept by the connection")
            for (i in 0 until HALF) assertEquals((2 + i).toByte(), third[i], "the reused buffer holds the third record")
            records.giveBack(second)
            records.giveBack(third)
            assertEquals(0, plaintexts.out(), "chunks out once every lent chunk is given back")
            val made = plaintexts.allocated
            repeat(LIFETIME_READS - 3) { records.unwrap(Duration.INFINITE).let(records::giveBack) }
            assertEquals(made, plaintexts.allocated, "chunks allocated by reads that gave each back")
            assertFailsWithFailure<TransportFailure.Closed.EndUnconfirmed> { records.unwrap(Duration.INFINITE) }
            // Two buffers were in the pool before the failed read took one: both are there again only if it gave its back.
            repeat(2) { plaintexts.takeRaw(client.session.applicationBufferSize.bytes) }
            assertEquals(made, plaintexts.allocated, "buffers allocated, the failed read's included")
        }

    @Test
    fun aReadOpensEveryRecordItsRoomHoldsThroughJsse() = severalRecordsARead(SSLContext.getInstance("TLSv1.3"))

    @Test
    fun aReadOpensEveryRecordItsRoomHoldsThroughConscrypt() =
        severalRecordsARead(SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()))

    /**
     * With room for a socket read's worth of ciphertext ([TransportConfig]'s 64 KiB), one socket read takes several
     * records, and the reads that open them call the socket again only when all are opened: a record-sized buffer read
     * the socket once for every two of these records (here 8 reads; a record cut at the end of the room costs one more).
     */
    private fun severalRecordsARead(clientContext: SSLContext) =
        runBlocking {
            clientContext.init(null, arrayOf(TrustAll), null)
            val client = clientContext.createSSLEngine("localhost", 443).apply { useClientMode = true }
            val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
            handshake(client, server)
            val wire = ByteBuffer.wrap(List(ROOMY_RECORDS) { seal(server, it) }.reduce { a, b -> a + b })
            var socketReads = 0
            val records =
                TlsRecords(
                    client,
                    rawRead = { room, _ ->
                        // The room is asked for when bytes are given, as the socket does.
                        val buffer by lazy(LazyThreadSafetyMode.NONE) { room.room() }
                        if (!wire.hasRemaining()) throw TransportException(TransportFailure.Closed.EndOfStream)
                        socketReads++
                        val into = buffer.byteBuffer
                        val n = minOf(into.remaining(), wire.remaining())
                        into.put(into.position(), wire, wire.position(), n)
                        into.position(into.position() + n)
                        wire.position(wire.position() + n)
                        n
                    },
                    rawWrite = { _, _ -> error("nothing is written here") },
                    bufferFactory = BufferFactory.Default,
                    plaintexts = plaintextsOf(BufferFactory.Default),
                    ciphertextBytes = 64 * 1024,
                    clock = Clocks.System.monotonic,
                    answerWithin = Duration.INFINITE,
                )
            var received = 0
            while (received < ROOMY_RECORDS * HALF) {
                val bytes = records.unwrap(Duration.INFINITE)
                received += bytes.remaining()
                records.giveBack(bytes)
            }
            assertEquals(ROOMY_RECORDS * HALF, received)
            val wireBytes = ROOMY_RECORDS * (HALF + RECORD_OVERHEAD)
            assertTrue(socketReads <= wireBytes / (64 * 1024) + 2, "$socketReads socket reads for $wireBytes B of records")
        }

    @Test
    fun aRecordIsNotLostWhenTheReadEndsInsideTheNextThroughJsse() = endsInsideTheNext(SSLContext.getInstance("TLSv1.3"))

    @Test
    fun aRecordIsNotLostWhenTheReadEndsInsideTheNextThroughConscrypt() =
        endsInsideTheNext(SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()))

    /** A whole record and the start of the next arrive, and the read's deadline passes before the rest does. */
    private fun endsInsideTheNext(clientContext: SSLContext) =
        runBlocking {
            clientContext.init(null, arrayOf(TrustAll), null)
            val client = clientContext.createSSLEngine("localhost", 443).apply { useClientMode = true }
            val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
            handshake(client, server)
            val first = seal(server, 0)
            val second = seal(server, 1)
            val reads = ArrayDeque(listOf(first + second.copyOf(100), ByteArray(0), second.copyOfRange(100, second.size)))
            val records =
                TlsRecords(
                    client,
                    rawRead = { room, _ ->
                        // The room is asked for when bytes are given, as the socket does.
                        val buffer by lazy(LazyThreadSafetyMode.NONE) { room.room() }
                        val bytes = reads.removeFirst()
                        if (bytes.isEmpty()) {
                            throw TransportException(
                                TransportFailure.Timeout.Read(Duration.ZERO, LocalStall.Unsupported),
                            )
                        }
                        buffer.byteBuffer.put(bytes)
                        bytes.size
                    },
                    rawWrite = { _, _ -> error("nothing is written here") },
                    bufferFactory = BufferFactory.Default,
                    plaintexts = plaintextsOf(BufferFactory.Default),
                    ciphertextBytes = RECORD_ROOM,
                    clock = Clocks.System.monotonic,
                    answerWithin = Duration.INFINITE,
                )
            val got = mutableListOf<Byte>()
            while (reads.isNotEmpty()) {
                try {
                    val bytes = records.unwrap(Duration.INFINITE)
                    got += bytes[0]
                    assertEquals(HALF, bytes.remaining())
                    records.giveBack(bytes)
                } catch (thrown: TransportException) {
                    if (thrown.failure !is TransportFailure.Timeout) throw thrown
                }
            }
            assertEquals(listOf<Byte>(0, 1), got, "the first byte of each record read")
        }

    private fun readsWhole(clientContext: SSLContext) {
        clientContext.init(null, arrayOf(TrustAll), null)
        val client = clientContext.createSSLEngine("localhost", 443).apply { useClientMode = true }
        val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
        handshake(client, server)
        // Two records' ciphertext fits one read (a packet buffer). Their plaintext overflows Conscrypt's 16 KiB plaintext
        // buffer; JSSE's is larger (16,676 B), so on JSSE this is a plain bulk read.
        check(2 * (HALF + RECORD_OVERHEAD) <= client.session.packetBufferSize) { "packet ${client.session.packetBufferSize}" }

        val reads = Channel<ByteArray>(Channel.UNLIMITED)
        repeat(PAIRS) { pair -> reads.trySend(seal(server, pair * 2) + seal(server, pair * 2 + 1)) }
        reads.close()

        val received = AtomicReference<Result<ReadToEnd>>()
        // The read loop runs on its own thread: the defect spins without suspending, so only a join can bound it.
        val reader =
            thread(isDaemon = true, name = "tls-bulk-reader") {
                received.set(runCatching { runBlocking { readToEnd(client, reads) } })
            }
        reader.join(READ_BOUND_MS)
        assertFalse(reader.isAlive, "the read path is spinning: it never called the engine for the plaintext it holds")
        val read = received.get().getOrThrow()
        assertEquals(PAIRS * 2 * HALF, read.bytes, "plaintext read before the end of the stream, ${client.javaClass.name}")
        // Each read's plaintext is the caller's to keep, so it is a buffer of its own; the ciphertext buffer is the
        // connection's, reused by every read (one more plaintext buffer for the read that finds the end).
        assertTrue(
            read.buffersAllocated <= read.reads + 2,
            "${read.buffersAllocated} buffers for ${read.reads} reads, ${client.javaClass.name}: a ciphertext buffer per read",
        )
    }

    private class ReadToEnd(
        val bytes: Int,
        val reads: Int,
        val buffersAllocated: Int,
    )

    /** [BufferFactory.Default], counting its allocations. */
    private class CountingFactory : BufferFactory {
        var allocated = 0

        override val allocatesNativeMemory: Boolean get() = BufferFactory.Default.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.allocate(size, byteOrder).also { allocated++ }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.wrap(array, byteOrder)
    }

    private suspend fun readToEnd(
        client: SSLEngine,
        reads: Channel<ByteArray>,
    ): ReadToEnd {
        var head: ByteBuffer? = null
        val factory = CountingFactory()
        val records =
            TlsRecords(
                client,
                rawRead = { room, _ ->
                    // The room is asked for when bytes are given, as the socket does.
                    val buffer by lazy(LazyThreadSafetyMode.NONE) { room.room() }
                    val chunk =
                        head?.takeIf { it.hasRemaining() }
                            ?: reads.receiveCatching().getOrNull()?.let { ByteBuffer.wrap(it).also { b -> head = b } }
                    if (chunk == null) {
                        -1
                    } else {
                        val into = buffer.byteBuffer
                        val n = minOf(into.remaining(), chunk.remaining())
                        into.put(into.position(), chunk, chunk.position(), n)
                        into.position(into.position() + n)
                        chunk.position(chunk.position() + n)
                        n
                    }
                },
                rawWrite = { _, _ -> error("nothing is written here") },
                bufferFactory = factory,
                plaintexts = plaintextsOf(factory),
                ciphertextBytes = RECORD_ROOM,
                clock = Clocks.System.monotonic,
                answerWithin = Duration.INFINITE,
            )
        var received = 0
        var reads = 0
        while (true) {
            val data =
                try {
                    records.unwrap(Duration.INFINITE)
                } catch (thrown: TransportException) {
                    if (thrown.failure !is TransportFailure.Closed.EndUnconfirmed) throw thrown
                    return ReadToEnd(received, reads, factory.allocated)
                }
            received += data.remaining()
            records.giveBack(data)
            reads++
        }
    }

    private fun seal(
        server: SSLEngine,
        n: Int,
    ): ByteArray {
        val out = ByteBuffer.allocate(server.session.packetBufferSize)
        val result = server.wrap(ByteBuffer.wrap(ByteArray(HALF) { (n + it).toByte() }), out)
        check(result.bytesConsumed() == HALF) { "one record per seal: $result" }
        out.flip()
        return ByteArray(out.remaining()).also { out.get(it) }
    }

    private object TrustAll : X509TrustManager {
        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) = Unit

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    private companion object {
        /** Each record's plaintext: two fill more than one 16 KiB plaintext buffer, and their ciphertext fits one read. */
        const val HALF = 8_300

        /** A TLS 1.3 AES-GCM record's header, content type and tag. */
        const val RECORD_OVERHEAD = 22
        const val PAIRS = 32
        const val READ_BOUND_MS = 10_000L
        const val LIFETIME_READS = 16
        const val ROOMY_RECORDS = 15

        /** Both engines' handshake, in memory, to its end on both sides, then the server's tickets opened. */
        fun handshake(
            client: SSLEngine,
            server: SSLEngine,
        ) {
            client.beginHandshake()
            server.beginHandshake()
            val toServer = ByteBuffer.allocate(1 shl 17)
            val toClient = ByteBuffer.allocate(1 shl 17)
            val sink = ByteBuffer.allocate(1 shl 17)

            fun step(
                engine: SSLEngine,
                inbound: ByteBuffer,
                outbound: ByteBuffer,
            ): Boolean {
                var moved = false
                while (true) {
                    when (engine.handshakeStatus!!) {
                        SSLEngineResult.HandshakeStatus.NEED_TASK -> while (true) engine.delegatedTask?.run() ?: break
                        SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                            val r = engine.wrap(ByteBuffer.allocate(0), outbound)
                            moved = moved || r.bytesProduced() > 0
                        }
                        SSLEngineResult.HandshakeStatus.NEED_UNWRAP,
                        SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN,
                        -> {
                            inbound.flip()
                            val r = engine.unwrap(inbound, sink)
                            inbound.compact()
                            sink.clear()
                            if (r.status == SSLEngineResult.Status.BUFFER_UNDERFLOW || r.bytesConsumed() == 0) return moved
                            moved = true
                        }
                        else -> return moved
                    }
                }
            }
            var idle = 0
            while (client.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING ||
                server.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
            ) {
                val moved = step(client, toClient, toServer) or step(server, toServer, toClient)
                check(
                    moved || ++idle < 4,
                ) { "handshake made no progress: client ${client.handshakeStatus}, server ${server.handshakeStatus}" }
            }
            toClient.flip()
            while (toClient.hasRemaining()) {
                client.unwrap(toClient, sink)
                sink.clear()
            }
        }
    }
}

/** A ciphertext buffer of one record: a read takes at most one record's worth, as these tests' shapes need. */
internal const val RECORD_ROOM = 0

/** Plaintext pooled over [factory], each buffer the size the engine asks (no 64 KiB read floor): records overflow it as sized. */
internal fun plaintextsOf(factory: BufferFactory): ReadBufferSource =
    ReadBufferSource(
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withBufferFactory(factory)
                .withIo(IoTuning.Default.withReadBufferSize(1.bytes)),
        ),
    )
