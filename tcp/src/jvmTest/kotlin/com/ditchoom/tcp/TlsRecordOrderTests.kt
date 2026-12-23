@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Clocks
import com.ditchoom.io.read
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Concurrent callers on one TLS connection, each interleaving FORCED: the client is a real [JvmTlsHandler] and the
 * peer a JSSE server engine, joined in memory ([InMemoryTlsPair]), and one raw write or read yields once at the
 * moment the race needs, on a single-threaded event loop. So every run takes the same interleaving.
 *
 * - Two writers: the first seals record N and is held before sending it; the second seals N+1 and sends it. The
 *   server opens N+1 where it expects N and fails its MAC check (bad_record_mac).
 * - A writer and close_notify: the same, with close_notify as the second record.
 * - Two readers: the first has half a record and is held before reading the rest; the second reads that rest as if
 *   it were a record of its own.
 */
class TlsRecordOrderTests {
    @Test
    fun twoWritersRecordsReachThePeerInTheOrderTheyWereSealed() =
        runRig { pair ->
            pair.holdNextWrite()
            coroutineScope {
                launch { pair.client.wrap(plain("first-writer;"), Duration.INFINITE) }
                launch { pair.client.wrap(plain("second-writer;"), Duration.INFINITE) }
            }
            assertEquals(ServerSaw.Data("first-writer;second-writer;"), pair.serverReads(untilBytes = 27))
        }

    @Test
    fun closeNotifyFollowsARecordSealedBeforeIt() =
        runRig { pair ->
            pair.holdNextWrite()
            coroutineScope {
                launch { pair.client.wrap(plain("last-words"), Duration.INFINITE) }
                launch { pair.client.sendCloseNotify(Duration.INFINITE) }
            }
            assertEquals(ServerSaw.ClosedAfter("last-words"), pair.serverReads(untilBytes = Int.MAX_VALUE))
        }

    @Test
    fun twoReadersEachOpenWholeRecords() =
        runRig { pair ->
            val first = pair.serverRecord("first")
            val second = pair.serverRecord("second")
            pair.deliver(first.copyOfRange(0, first.size / 2))
            pair.deliver(first.copyOfRange(first.size / 2, first.size), holdOnce = true)
            pair.deliver(second)
            val read =
                coroutineScope {
                    val a = async { pair.clientReads() }
                    val b = async { pair.clientReads() }
                    listOf(a.await(), b.await())
                }
            assertEquals(listOf("first", "second"), read)
        }

    private fun runRig(test: suspend (InMemoryTlsPair) -> Unit) =
        runBlocking {
            withTimeout(20.seconds) {
                val pair = InMemoryTlsPair()
                pair.handshake()
                test(pair)
            }
        }

    private fun plain(text: String): BaseJvmBuffer {
        val bytes = text.encodeToByteArray()
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        return buffer.unwrapFully() as BaseJvmBuffer
    }
}

/** What the server engine made of the client's ciphertext. */
internal sealed interface ServerSaw {
    data class Data(
        val text: String,
    ) : ServerSaw

    /** The peer's close_notify, after [text]. */
    data class ClosedAfter(
        val text: String,
    ) : ServerSaw

    /** Opening a record failed: the client's records were out of order or torn. */
    data class Failed(
        val after: String,
        val failure: String,
    ) : ServerSaw
}

/**
 * A client [JvmTlsHandler] and a JSSE server engine joined in memory. No socket: each raw write's bytes reach the
 * server in the order the writes complete, and each raw read takes the next delivered chunk (or the rest of it).
 * [holdNextWrite] and `deliver(holdOnce = true)` make one raw call yield once before it moves bytes.
 */
internal class InMemoryTlsPair(
    clock: com.ditchoom.sansio.Clock = Clocks.System.monotonic,
    engineFor: (SSLEngine) -> SSLEngine = { it },
) {
    private val server: SSLEngine = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
    private val toServer = Channel<ByteArray>(Channel.UNLIMITED)
    private val toClient = Channel<Chunk>(Channel.UNLIMITED)
    private var head: Chunk? = null
    private var holdWrite = false
    private var stalledWrite: CompletableDeferred<Unit>? = null

    /** Completed when a stalled write has reached its stall. */
    val writeStalled = CompletableDeferred<Unit>()
    private val serverIn: ByteBuffer = ByteBuffer.allocate(1 shl 17)

    private class Chunk(
        val bytes: ByteArray,
        var holdOnce: Boolean,
    ) {
        var offset = 0
    }

    val client =
        JvmTlsHandler(
            config = TlsConfig.Insecure,
            side = TlsSide.Client(Host("127.0.0.1"), Port(443)),
            rawRead = { room, _ -> clientRead(room.room()) },
            rawWrite = { buffer, _ -> clientWrite(buffer) },
            clock = clock,
            engineFor = engineFor,
            answerWithin = Duration.INFINITE,
        )

    suspend fun handshake() =
        coroutineScope {
            launch { serverHandshake() }
            client.handshake(10.seconds)
        }

    fun holdNextWrite() {
        holdWrite = true
    }

    /** The next raw write waits, as a socket whose peer reads nothing does, until the returned [CompletableDeferred] is completed. */
    fun stallNextWrite(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { stalledWrite = it }

    suspend fun deliver(
        bytes: ByteArray,
        holdOnce: Boolean = false,
    ) = toClient.send(Chunk(bytes, holdOnce))

    /** One application record from the server, sealed and not yet delivered. */
    fun serverRecord(text: String): ByteArray {
        val out = ByteBuffer.allocate(server.session.packetBufferSize)
        server.wrap(ByteBuffer.wrap(text.encodeToByteArray()), out)
        out.flip()
        return ByteArray(out.remaining()).also { out.get(it) }
    }

    /** The client's next read, as text, or what it failed with. */
    suspend fun clientReads(): String =
        try {
            val data = client.unwrap(10.seconds)
            data.readText(data.remaining()).also { client.giveBack(data) }
        } catch (e: TransportException) {
            if (e.failure !is TlsFault) throw e
            "failed: ${e.message}"
        }

    /** Opens what the client sent until [untilBytes] of application data, the client's close_notify, or a failure. */
    suspend fun serverReads(untilBytes: Int): ServerSaw {
        val seen = StringBuilder()
        val app = ByteBuffer.allocate(server.session.applicationBufferSize)
        while (seen.length < untilBytes) {
            val result =
                try {
                    serverUnwrap(app)
                } catch (e: SSLException) {
                    return ServerSaw.Failed(seen.toString(), "${e::class.simpleName}: ${e.message}")
                }
            app.flip()
            seen.append(Charsets.UTF_8.decode(app))
            app.clear()
            if (result.status == SSLEngineResult.Status.CLOSED) return ServerSaw.ClosedAfter(seen.toString())
        }
        return ServerSaw.Data(seen.toString())
    }

    /** How many bytes the client put on the wire that [serverReads] has not opened: 0 after a close_notify that nothing follows. */
    fun leftOnTheWire(): Int {
        var left = serverIn.position()
        while (true) left += toServer.tryReceive().getOrNull()?.size ?: return left
    }

    private suspend fun clientWrite(buffer: BaseJvmBuffer): Int {
        stalledWrite?.let {
            stalledWrite = null
            writeStalled.complete(Unit)
            it.await()
        }
        if (holdWrite) {
            holdWrite = false
            yield()
        }
        val from = buffer.byteBuffer
        val bytes = ByteArray(from.remaining()).also { from.get(it) }
        toServer.send(bytes)
        return bytes.size
    }

    private suspend fun clientRead(buffer: BaseJvmBuffer): Int {
        while (true) {
            val chunk = head ?: toClient.receive().also { head = it }
            if (chunk.holdOnce) {
                chunk.holdOnce = false
                yield()
                continue
            }
            val into = buffer.byteBuffer
            val n = minOf(into.remaining(), chunk.bytes.size - chunk.offset)
            into.put(chunk.bytes, chunk.offset, n)
            chunk.offset += n
            if (chunk.offset == chunk.bytes.size) head = null
            return n
        }
    }

    private suspend fun serverHandshake() {
        server.beginHandshake()
        val app = ByteBuffer.allocate(server.session.applicationBufferSize)
        while (true) {
            when (server.handshakeStatus!!) {
                SSLEngineResult.HandshakeStatus.NEED_TASK -> while (true) server.delegatedTask?.run() ?: break
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val out = ByteBuffer.allocate(server.session.packetBufferSize)
                    server.wrap(ByteBuffer.allocate(0), out)
                    out.flip()
                    if (out.hasRemaining()) deliver(ByteArray(out.remaining()).also { out.get(it) })
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP,
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN,
                -> serverUnwrap(app)
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                SSLEngineResult.HandshakeStatus.FINISHED,
                -> return
            }
        }
    }

    /** One record opened from what the client sent, receiving more while a record is incomplete. */
    private suspend fun serverUnwrap(app: ByteBuffer): SSLEngineResult {
        while (true) {
            serverIn.flip()
            val result =
                try {
                    server.unwrap(serverIn, app)
                } finally {
                    serverIn.compact()
                }
            if (result.status != SSLEngineResult.Status.BUFFER_UNDERFLOW) return result
            serverIn.put(toServer.receive())
        }
    }
}
