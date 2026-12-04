package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.SelectorDatagramRelay
import java.nio.ByteBuffer

/**
 * One relay in front of each server, holding every candidate's datagrams from [arm] until each candidate has sent at least
 * one, then releasing them all at once. Once open it is a plain pass-through, so the handshakes still race each other.
 */
internal class FirstFlightGate(
    serverPorts: List<Int>,
) : AutoCloseable {
    private val lock = Any()
    private val relays = ArrayList<SelectorDatagramRelay>(serverPorts.size)
    private val held = List(serverPorts.size) { ArrayList<ByteArray>() }
    private val heard = BooleanArray(serverPorts.size)
    private var armed = false

    init {
        serverPorts.forEachIndexed { index, port ->
            relays +=
                SelectorDatagramRelay(
                    serverPort = port,
                    maxDatagram = MAX_DATAGRAM,
                    onClientToServer = { buf, _ -> fromCandidate(index, buf) },
                    onServerToClient = { buf, _ -> relays[index].writeToClient(buf) },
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
    private fun fromCandidate(
        index: Int,
        buf: ByteBuffer,
    ) = synchronized(lock) {
        if (!armed) {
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

    override fun close() = relays.forEach { it.close() }

    private companion object {
        const val MAX_DATAGRAM = 65_535
    }
}
