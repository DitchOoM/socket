package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.Deadline
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.read
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.Duration

/**
 * Forwards one connection's bytes to a TLS server on [upstream] and back, until the server's record of [plaintext] bytes
 * (TLS 1.3, after [arm]): of that record and all that follows it sends the first [cutAfter] bytes, then a FIN.
 */
internal class TlsCutProxy(
    private val upstream: Int,
    private val plaintext: Int,
    private val cutAfter: Int,
) {
    private val server = ServerSocket.allocate()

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

    suspend fun start(scope: CoroutineScope): Job {
        // The loopback address the clients dial, as the TLS server binds it: a wildcard bind can be handed a port another process
        // holds on 127.0.0.1 alone (macOS allows both), and the connect then reaches that process.
        val accepted = server.bind(host = "127.0.0.1")
        return scope.launch(Dispatchers.Default) { accepted.collect { front -> launch { serve(front) } } }
    }

    fun port() = server.port()

    /** The client's handshake is over: the next record of the plaintext's size is the one. */
    fun arm() {
        armed = true
    }

    suspend fun close() = server.close()

    private suspend fun serve(front: ClientSocket) {
        val back = ClientSocket.allocate()
        try {
            back.open(upstream, "127.0.0.1")
            coroutineScope {
                val up =
                    launch {
                        eachChunk(front) { send(back, it) }
                        back.shutdownWrite()
                    }
                down(front, back)
                up.join()
            }
        } catch (_: SocketException) {
            // One side went while the other still sent; the test asserts on the client.
        } finally {
            front.close()
            back.close()
        }
    }

    private suspend fun down(
        front: ClientSocket,
        back: ClientSocket,
    ) {
        var held = ByteArray(0)
        var left = -1
        eachChunk(back) { bytes ->
            held += bytes
            while (left < 0 && held.size >= HEADER) {
                val body = ((held[3].toInt() and 0xFF) shl 8) or (held[4].toInt() and 0xFF)
                if (armed && body - plaintext in TLS13_OVERHEADS) {
                    record = HEADER + body
                    left = cutAfter
                    if (left == 0) front.shutdownWrite()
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
                if (was > 0 && left == 0) front.shutdownWrite()
            }
        }
        if (left != 0) front.shutdownWrite()
    }

    private suspend fun eachChunk(
        from: ClientSocket,
        block: suspend (ByteArray) -> Unit,
    ) {
        while (true) {
            val read = from.read(Deadline.UntilClosed) { it.copy() }.fold({ it }, { return })
            block(read.readByteArray(read.remaining()))
            read.freeNativeMemory()
        }
    }

    private suspend fun send(
        to: ClientSocket,
        bytes: ByteArray,
    ) {
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        val whole: ReadBuffer = buffer
        while (whole.hasRemaining()) to.write(whole, Duration.INFINITE)
    }

    private companion object {
        const val HEADER = 5

        /** A TLS 1.3 record's content type and AEAD tag, and the 16 bytes of padding JSSE adds. */
        val TLS13_OVERHEADS = listOf(17, 33)
    }
}
