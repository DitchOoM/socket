package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.SelectorDatagramRelay
import java.net.SocketAddress
import java.nio.ByteBuffer

/**
 * One relay in front of each server, holding every candidate's Initial from [arm] until each candidate has sent one, then
 * releasing them all at once. Once open it is a plain pass-through, so the handshakes still race each other.
 *
 * Every race dials the same relays, so a relay carries the clients of several races at once: a connection a race closed
 * stays in its closing state for three probe timeouts, answering what reaches it and repeating its CONNECTION_CLOSE (RFC
 * 9000 §10.2.1), while the next race's candidate handshakes. A server's datagram therefore goes to the client whose
 * connection id it names, which the client's long headers announced as their source id, and never to whichever client
 * spoke last; one naming no client here, such as a stateless reset, whose id is unpredictable bits, is dropped. Only an
 * Initial is a candidate's first flight: a closing client's datagram passes through without opening the gate.
 */
internal class FirstFlightGate(
    serverPorts: List<Int>,
) : AutoCloseable {
    private val lock = Any()
    private val relays = ArrayList<SelectorDatagramRelay>(serverPorts.size)
    private val held = List(serverPorts.size) { ArrayList<ByteArray>() }
    private val heard = BooleanArray(serverPorts.size)

    /** Each relay's clients by the source id of their long headers; read and written on that relay's pump thread only. */
    private val clients = List(serverPorts.size) { HashMap<String, SocketAddress>() }
    private var armed = false

    init {
        serverPorts.forEachIndexed { index, port ->
            relays +=
                SelectorDatagramRelay(
                    serverPort = port,
                    maxDatagram = MAX_DATAGRAM,
                    onClientToServer = { buf, _ -> fromClient(index, buf) },
                    onServerToClient = { buf, _ -> toClient(index, buf) },
                )
        }
        relays.forEach { it.start() }
    }

    /** Where the candidates are dialled, in server order. */
    val ports: List<Int> = relays.map { it.proxyPort }

    /** Whether every candidate has been heard from since the last [arm]. */
    val opened: Boolean get() = synchronized(lock) { !armed }

    /** Close the gate for the next race. */
    fun arm() =
        synchronized(lock) {
            armed = true
            heard.fill(false)
            held.forEach { it.clear() }
        }

    // On each relay's own pump thread, under the lock throughout so a datagram passed straight through can never
    // overtake one being released from another thread.
    private fun fromClient(
        index: Int,
        buf: ByteBuffer,
    ) = synchronized(lock) {
        val from = relays[index].lastClient ?: return@synchronized
        sourceId(buf)?.let { clients[index][it] = from }
        if (!armed || !isInitial(buf)) {
            relays[index].writeToServer(buf)
            return@synchronized
        }
        held[index] += ByteArray(buf.remaining()).also { buf.get(it) }
        heard[index] = true
        if (heard.all { it }) {
            armed = false
            held.forEachIndexed { i, datagrams ->
                datagrams.forEach { relays[i].writeToServerBytes(it) }
                datagrams.clear()
            }
        }
    }

    private fun toClient(
        index: Int,
        buf: ByteBuffer,
    ) {
        val known = clients[index]
        val idLength = known.keys.firstOrNull()?.let { it.length / 2 } ?: return
        val to = destinationId(buf, idLength)?.let(known::get) ?: return
        relays[index].writeToClientAt(buf, to)
    }

    override fun close() = relays.forEach { it.close() }

    companion object {
        private const val MAX_DATAGRAM = 65_535
        private const val LONG_HEADER = 0x80
        private const val INITIAL = 0
        private const val VERSION_END = 5

        /** Whether [buf] starts with a long-header Initial (RFC 9000 §17.2.2). */
        fun isInitial(buf: ByteBuffer): Boolean {
            val first = buf.get(buf.position()).toInt() and 0xff
            return first and LONG_HEADER != 0 && (first shr 4) and 0x03 == INITIAL
        }

        /** The source connection id of the long header [buf] starts with, as hex; null for a short header. */
        fun sourceId(buf: ByteBuffer): String? {
            val at = buf.position()
            if (buf.get(at).toInt() and LONG_HEADER == 0 || buf.remaining() <= VERSION_END) return null
            val dcidLength = buf.get(at + VERSION_END).toInt() and 0xff
            val scidAt = at + VERSION_END + 1 + dcidLength
            if (scidAt >= buf.limit()) return null
            return hex(buf, scidAt + 1, buf.get(scidAt).toInt() and 0xff)
        }

        /** The destination connection id of [buf], as hex; a short header's is [shortLength] bytes, the length clients here chose. */
        fun destinationId(
            buf: ByteBuffer,
            shortLength: Int,
        ): String? {
            val at = buf.position()
            if (buf.get(at).toInt() and LONG_HEADER == 0) return hex(buf, at + 1, shortLength)
            if (buf.remaining() <= VERSION_END) return null
            return hex(buf, at + VERSION_END + 1, buf.get(at + VERSION_END).toInt() and 0xff)
        }

        private fun hex(
            buf: ByteBuffer,
            from: Int,
            length: Int,
        ): String? {
            if (from + length > buf.limit()) return null
            return (from until from + length).joinToString("") { (buf.get(it).toInt() and 0xff).toString(16).padStart(2, '0') }
        }
    }
}
