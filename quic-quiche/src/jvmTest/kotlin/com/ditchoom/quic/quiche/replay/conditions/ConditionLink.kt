package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.testing.put
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.Besides // NEW-ONLY
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.withPort
import java.nio.Buffer
import java.util.PriorityQueue
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Which end of the link. */
internal enum class Side { Client, Server }

/** What the OS says now, as the link sees it. */
internal sealed interface OsNow {
    data object Offline : OsNow

    data class On(
        val network: NetHandle,
    ) : OsNow
}

/**
 * The network between a replayed client and server, run by [Conditions]: each datagram is lost or delayed as the
 * window it is sent in says, from one seeded random stream, and nothing crosses an outage. The client's socket is tied
 * to the network it was opened on, as Android ties it: once the OS has another network up (or none), the socket takes
 * what is sent and delivers nothing, until [EndpointLinks.reopen] opens it on the network up now. A client socket
 * opened by [EndpointLinks.open] is a second one, on the network up now and on a port of its own, beside the
 * carrying one, which keeps its own network: the server sees the second's datagrams come from there. Promoting it makes
 * it the carrying one and closes the old. Loop thread only.
 */
internal class ConditionLink(
    private val conditions: Conditions,
    seed: Long,
    private val clock: LoopClock,
    /** How many of the first datagrams the server sends to a moved client address the link loses. */
    private var loseToMoved: Int = 0,
    /** When given, each datagram's fate is the next one of its direction here, in the order sent, and no random draw is made. */
    private val fates: FateScript? = null,
) {
    /** Where each end's datagrams come from, as the other end's socket reports them; set once both are bound. */
    var client = PeerKey.v4(0, 0L)
        private set
    var server = PeerKey.v4(0, 0L)

    private class InFlight(
        val arrives: Long,
        val order: Long,
        val to: Side,
        /** The client address it was sent from or to. */
        val client: PeerKey,
        val bytes: ByteArray,
    )

    private class Waiting(
        val from: PeerKey,
        val bytes: ByteArray,
        /** The client address it arrived at, for a datagram toward the client. */
        val at: PeerKey,
    )

    /** The client's second socket: its address, the network it was opened on, and its ticket. */
    private class Second(
        val key: PeerKey,
        val home: NetHandle,
        val ticket: SocketTicket,
    )

    private var second: Second? = null

    /** The client addresses that went dark for good ([strand]). */
    private val dark = HashSet<PeerKey>()

    /** How many of the next promoted sockets go dark the moment they carry. */
    var strandOnPromote = 0

    /** The address the client connected from, set at its first send. */
    private val first: PeerKey by lazy { client }
    private var carrying = SocketTicket.FIRST

    /** The address the client's last second socket was opened on. */
    private var movedTo: PeerKey? = null

    private val random = Random(seed)
    private val origin = clock.now().value
    private val inFlight = PriorityQueue<InFlight>(compareBy<InFlight>({ it.arrives }, { it.order }))
    private val waiting = mapOf(Side.Client to ArrayDeque<Waiting>(), Side.Server to ArrayDeque())
    private var order = 0L
    private var socketHome: NetHandle = conditions.start.network
    var os: OsNow = OsNow.On(conditions.start.network)

    /** Every datagram either end sent or the link delivered: what the replay watches to know it has settled. */
    var moved = 0L
        private set

    /** How many datagrams the link delivered a second time. */
    var duplicated = 0
        private set

    /** How many times the client's socket moved to a new local address. */
    var moves = 0
        private set

    /** How many times a NAT in front of the client rebound it to a new port ([rebind]). */
    var rebinds = 0
        private set

    /** When the client sent each datagram, in nanoseconds from the script's start. */
    val clientSends = ArrayList<Long>()

    /** The size of each datagram the client sent, in order. */
    val clientSizes = ArrayList<Int>()

    /** Whether each datagram the client sent left a socket a move opened, not the one it connected on. */
    val clientSendsMoved = ArrayList<Boolean>()

    /** When the server sent each datagram, in nanoseconds from the script's start. */
    val serverSends = ArrayList<Long>()

    /** The size of each datagram the server sent, in order. */
    val serverSizes = ArrayList<Int>()

    /** When each datagram reached the client's socket, in nanoseconds from the script's start. */
    val clientArrivals = ArrayList<Long>()

    /** When each datagram of the client's reached the server, in nanoseconds from the script's start. */
    val serverArrivals = ArrayList<Long>()

    /** When each socket beside the carrying one was opened, in nanoseconds from the script's start. */
    val opened = ArrayList<Long>()

    /** The address the carrying socket had when each [Conditions.socketFull] span was first seen in use: the one the span holds. */
    private val heldBy = HashMap<TimeSpan, PeerKey>()

    val clientIo: EndpointLinks = End(Side.Client)
    val serverIo: EndpointLinks = End(Side.Server)

    /**
     * A NAT in front of the client maps it to a new port, its socket unchanged: the server sees the client's next
     * datagrams come from there, and what it sent, or sends, to the old port is lost.
     */
    fun rebind() {
        rebinds++
        client = client.withPort(client.port + 1)
    }

    /**
     * The client's socket is bound at [local]: on the link it has the same address on a port of the link's own, with room above it for the
     * ports its moves and rebinds take. The port the host's stack gave the socket is a draw, and it may be the last one there is.
     */
    fun clientBound(local: PeerKey) {
        client = local.withPort(FIRST_CLIENT_PORT)
    }

    /** Every client address in use goes dark for good: nothing from or to it crosses again. */
    fun strand() {
        dark += client
        second?.let { dark += it.key }
    }

    /** The next time after [now] a [Conditions.socketFull] span begins or ends, or [Long.MAX_VALUE]: the loop is woken then. */
    fun nextGateChange(now: Long): Long =
        conditions.socketFull
            .flatMap { listOf(it.from, it.until) }
            .map { origin + it.inWholeNanoseconds }
            .filter { it > now }
            .minOrNull() ?: Long.MAX_VALUE

    /** Whether the carrying socket at [address] takes nothing now: it is the one a [Conditions.socketFull] span that is on holds. */
    private fun refuses(address: PeerKey): Boolean {
        val at = (clock.now().value - origin).nanoseconds
        val span = conditions.socketFull.firstOrNull { at >= it.from && at < it.until } ?: return false
        return address == heldBy.getOrPut(span) { client }
    }

    /** The next arrival's time, or [Long.MAX_VALUE]. */
    fun nextArrival(): Long = if (inFlight.isEmpty()) Long.MAX_VALUE else inFlight.peek().arrives

    /** Hands each datagram whose time has come to the socket it was sent to. */
    fun deliverDue(now: Long) {
        while (inFlight.isNotEmpty() && inFlight.peek().arrives <= now) {
            val datagram = inFlight.poll()
            moved++
            if (windowAt(datagram.arrives) is LinkWindow.Outage) continue
            if (datagram.to == Side.Client && !clientSocketTakes(datagram.client)) continue
            val from = if (datagram.to == Side.Client) server else datagram.client
            if (datagram.to == Side.Client) clientArrivals += datagram.arrives - origin else serverArrivals += datagram.arrives - origin
            waiting.getValue(datagram.to).addLast(Waiting(from, datagram.bytes, datagram.client))
        }
    }

    private fun send(
        from: Side,
        bytes: ByteArray,
        clientAddress: PeerKey,
        now: Long,
    ) {
        moved++
        if (from == Side.Client) {
            clientSends += now - origin
            clientSizes += bytes.size
            clientSendsMoved += clientAddress != first
        } else {
            serverSends += now - origin
            serverSizes += bytes.size
        }
        if (from == Side.Client && !clientSocketTakes(clientAddress)) return
        if (from == Side.Server && clientAddress == movedTo && loseToMoved > 0) {
            loseToMoved--
            return
        }
        val scripted = fates
        if (scripted != null) {
            val to = if (from == Side.Client) Side.Server else Side.Client
            when (val fate = scripted.next(from, bytes)) {
                ScriptedFate.Dropped -> Unit
                is ScriptedFate.Delivered ->
                    inFlight.add(InFlight(now + fate.delay.inWholeNanoseconds, order++, to, clientAddress, bytes))
                is ScriptedFate.Corrupted -> {
                    val damaged = bytes.copyOf()
                    if (fate.first in damaged.indices) damaged[fate.first] = (damaged[fate.first].toInt() xor 0xFF).toByte()
                    inFlight.add(InFlight(now + fate.delay.inWholeNanoseconds, order++, to, clientAddress, damaged))
                }
            }
            return
        }
        val window = windowAt(now)
        val draw = random.nextInt(PER_MILLE)
        var copies = 0
        val delay =
            when (window) {
                is LinkWindow.Outage ->
                    when (conditions.outage) {
                        OutageIs.Loss -> return
                        // A queue that empties as the outage ends: delivered then, one lag later.
                        OutageIs.Held -> (window.until - (now - origin).nanoseconds).inWholeNanoseconds + HELD_LAG
                    }
                is LinkWindow.Flowing -> {
                    val loss = if (from == Side.Client) window.lossToPeer else window.lossFromPeer
                    if (draw < loss.value) return
                    val span = (window.delay.max - window.delay.min).inWholeNanoseconds
                    // Drawn only where a window duplicates, so a script that does not keeps the draws it always had.
                    if (window.duplicate.value > 0 && random.nextInt(PER_MILLE) < window.duplicate.value) copies = 1
                    window.delay.min.inWholeNanoseconds + if (span > 0) random.nextLong(span + 1) else 0L
                }
            }
        val to = if (from == Side.Client) Side.Server else Side.Client
        repeat(1 + copies) { copy ->
            inFlight.add(InFlight(now + delay + copy * DUPLICATE_LAG, order++, to, clientAddress, bytes))
        }
        duplicated += copies
    }

    /** Whether the client socket at [address] is open and on the network up now. */
    private fun clientSocketTakes(address: PeerKey): Boolean {
        if (address in dark) return false
        val home =
            when {
                address == client -> socketHome
                address == second?.key -> second!!.home
                else -> return false
            }
        return when (val now = os) {
            is OsNow.Offline -> false
            is OsNow.On -> now.network == home
        }
    }

    private fun windowAt(nanos: Long): LinkWindow {
        val at: Duration = (nanos - origin).nanoseconds
        return conditions.link
            .filter { at >= it.from }
            .ifEmpty { conditions.link.take(1) }
            .last()
    }

    /** One end's socket. */
    private inner class End(
        private val side: Side,
    ) : EndpointLinks {
        override fun send(batch: SendBatch): BatchSent {
            val view = (batch.storage.owner.unwrapFully() as BaseJvmBuffer).byteBuffer.duplicate()
            for (n in 0 until batch.pending) {
                // The socket that carries refuses here, and what follows it in the batch stays behind it.
                if (side == Side.Client &&
                    batch.socketOf(n) == carrying &&
                    batch.targetOf(n) is SendTarget.ConnectedPeer &&
                    refuses(client)
                ) {
                    return BatchSent.UpTo(n, DatagramRefusal.NotNow.WouldBlock)
                }
                leave(batch, n, view)
            }
            return BatchSent.All
        }

        // NEW-ONLY begin
        override fun sendBesides(batch: SendBatch): Besides {
            val view = (batch.storage.owner.unwrapFully() as BaseJvmBuffer).byteBuffer.duplicate()
            for (n in 0 until batch.pending) if (batch.socketOf(n) != carrying) leave(batch, n, view)
            return Besides.sentAllBut(carrying)
        }
        // NEW-ONLY end

        /** The network takes datagram [n] of [batch], from the socket its ticket names. */
        private fun leave(
            batch: SendBatch,
            n: Int,
            view: java.nio.ByteBuffer,
        ) {
            (view as Buffer).limit(batch.offsetOf(n) + batch.lengthOf(n)).position(batch.offsetOf(n))
            val bytes = ByteArray(batch.lengthOf(n))
            view.get(bytes)
            val clientAddress =
                when (val target = batch.targetOf(n)) {
                    is SendTarget.ConnectedPeer ->
                        when (batch.socketOf(n)) {
                            carrying -> client
                            second?.ticket -> second!!.key
                            else -> return
                        }
                    is SendTarget.ServerReply -> target.to
                }
            send(side, bytes, clientAddress, clock.now().value)
        }

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult =
            when {
                // The server has one socket; the client's tickets are not its own.
                side == Side.Server || ticket == carrying -> receiveAt(into, client)
                ticket == second?.ticket -> receiveAt(into, second!!.key)
                else -> ReceiveResult.Empty
            }

        /** What waits for this end; at the client, what arrived at [address]. */
        private fun receiveAt(
            into: ReceiveBatch,
            address: PeerKey,
        ): ReceiveResult {
            val queue = waiting.getValue(side)
            var got = 0
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val datagram = iterator.next()
                if (side == Side.Client && datagram.at != address) continue
                if (got == into.capacity) break
                iterator.remove()
                into.put(got++, datagram.bytes, datagram.from)
            }
            return if (got > 0) ReceiveResult.Got(got) else ReceiveResult.Empty
        }

        override fun probe(): SocketProbe = SocketProbe.Open

        /** The second socket is on [bind]'s address, as a real socket bound there is, on a port of the link's choosing. */
        override fun open(
            ticket: SocketTicket,
            bind: PeerKey,
            pin: SocketPin,
        ): Beside {
            moves++
            opened += clock.now().value - origin
            val home =
                when (val now = os) {
                    is OsNow.On -> now.network
                    is OsNow.Offline -> socketHome
                }
            val key = bind.withPort(maxOf(client.port, movedTo?.port ?: 0) + 1)
            second = Second(key, home, ticket)
            movedTo = key
            return Beside.Opened(key)
        }

        override fun carry(
            ticket: SocketTicket,
            left: LeftWrites,
        ) {
            val now = second ?: return
            waiting.getValue(Side.Client).removeAll { it.at == client }
            client = now.key
            socketHome = now.home
            carrying = now.ticket
            second = null
            if (strandOnPromote > 0) {
                strandOnPromote--
                dark += client
            }
        }

        override fun close(ticket: SocketTicket) {
            val now = second ?: return
            waiting.getValue(Side.Client).removeAll { it.at == now.key }
            second = null
        }

        override fun close(): SocketClosed = SocketClosed
    }

    private companion object {
        const val PER_MILLE = 1000

        /** Below every range a host draws its own ports from, so it is not the server's either. */
        const val FIRST_CLIENT_PORT = 20_000

        /** How long after the first copy a duplicate arrives: 1 ms, in nanoseconds. */
        const val DUPLICATE_LAG = 1_000_000L

        /** How long after an outage ends what it held is delivered: 40 ms. */
        const val HELD_LAG = 40_000_000L
    }
}
