@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.EntrySet
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkHonours
import com.ditchoom.io.datagram.LinkTells
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.arrivedOn
import com.ditchoom.io.datagram.from
import com.ditchoom.io.datagram.truncated
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos

/**
 * A virtual UDP network on one manual clock: the one fake [DatagramLink] every datagram test shares. [link] makes a socket
 * with a local end; what one sends to another's end arrives [latencyNanos] later, in order, copied from the sender's block into
 * the receiver's, and the network allocates nothing per datagram once its links exist (so a test can measure that a machine or
 * a host does not either).
 *
 * What it does to a datagram, and nothing more: [dropRule] loses it, a datagram over the link's [VirtualDatagramLink.mtu] is refused
 * as too large when it is sent, one to an end no link holds is refused as [DatagramRefusal.PeerRefusal.Unreachable.Host]. Time moves only by [advanceTo].
 *
 * What it models of a route that gets smaller: the limit is checked when the sender's link takes the datagram (the local send
 * refusal, as `EMSGSIZE`) and when a datagram that [ImpairedLink] was holding is let go (a router on the way: [tooLargeOnTheWay]
 * says whether that is a black hole or an ICMP "too big" message). A datagram already handed on to a receiver's ring is NOT
 * touched by a later [VirtualDatagramLink.lowerMtu] or [VirtualDatagramLink.changeRoute]: it has crossed the router. A route change
 * affects what is sent after it only.
 */
class VirtualDatagramNet(
    private val factory: BufferFactory,
    /** How long a datagram is in flight, in nanoseconds on the net's clock; a datagram sent later never arrives earlier. */
    var latencyNanos: Long = 0L,
    private val slots: Int = 64,
    private val slotBytes: Int = 1500,
) {
    /** Decides whether the network loses a datagram it took: [index] counts every datagram taken, from 0. */
    fun interface DropRule {
        fun drops(
            from: PeerKey,
            to: PeerKey,
            index: Int,
        ): Boolean
    }

    var now: Nanos = Nanos(0)
        private set

    var dropRule: DropRule = DropRule { _, _, _ -> false }

    /** What a datagram held on the way meets when the route got smaller than it is: [TooLargeOnTheWay.BlackHole] (default) or a refusal. */
    var tooLargeOnTheWay: TooLargeOnTheWay = TooLargeOnTheWay.BlackHole

    /** Datagrams the network took from a sender, lost ones included. */
    var takenCount: Int = 0
        private set

    /** Datagrams that were lost because [dropRule] said so, or because the receiver's ring was full. */
    var lostCount: Int = 0
        private set

    private val links = HashMap<PeerKey, VirtualDatagramLink>()

    // A peer whose address changed on the way (a NAT rebinding): what its datagrams are seen as, and which end answers to the new one.
    private val seenAs = HashMap<PeerKey, PeerKey>()
    private val answeredBy = HashMap<PeerKey, PeerKey>()
    private val noRoute = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Host)

    /** A socket whose local end is [local], which no open link of this net holds: a closed one gave it up. */
    fun link(local: PeerKey): VirtualDatagramLink {
        val held = links[local]
        check(held == null || held.isClosed) { "a link holds $local already" }
        return VirtualDatagramLink(this, local, factory, slots, slotBytes).also { links[local] = it }
    }

    /**
     * From now on the datagrams the end [real] sends reach their receivers from [appearsAs] (a NAT that gave the peer another
     * address and port), and what is sent to [appearsAs] reaches [real]'s link. [real]'s own datagrams to it are unaffected,
     * so a machine sees the same peer arrive from a new source and must decide for itself whether it is the same peer.
     */
    fun rebind(
        real: PeerKey,
        appearsAs: PeerKey,
    ): Rebound {
        if (real !in links) return Rebound.NoSuchEnd
        if (appearsAs in links) return Rebound.AddressTaken
        seenAs[real] = appearsAs
        answeredBy[appearsAs] = real
        return Rebound.Done
    }

    /** What [rebind] did. */
    sealed interface Rebound {
        data object Done : Rebound

        /** No link holds the end that was to change address. */
        data object NoSuchEnd : Rebound

        /** The new address is another link's own end. */
        data object AddressTaken : Rebound
    }

    /** Moves the clock to [time], which is not before now. */
    fun advanceTo(time: Nanos) {
        require(time.raw >= now.raw) { "time does not go back: ${now.raw} to ${time.raw}" }
        now = time
    }

    /** When the earliest datagram still in flight arrives, or [DatagramWake.Idle] when none is. */
    fun nextDelivery(): DatagramWake {
        var wake = DatagramWake.Idle
        for (link in links.values) wake = wake.earlier(link.nextArrival())
        return wake
    }

    /** Closes every link, which gives its memory back. The factory is the caller's. */
    fun close() {
        for (link in links.values) link.close()
    }

    internal fun submit(
        from: VirtualDatagramLink,
        source: PeerKey,
        to: PeerKey,
        memory: PlatformBuffer,
        offset: Int,
        length: Int,
    ): RecordOutcome {
        val destination = links[to] ?: answeredBy[to]?.let { links[it] } ?: return noRoute
        val seen = seenAs[source] ?: source
        if (length > from.mtu) return from.tooLarge
        val index = takenCount++
        if (dropRule.drops(source, to, index) || !destination.accept(seen, to, memory, offset, length, now.raw + latencyNanos)) {
            lostCount++
        }
        return RecordOutcome.Sent
    }
}

/** What the network does with a datagram that is larger than the route's limit by the time it gets to the router. */
enum class TooLargeOnTheWay {
    /** It vanishes and nobody is told (a router that sends no ICMP, or a filtered one). The sender finds out by its own timer. */
    BlackHole,

    /** It vanishes and the sender's link reads a refusal for that peer ([DatagramRefusal.PeerRefusal.TooLarge.Over] with the route's limit): an ICMP "too big". */
    Refuse,
}

/** One socket of a [VirtualDatagramNet]. */
class VirtualDatagramLink internal constructor(
    private val net: VirtualDatagramNet,
    val local: PeerKey,
    factory: BufferFactory,
    private val slots: Int,
    private val slotBytes: Int,
) : DatagramLink {
    private val block: PlatformBuffer = factory.allocate((slots * slotBytes).bytes)
    private val due = LongArray(slots)
    private val from = Array(slots) { PeerKey.Unknown }
    private val lengths = IntArray(slots)
    private var head = 0
    private var held = 0

    // One result object per count, made once: a pass costs no object, as a real engine's must not.
    private val gots = Array(slots + 1) { ReceiveResult.Got(it) }
    private val tooks = Array(MAX_SEND + 1) { SendResult.Took(it) }

    override val info: LinkInfo =
        LinkInfo
            .Nothing
            .with(LinkFacts.Tells, EntrySet.of(LinkTells.ArrivalAddress, LinkTells.Mark))
            .with(LinkFacts.Honours, EntrySet.of(LinkHonours.Source))

    override val capability = LinkCapability(SendBatching.Multi(16), ReceiveBatching.Multi(16))
    override val waits: LinkWaits = LinkWaits.Callbacks(LoopWake())

    /** The payload the route carries now. Lowering it is free; raising it takes a new route ([changeRoute]), which is a new epoch. */
    var mtu: Int = 1200
        private set
    internal var tooLarge: RecordOutcome = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.TooLarge.Over(mtu.bytes))
        private set

    override var pathEpoch: PathEpoch = PathEpoch.First
        private set

    private val refusals = ArrayDeque<ReceiveResult.PeerRefused>()

    /**
     * The network tells this link, on its next read, that [peer] refused (an ICMP unreachable that came back late, or one
     * forged): [ReceiveResult.PeerRefused]. It is a hint about that peer only; the link goes on delivering the others.
     */
    fun refusePeer(
        peer: PeerKey,
        why: DatagramRefusal.PeerRefusal = DatagramRefusal.PeerRefusal.Unreachable.Port,
    ) {
        refusals.addLast(ReceiveResult.PeerRefused(peer, why))
    }

    /** What a read of this socket does. */
    sealed interface Reads {
        /** Hands over what arrived. */
        data object Deliver : Reads

        /** Fails as [why] says each time, on a socket that is open: a system's error that no engine has a name for. What arrives waits. */
        @Value
        class Fail(
            val why: DatagramRefusal.LinkRefusal.Broken,
        ) : Reads
    }

    /** What reads do from now on. */
    var reads: Reads = Reads.Deliver

    /** How often the link was read. */
    var readCount: Int = 0
        private set

    /** Datagrams that did not fit the receiver's slot and were dropped. */
    var truncatedCount: Int = 0
        private set

    /** Whether [close] ran. */
    var isClosed: Boolean = false
        private set

    fun lowerMtu(bytes: Int) {
        require(bytes in 1..mtu) { "$bytes is not a lower limit than $mtu" }
        setMtu(bytes)
    }

    /** The route under the peers changed: new limit [mtu], new [pathEpoch]. */
    fun changeRoute(mtu: Int) {
        require(mtu >= 1) { "an mtu is at least one byte: $mtu" }
        setMtu(mtu)
        pathEpoch = pathEpoch.next()
    }

    private fun setMtu(bytes: Int) {
        mtu = bytes
        tooLarge = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.TooLarge.Over(bytes.bytes))
    }

    override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(mtu)

    internal fun nextArrival(): DatagramWake = if (held == 0) DatagramWake.Idle else DatagramWake.at(Nanos(due[head]))

    internal fun accept(
        source: PeerKey,
        to: PeerKey,
        memory: PlatformBuffer,
        offset: Int,
        length: Int,
        dueAt: Long,
    ): Boolean {
        if (isClosed || held == slots || length > slotBytes) return false
        val at = (head + held) % slots
        due[at] = dueAt
        from[at] = source
        lengths[at] = length
        copy(memory, offset, length, block, at * slotBytes)
        held++
        return true
    }

    override fun send(records: SendRecords): SendResult {
        if (isClosed) return SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        check(records.count <= MAX_SEND) { "${records.count} records is more than a pass carries ($MAX_SEND)" }
        for (i in 0 until records.count) {
            val source = records.source(i).let { if (it.family == PeerFamily.Unknown) local else it }
            records.settle(i, net.submit(this, source, records.target(i), records.memory, records.offset(i), records.length(i)))
        }
        return tooks[records.count]
    }

    override fun receive(into: ReceiveRecords): ReceiveResult {
        if (isClosed) return ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        readCount++
        when (val now = reads) {
            Reads.Deliver -> Unit
            is Reads.Fail -> return ReceiveResult.Refused(DatagramRefusal.NotNow.ReadFailed(now.why))
        }
        if (refusals.isNotEmpty()) return refusals.removeFirst()
        var n = 0
        while (n < into.capacity && held > 0 && due[head] <= net.now.raw) {
            val length = lengths[head]
            if (length > into.slotBytes) {
                truncatedCount++
                into.truncated(from[head])
            } else {
                val offset = n * into.slotBytes
                copy(block, head * slotBytes, length, into.memory, offset)
                into.fill(n, offset, length)
                into.from(n, from[head])
                into.arrivedOn(n, local)
                into.mark(n, Ecn.NotEct)
                n++
            }
            from[head] = PeerKey.Unknown
            head = (head + 1) % slots
            held--
        }
        return if (n == 0) ReceiveResult.Empty else gots[n]
    }

    override fun forget(peer: PeerKey) = Unit

    /** Closes the socket and gives its memory back; what was in flight to it is lost. */
    override fun close(): LinkClosed {
        if (!isClosed) {
            isClosed = true
            held = 0
            block.freeNativeMemory()
        }
        return LinkClosed.Closed
    }

    private companion object {
        const val MAX_SEND = 256

        /** Copies [length] bytes between two blocks by windowing the source, then puts both windows back. */
        fun copy(
            source: PlatformBuffer,
            sourceAt: Int,
            length: Int,
            target: PlatformBuffer,
            targetAt: Int,
        ) {
            // Both blocks belong to someone else (a host's inbox, a machine's outbox): their position and limit are theirs, and a link
            // leaves them as it found them, as the real engines do.
            val position = source.position()
            val limit = source.limit()
            val targetPosition = target.position()
            val targetLimit = target.limit()
            source.setLimit(source.capacity)
            source.position(sourceAt)
            source.setLimit(sourceAt + length)
            target.setLimit(target.capacity)
            target.position(targetAt)
            target.write(source)
            target.setLimit(targetLimit)
            target.position(targetPosition)
            source.setLimit(limit)
            source.position(position)
        }
    }
}
