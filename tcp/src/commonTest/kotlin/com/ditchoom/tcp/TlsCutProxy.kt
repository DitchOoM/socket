package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Forwards one connection's bytes to a TLS server on [upstream] and back, until the server's record of [plaintext] bytes
 * (TLS 1.3, after [arm]): of that record and all that follows it sends the first [cutAfter] bytes, then a FIN.
 */
internal class TlsCutProxy(
    private val upstream: Int,
    private val plaintext: Int,
    private val cutAfter: Int,
) {
    private val server = PlatformTcpListener.allocate()
    private val started = TimeSource.Monotonic.markNow()
    private val trailLock = Mutex()
    private val trail = ArrayList<String>()

    private suspend fun note(what: String) =
        withContext(NonCancellable) { trailLock.withLock { trail += "+${started.elapsedNow()} $what" } }

    /**
     * What the relay did, in order, for a failure's text: connections taken, the upstream's answer, the bytes each way, how each
     * direction ended and what the cut did. A connect that failed has no other witness on the relay's side.
     */
    suspend fun report(): String =
        trailLock.withLock {
            "relay of upstream $upstream, cut after $cutAfter of the reply's record (armed=$armed, seen=$seen, record=$record): " +
                trail.joinToString("; ").ifEmpty { "nothing was taken" }
        }

    @Volatile
    private var armed = false

    /** Bytes of the server's from the record on, whether or not they were let through. */
    @Volatile
    var seen = 0
        private set

    /** The record's length. */
    @Volatile
    var record = 0
        private set

    @OptIn(DelicateCoroutinesApi::class)
    suspend fun start(scope: CoroutineScope): Job {
        // The loopback address the clients dial, as the TLS server binds it: a wildcard bind can be handed a port another process
        // holds on 127.0.0.1 alone (macOS allows both), and the connect then reaches that process.
        val accepted = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        // ATOMIC: a relay cancelled before its first step still runs [serve], which closes what was accepted.
        return scope.launch(Dispatchers.Default) {
            accepted.collect { front ->
                launch(start = CoroutineStart.ATOMIC) { serve(front.asTestConnection()) }
            }
        }
    }

    fun port() = server.port()

    /** The client's handshake is over: the next record of the plaintext's size is the one. */
    fun arm() {
        armed = true
    }

    suspend fun close() = server.close()

    private suspend fun serve(front: TcpConnection) {
        val back = TcpConnection.allocate()
        note("client taken")
        try {
            back.open(Dial("127.0.0.1", upstream))
            note("upstream open")
            coroutineScope {
                val up =
                    launch {
                        var sent = 0
                        eachChunk(front) {
                            sent += it.size
                            send(back.asTestConnection(), it)
                        }
                        note("client ended after $sent bytes up")
                        finish(back.asTestConnection(), "upstream")
                    }
                down(front, back.asTestConnection())
                up.join()
            }
        } catch (e: TransportException) {
            // One side went while the other still sent; the test asserts on the client.
            note("socket exception: $e")
        } finally {
            note("relay closed")
            front.closeInBackground()
            back.close()
        }
    }

    private suspend fun finish(
        side: TcpConnection,
        name: String,
    ) {
        side.finishRelayed()?.let { note("$name had already ended: $it") }
    }

    private suspend fun down(
        front: TcpConnection,
        back: TcpConnection,
    ) {
        var held = ByteArray(0)
        var left = -1
        eachChunk(back) { bytes ->
            held += bytes
            while (left < 0 && held.size >= HEADER) {
                val body = ((held[3].toInt() and 0xFF) shl 8) or (held[4].toInt() and 0xFF)
                if (armed && body - plaintext in TLS13_OVERHEADS) {
                    record = HEADER + body
                    note("the record, ${HEADER + body} bytes")
                    left = cutAfter
                    if (left == 0) finish(front, "client")
                } else if (held.size >= HEADER + body) {
                    send(front, held.copyOf(HEADER + body))
                    held = held.copyOfRange(HEADER + body, held.size)
                } else {
                    break
                }
            }
            if (left >= 0) {
                seen += held.size
                val some = minOf(left, held.size)
                if (some > 0) send(front, held.copyOf(some))
                held = ByteArray(0)
                val was = left
                left -= some
                if (was > 0 && left == 0) finish(front, "client")
            }
        }
        note("upstream ended; $seen bytes of the record on, ${held.size} held, left=$left")
        if (left != 0) finish(front, "client")
    }

    private suspend fun eachChunk(
        from: TcpConnection,
        block: suspend (ByteArray) -> Unit,
    ) {
        while (true) {
            val read = from.read(Deadline.UntilClosed) { copy() }.fold({ it }, { return })
            block(read.readByteArray(read.remaining()))
            read.freeNativeMemory()
        }
    }

    private suspend fun send(
        to: TcpConnection,
        bytes: ByteArray,
    ) {
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        val whole: ReadBuffer = buffer
        while (whole.hasRemaining()) to.writeOrThrow(whole, Duration.INFINITE)
    }

    private companion object {
        const val HEADER = 5

        /** A TLS 1.3 record's content type and AEAD tag, and the 16 bytes of padding JSSE adds. */
        val TLS13_OVERHEADS = listOf(17, 33)
    }
}

/**
 * The relay's FIN to one side: null when it went out. A side that already ended (the peer reset it, or it was closed) has no
 * direction left to end, so its typed answer is returned, for the trail. Any other answer fails the test.
 */
internal suspend fun TcpConnection.finishRelayed(): Failure? {
    val answer = closeWrite().fold({ return null }, { it })
    return when {
        answer === HalfCloseNotOnTheWire || answer is End.ByPeer || answer is End.ByUs -> answer
        else -> throw AssertionError("closeWrite failed: $answer")
    }
}
