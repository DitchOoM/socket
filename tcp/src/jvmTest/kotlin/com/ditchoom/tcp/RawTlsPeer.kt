package com.ditchoom.tcp

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException

/**
 * A TLS server that reads the wire itself: one connection, an [SSLEngine] over a blocking socket, so a test sees what the peer of
 * a client really received, in order: application bytes, the close_notify alert, and the connection's end.
 */
internal class RawTlsPeer : AutoCloseable {
    private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val port: Int = listener.localPort
    private lateinit var socket: Socket
    private val engine: SSLEngine = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
    private val inbox: ByteBuffer = ByteBuffer.allocate(1 shl 17).apply { flip() }

    /** What the peer's read came to. */
    sealed interface Seen {
        data class Data(
            val bytes: Int,
        ) : Seen

        /** The alert that ends the sender's direction, opened. */
        data object CloseNotify : Seen

        /** A fatal alert, opened: why the sender ended the connection. */
        data class FatalAlert(
            val said: String,
        ) : Seen

        /** The end of the connection after a close_notify: a normal end. */
        data object Fin : Seen

        /** The end of the connection with no close_notify before it: a cut. */
        data object EndWithoutCloseNotify : Seen

        /** The connection was reset. */
        data object Reset : Seen
    }

    fun accept() {
        socket = listener.accept().apply { soTimeout = 30_000 }
    }

    /** Reads the next bytes the client sent, without opening them: they stay for [handshake] and [readAll]. */
    fun awaitBytes() {
        if (!inbox.hasRemaining()) check(fill() > 0) { "no bytes came" }
    }

    fun handshake() {
        engine.beginHandshake()
        while (engine.handshakeStatus != HandshakeStatus.NOT_HANDSHAKING) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> while (true) (engine.delegatedTask ?: break).run()
                HandshakeStatus.NEED_WRAP -> wrapOut()
                else -> {
                    if (!inbox.hasRemaining()) check(fill() > 0) { "the client went before the handshake ended" }
                    val result = engine.unwrap(inbox, ByteBuffer.allocate(engine.session.applicationBufferSize))
                    if (result.status == Status.BUFFER_UNDERFLOW) check(fill() > 0) { "the client went mid-record" }
                }
            }
        }
    }

    /** Reads to the end of the connection: what came, in order, ending in [Seen.Fin], [Seen.EndWithoutCloseNotify] or [Seen.Reset]. */
    fun readAll(): List<Seen> {
        val seen = ArrayList<Seen>()
        var data = 0
        while (true) {
            val next = next()
            if (next is Seen.Data) {
                data += next.bytes
                continue
            }
            if (data > 0) seen += Seen.Data(data)
            data = 0
            seen += next
            if (next !== Seen.CloseNotify) return seen
        }
    }

    private fun next(): Seen {
        while (true) {
            if (engine.isInboundDone) {
                // After the close_notify only the connection's end is left to see.
                inbox.clear().flip()
                when (fill()) {
                    -1 -> return Seen.Fin
                    -2 -> return Seen.Reset
                }
                continue
            }
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> {
                    while (true) (engine.delegatedTask ?: break).run()
                    continue
                }
                HandshakeStatus.NEED_WRAP -> {
                    wrapOut()
                    continue
                }
                else -> Unit
            }
            if (!inbox.hasRemaining()) {
                when (fill()) {
                    -1 -> return ended()
                    -2 -> return Seen.Reset
                }
                continue
            }
            val app = ByteBuffer.allocate(engine.session.applicationBufferSize)
            val result =
                try {
                    engine.unwrap(inbox, app)
                } catch (e: SSLException) {
                    return Seen.FatalAlert(e.message.orEmpty().substringAfter(ALERT_RECEIVED, missingDelimiterValue = "not an alert: $e"))
                }
            when (result.status) {
                Status.BUFFER_UNDERFLOW ->
                    when (fill()) {
                        -1 -> return ended()
                        -2 -> return Seen.Reset
                    }
                Status.CLOSED -> return Seen.CloseNotify
                else -> if (app.position() > 0) return Seen.Data(app.position())
            }
        }
    }

    private fun ended(): Seen =
        try {
            engine.closeInbound()
            Seen.Fin
        } catch (_: SSLException) {
            Seen.EndWithoutCloseNotify
        }

    /** A record that is not one the engine sealed: its MAC fails at the client. */
    fun sendGarbageRecord() {
        val record = ByteArray(5 + 32) { 0x41 }
        record[0] = 0x17
        record[1] = 0x03
        record[2] = 0x03
        record[3] = 0
        record[4] = 32
        socket.getOutputStream().write(record)
        socket.getOutputStream().flush()
    }

    /** Sends [count] bytes of application data, which the client may never read. */
    fun sendData(count: Int) {
        val out = ByteBuffer.allocate(engine.session.packetBufferSize + count)
        engine.wrap(ByteBuffer.wrap(ByteArray(count) { 0x55 }), out)
        out.flip()
        socket.getOutputStream().write(out.array(), 0, out.limit())
        socket.getOutputStream().flush()
    }

    /**
     * From now on a read that waits sends a byte beside the engine now and then: for a connection that is gone, whose system answers with a
     * reset. macOS drops a reset it sends within 200 ms of the last one or of data, so the bytes are further apart than that.
     */
    fun asksWhileItWaits() {
        socket.soTimeout = ASK_AGAIN_MS
        asks = ASKS
    }

    private var asks = 0

    /** Ends the connection with a reset. */
    fun reset() {
        socket.setSoLinger(true, 0)
        socket.close()
    }

    private fun wrapOut() {
        val out = ByteBuffer.allocate(engine.session.packetBufferSize)
        engine.wrap(ByteBuffer.allocate(0), out)
        out.flip()
        socket.getOutputStream().write(out.array(), 0, out.limit())
        socket.getOutputStream().flush()
    }

    /** The bytes read into [inbox] (it ends in read mode), -1 at the connection's end, -2 for a reset. */
    private fun fill(): Int {
        inbox.compact()
        val n = read()
        if (n > 0) inbox.position(inbox.position() + n)
        inbox.flip()
        return n
    }

    private fun read(): Int {
        while (true) {
            try {
                return socket.getInputStream().read(inbox.array(), inbox.position(), inbox.remaining())
            } catch (_: SocketException) {
                return -2
            } catch (nothing: SocketTimeoutException) {
                if (asks-- == 0) throw nothing
                // swallowed-cause-ok: a send that fails says the reset is here, which the next read sees
                runCatching { socket.getOutputStream().write(0) }
            }
        }
    }

    override fun close() {
        // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
        runCatching { socket.close() }
        listener.close()
    }

    private companion object {
        const val ASK_AGAIN_MS = 250
        const val ASKS = 100

        /** What JSSE says of an alert it was sent, before the alert's name. */
        const val ALERT_RECEIVED = "Received fatal alert: "
    }
}
