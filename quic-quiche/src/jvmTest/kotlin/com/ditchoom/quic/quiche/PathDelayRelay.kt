package com.ditchoom.quic.quiche

import com.ditchoom.quic.getOrElse
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A UDP relay on `127.0.0.1` in front of [upstream] that holds every datagram for [oneWay] in each
 * direction, so a path through it has a round-trip time of twice that. Datagrams leave at least [spacing]
 * apart, so a burst reaches its receiver one datagram per read.
 *
 * Each client address gets a socket of its own towards [upstream]. A client that moves to a new local
 * port therefore reaches the server from a new address, exactly as it would without the relay: the
 * server sees a migration, not one unchanging peer.
 *
 * Every datagram waits the same [oneWay], so the order datagrams are queued in is the order they fall
 * due: one queue and one sender thread hold them all. Closing the relay ends and joins every thread it
 * started.
 */
internal class PathDelayRelay(
    private val upstream: InetSocketAddress,
    private val oneWay: Duration,
    private val spacing: Duration = Duration.ZERO,
    /** The instant [sentTo] stamps a datagram that left toward a client with (a test that drives it states which instants it counts). */
    private val sentAt: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val listen = DatagramSocket(InetSocketAddress("127.0.0.1", 0))

    /** Client address to the socket that carries its datagrams upstream. Written by the listen thread only. */
    private val legs = AtomicReference<Map<InetSocketAddress, DatagramSocket>>(emptyMap())
    private val held = ConcurrentLinkedQueue<Held>()
    private val lastDue = AtomicLong(Long.MIN_VALUE)
    private val threads = ConcurrentLinkedQueue<Thread>()
    private val towardClients = ConcurrentLinkedQueue<ToClient>()
    private val log = ConcurrentLinkedQueue<Entry>()

    /** Client ports whose datagrams from upstream wait, once due, for [releaseTowardClient]. Guarded by itself. */
    private val holding = HashMap<Int, ConcurrentLinkedQueue<Held>>()

    /** Client ports whose datagrams toward [upstream] wait, once due, for [releaseTowardServer]. Guarded by itself. */
    private val holdingServer = HashMap<Int, ConcurrentLinkedQueue<Held>>()
    private val sender = start("path-delay-relay/sender") { sendWhenDue() }

    /** The only thread that opens legs, so once it has ended no new leg can appear. */
    private val listener =
        pump("path-delay-relay/listen", listen) { packet ->
            val client = packet.socketAddress as InetSocketAddress
            hold(legs.get().getOrElse(client) { openLeg(client) }, packet, upstream)
        }

    /** The port clients send to. */
    val port: Int get() = listen.localPort

    /** For each client port seen so far, the port [upstream] sees that client's datagrams arrive from. */
    fun upstreamPorts(): Map<Int, Int> = legs.get().entries.associate { (client, leg) -> client.port to leg.localPort }

    /**
     * From now on a datagram toward the client at [clientPort] that falls due is kept, not sent, until
     * [releaseTowardClient]: the order of a test is forced by what it signals, not by how long it waits.
     */
    fun holdTowardClient(clientPort: Int) {
        synchronized(holding) { holding.getOrPut(clientPort) { ConcurrentLinkedQueue() } }
    }

    /**
     * Sends every datagram kept for the client at [clientPort] now, and stops keeping them. Returns the length of each,
     * in the order they were kept.
     */
    fun releaseTowardClient(clientPort: Int): List<Int> {
        val kept = synchronized(holding) { holding.remove(clientPort) } ?: return emptyList()
        val lengths = ArrayList<Int>()
        while (true) {
            val next = kept.poll() ?: break
            lengths += next.packet.length
            towardClients.add(ToClient(clientPort, sentAt()))
            log.add(
                Entry(What.Sent, System.nanoTime(), next.dueNanos, clientPort, true, next.packet.length, firstByteOf(next.packet)),
            )
            try {
                next.from.send(next.packet)
            } catch (_: SocketException) {
                // The relay was closed first.
            }
        }
        return lengths
    }

    /**
     * From now on a datagram the client at [clientPort] sent that falls due is kept, not forwarded, until
     * [releaseTowardServer]: the server does not hear from that address, so it cannot switch to it.
     */
    fun holdTowardServer(clientPort: Int) {
        synchronized(holdingServer) { holdingServer.getOrPut(clientPort) { ConcurrentLinkedQueue() } }
    }

    /** How many datagrams of the client at [clientPort] are kept toward the server now. */
    fun keptTowardServer(clientPort: Int): Int = synchronized(holdingServer) { holdingServer[clientPort]?.size ?: 0 }

    /** How many datagrams toward the client at [clientPort] are kept now, and how many of them are at least [atLeast] bytes. */
    fun keptTowardClient(
        clientPort: Int,
        atLeast: Int,
    ): Int = synchronized(holding) { holding[clientPort]?.count { it.packet.length >= atLeast } ?: 0 }

    /** Forwards every datagram kept for the client at [clientPort] now, and stops keeping them. */
    fun releaseTowardServer(clientPort: Int) {
        val kept = synchronized(holdingServer) { holdingServer.remove(clientPort) } ?: return
        while (true) {
            val next = kept.poll() ?: break
            log.add(Entry(What.Sent, System.nanoTime(), next.dueNanos, clientPort, false, next.packet.length, firstByteOf(next.packet)))
            try {
                next.from.send(next.packet)
            } catch (_: SocketException) {
                // The relay was closed first.
            }
        }
    }

    /** The client ports seen so far, first seen first. */
    fun clientPorts(): List<Int> = legs.get().keys.map { it.port }

    /** How many datagrams the relay sent to the client at [clientPort] at or after [sinceNanos] (a [System.nanoTime] reading). */
    fun sentTo(
        clientPort: Int,
        sinceNanos: Long,
    ): Int = towardClients.count { it.clientPort == clientPort && it.atNanos - sinceNanos >= 0 }

    /**
     * Everything the relay did with each datagram, in the order it happened, times in milliseconds after [origin] (a
     * [System.nanoTime] reading): `queued` when it arrived (with the instant it falls due), `sent` when it left, `dropped`
     * when its leg was closed first. A failing test writes this, so that it names the side that stopped.
     */
    fun record(origin: Long): String {
        val text = StringBuilder()
        text.append("relay one way $oneWay, spacing $spacing; client port -> port the server sees: ${upstreamPorts()}\n")
        val entries = log.toList()
        for ((key, group) in entries.groupBy { it.clientPort to it.towardClient }) {
            val sent = group.filter { it.what == What.Sent }
            text.append("client port ${key.first} ${if (key.second) "toward the client" else "toward the server"}: ")
            text.append(
                "${group.count { it.what == What.Queued }} queued, ${group.count { it.what == What.Kept }} kept, " +
                    "${sent.size} sent, ${group.count { it.what == What.Dropped }} dropped",
            )
            if (sent.isNotEmpty()) {
                text.append(", first sent at +${ms(sent.first().atNanos - origin)} ms, last at +${ms(sent.last().atNanos - origin)} ms")
            }
            text.append('\n')
        }
        text.append("datagrams sent per 250 ms, toward the server / toward the client, by client port\n")
        val sentEntries = entries.filter { it.what == What.Sent }
        for ((port, group) in sentEntries.groupBy { it.clientPort }) {
            val buckets = group.groupBy { (it.atNanos - origin) / BUCKET_NANOS }
            text.append("  port $port:")
            for (bucket in buckets.keys.sorted()) {
                val here = buckets.getValue(bucket)
                text.append(
                    " ${bucket * BUCKET_NANOS / NANOS_PER_MILLI}:${here.count { !it.towardClient }}/${here.count { it.towardClient }}",
                )
            }
            text.append('\n')
        }
        for (entry in entries) {
            text
                .append("+")
                .append(ms(entry.atNanos - origin))
                .append(" ms ")
                .append(entry.what.name.lowercase())
                .append(if (entry.towardClient) " toward client " else " toward server ")
                .append(entry.clientPort)
                .append(" ")
                .append(entry.length)
                .append(" B first byte 0x")
                .append(entry.firstByte.toString(16).padStart(2, '0'))
            if (entry.what == What.Queued) text.append(" due +").append(ms(entry.dueNanos - origin)).append(" ms")
            text.append('\n')
        }
        return text.toString()
    }

    private fun ms(nanos: Long): String = "%.3f".format(nanos / NANOS_PER_MILLI.toDouble())

    override fun close() {
        listen.close()
        listener.join(JOIN_BUDGET.inWholeMilliseconds)
        legs.get().values.forEach { it.close() }
        LockSupport.unpark(sender)
        threads.forEach { it.join(JOIN_BUDGET.inWholeMilliseconds) }
        val alive = threads.filter { it.isAlive }.map { it.name }
        if (alive.isNotEmpty()) throw AssertionError("the relay's threads outlived it: $alive")
    }

    private fun openLeg(client: InetSocketAddress): DatagramSocket {
        val leg = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
        legs.set(legs.get() + (client to leg))
        pump("path-delay-relay/leg-${client.port}", leg) { packet -> hold(listen, packet, client) }
        return leg
    }

    private fun hold(
        from: DatagramSocket,
        packet: DatagramPacket,
        to: InetSocketAddress,
    ) {
        val copy = DatagramPacket(packet.data.copyOf(packet.length), packet.length, to)
        val earliest = System.nanoTime() + oneWay.inWholeNanoseconds
        val due = lastDue.updateAndGet { last -> maxOf(earliest, last + spacing.inWholeNanoseconds) }
        held.add(Held(due, from, copy))
        log.add(Entry(What.Queued, System.nanoTime(), due, clientPortOf(from, copy), from === listen, copy.length, firstByteOf(copy)))
        LockSupport.unpark(sender)
    }

    private fun sendWhenDue() {
        while (!listen.isClosed) {
            if (held.isEmpty()) {
                LockSupport.park(this)
                continue
            }
            // The only consumer: what was there a moment ago is still the head.
            val next = held.peek()
            val wait = next.dueNanos - System.nanoTime()
            if (wait > 0) {
                LockSupport.parkNanos(this, wait)
                continue
            }
            held.poll()
            if (next.from === listen) {
                val port = (next.packet.socketAddress as InetSocketAddress).port
                val kept = synchronized(holding) { holding[port]?.also { it.add(next) } }
                if (kept != null) {
                    log.add(
                        Entry(What.Kept, System.nanoTime(), next.dueNanos, port, true, next.packet.length, firstByteOf(next.packet)),
                    )
                    continue
                }
            }
            if (next.from !== listen) {
                val port = clientPortOf(next.from, next.packet)
                val kept = synchronized(holdingServer) { holdingServer[port]?.also { it.add(next) } }
                if (kept != null) {
                    log.add(Entry(What.Kept, System.nanoTime(), next.dueNanos, port, false, next.packet.length, firstByteOf(next.packet)))
                    continue
                }
            }
            // Recorded before the send: a client may read the datagram before send() returns here.
            if (next.from === listen) {
                towardClients.add(ToClient((next.packet.socketAddress as InetSocketAddress).port, System.nanoTime()))
            }
            val entry =
                Entry(
                    What.Sent,
                    System.nanoTime(),
                    next.dueNanos,
                    clientPortOf(next.from, next.packet),
                    next.from === listen,
                    next.packet.length,
                    firstByteOf(next.packet),
                )
            log.add(entry)
            try {
                next.from.send(next.packet)
            } catch (_: SocketException) {
                // That leg closed while the datagram was held: it had nowhere to go.
                log.add(
                    Entry(
                        What.Dropped,
                        System.nanoTime(),
                        next.dueNanos,
                        entry.clientPort,
                        entry.towardClient,
                        entry.length,
                        entry.firstByte,
                    ),
                )
            }
        }
    }

    private fun pump(
        name: String,
        socket: DatagramSocket,
        onDatagram: (DatagramPacket) -> Unit,
    ): Thread =
        start(name) {
            val packet = DatagramPacket(ByteArray(MAX_DATAGRAM), MAX_DATAGRAM)
            try {
                while (true) {
                    packet.length = MAX_DATAGRAM
                    socket.receive(packet)
                    onDatagram(packet)
                }
            } catch (_: SocketException) {
                // Closed: the pump ends with its socket.
            }
        }

    private fun start(
        name: String,
        body: () -> Unit,
    ): Thread = thread(isDaemon = true, name = name, block = body).also { threads.add(it) }

    /** The client port a held datagram belongs to: its destination when it goes to a client, else the leg it came in on. */
    private fun clientPortOf(
        from: DatagramSocket,
        packet: DatagramPacket,
    ): Int =
        if (from === listen) {
            (packet.socketAddress as InetSocketAddress).port
        } else {
            legs
                .get()
                .entries
                .firstOrNull { it.value === from }
                ?.key
                ?.port ?: -1
        }

    private fun firstByteOf(packet: DatagramPacket): Int = if (packet.length > 0) packet.data[0].toInt() and 0xff else 0

    private enum class What { Queued, Kept, Sent, Dropped }

    private class Entry(
        val what: What,
        val atNanos: Long,
        val dueNanos: Long,
        val clientPort: Int,
        val towardClient: Boolean,
        val length: Int,
        val firstByte: Int,
    )

    private class ToClient(
        val clientPort: Int,
        val atNanos: Long,
    )

    private class Held(
        val dueNanos: Long,
        val from: DatagramSocket,
        val packet: DatagramPacket,
    )

    private companion object {
        const val MAX_DATAGRAM = 2048
        const val NANOS_PER_MILLI = 1_000_000L
        const val BUCKET_NANOS = 250 * NANOS_PER_MILLI
        val JOIN_BUDGET = 2.seconds
    }
}
