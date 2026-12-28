@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.Clocks
import com.ditchoom.sansio.Clock
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.security.Provider
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

// An open TLS connection of two real engines joined in memory, ours behind TlsRecords, for the tests of what comes after the handshake.

internal enum class Side { Client, Server }

/** When the sender of an answer to a KeyUpdate runs. */
internal sealed interface Answers {
    /** Not until [Open.runAnswers]: a sender the scheduler has not come to. */
    data object WhenTheTestRunsThem : Answers

    /** At once, in the read that started it, as a socket that always takes the bytes would let it. */
    data object Inline : Answers

    /** At once and beside the reads, on the caller's one thread: it may wait at a full socket or behind a write. */
    class In(
        val scope: CoroutineScope,
    ) : Answers
}

/** Our records layer on [side] of an open connection, and the engine at the other end. */
internal class Open(
    val ours: SSLEngine,
    val peer: SSLEngine,
    clock: Clock = Clocks.System.monotonic,
    /** The engine our records layer drives, made over [ours]: a test's own may stand in. */
    wrap: (SSLEngine) -> NoRepeatEngine = { NoRepeatEngine(it) },
) {
    private val engine = wrap(ours)
    private var arriving = ByteBuffer.allocate(0)
    private var chunk = Int.MAX_VALUE
    val sent = CopyOnWriteArrayList<ByteArray>()

    /** How many of [sent] the peer has opened. */
    var looked = 0

    /** A record of ours reached the socket: one signal for each, so a test waits for the send, not for a time. */
    val wrote = Channel<Unit>(Channel.UNLIMITED)

    /** While set, a write waits at the socket (a full send buffer) until it is completed. */
    @Volatile
    var socketFull: CompletableDeferred<Unit>? = null

    val records =
        TlsRecords(
            engine,
            rawRead = { room, _ ->
                engine.startsAnew()
                if (!arriving.hasRemaining()) {
                    // The peer has said all it will, unless the test holds more back until it chooses.
                    val more = later ?: throw TransportException(TransportFailure.Closed.EndOfStream)
                    later = null
                    waitingForMore.complete(Unit)
                    arriving = ByteBuffer.wrap(more.await())
                }
                val into = room.room().byteBuffer
                val n = minOf(chunk, arriving.remaining(), into.remaining())
                repeat(n) { into.put(arriving.get()) }
                n
            },
            rawWrite = { from, _ ->
                socketFull?.await()
                val bytes = ByteArray(from.byteBuffer.remaining()).also { from.byteBuffer.get(it) }
                sent += bytes
                wrote.trySend(Unit)
                bytes.size
            },
            bufferFactory = BufferFactory.managed(),
            plaintexts = plaintextsOf(BufferFactory.managed()),
            ciphertextBytes = RECORD_ROOM,
            startAnswer = { send ->
                when (val how = answers) {
                    Answers.WhenTheTestRunsThem -> senders += send
                    Answers.Inline -> runBlocking { send() }
                    is Answers.In -> how.scope.launch(start = CoroutineStart.UNDISPATCHED) { send() }
                }
            },
            clock = clock,
            answerWithin = Duration.INFINITE,
        )

    /** The senders of answers to KeyUpdates the records started, not run until the test runs them: when they run is the test's. */
    private val senders = ConcurrentLinkedQueue<suspend () -> Unit>()

    /** What the peer sends once the test says so, when what [arrive] gave it has been read. */
    @Volatile
    var later: CompletableDeferred<ByteArray>? = null

    /** When the sender of an answer runs. */
    @Volatile
    var answers: Answers = Answers.WhenTheTestRunsThem

    /** Completed when a read has taken everything that arrived and waits for what the test holds back. */
    val waitingForMore = CompletableDeferred<Unit>()

    /** Runs the senders started so far, to the end of each. */
    fun runAnswers() = runBlocking { while (true) (senders.poll() ?: break).invoke() }

    fun arrive(
        bytes: ByteArray,
        chunk: Int,
    ) {
        arriving = ByteBuffer.wrap(bytes)
        this.chunk = chunk
    }

    /** What the reads gave until the first failure or end, and it. */
    fun readToTheEnd(): Pair<String, TransportFailure> = runBlocking { readAll() }

    /** [readToTheEnd] on the caller's coroutine, so what runs beside it on the same thread goes on when a read waits. */
    suspend fun readAll(
        text: StringBuilder = StringBuilder(),
        within: Duration = Duration.INFINITE,
    ): Pair<String, TransportFailure> {
        while (true) {
            engine.startsAnew()
            try {
                val read = records.unwrap(within)
                check(read.remaining() > 0) { "a clean end though no close_notify came, after \"$text\"" }
                text.append(read.readText(read.remaining()))
                records.giveBack(read)
            } catch (e: TransportException) {
                return text.toString() to assertIs<TransportFailure>(e.failure)
            }
        }
    }

    /** Whether what we sent ends in our close_notify, opened by the peer. */
    fun peerSawTheEnd(): Boolean {
        val wire = ByteBuffer.wrap(sent.fold(ByteArray(0), ByteArray::plus))
        val sink = ByteBuffer.allocate(1 shl 15)
        while (wire.hasRemaining() && !peer.isInboundDone) check(peer.unwrap(wire, sink).bytesConsumed() > 0)
        return peer.isInboundDone
    }

    fun write(text: String) = runBlocking { writing(text) }

    /** [write] on the caller's coroutine: it waits there while the socket is full. */
    suspend fun writing(text: String): BytesWritten {
        engine.startsAnew()
        return records.wrap(BufferFactory.managed().wrap(text.encodeToByteArray()).unwrapFully() as BaseJvmBuffer, Duration.INFINITE)
    }
}

internal fun open(
    side: Side,
    version: String,
    provider: Provider? = null,
    clock: Clock = Clocks.System.monotonic,
): Open {
    val clientContext =
        if (provider != null &&
            side == Side.Client
        ) {
            SSLContext.getInstance("TLS", provider)
        } else {
            SSLContext.getInstance("TLS")
        }
    val client = clientContext.apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
    val server = testServerTlsContext().createSSLEngine()
    client.useClientMode = true
    server.useClientMode = false
    client.enabledProtocols = arrayOf(version)
    handshakeEngines(client, server)
    return if (side == Side.Client) Open(client, server, clock) else Open(server, client, clock)
}

/** The peer's own post-handshake message: a KeyUpdate that asks for ours on TLS 1.3, a renegotiation's first message on 1.2. */
internal fun SSLEngine.beginAgain(): ByteArray {
    beginHandshake()
    return seal(this, "")
}

/** What the peer opens of what we sent since it last looked, in the order it was sent: the text, and a failure if a record does not open. */
internal fun Open.peerReads(): String {
    val opened = ByteBuffer.allocate(1 shl 15)
    val fresh = sent.drop(looked)
    looked = sent.size
    if (fresh.isEmpty()) return ""
    val wire = ByteBuffer.wrap(fresh.reduce(ByteArray::plus))
    while (wire.hasRemaining()) {
        val result = peer.unwrap(wire, opened)
        assertTrue(result.bytesConsumed() > 0, "$result")
    }
    return String(opened.array(), 0, opened.position())
}
