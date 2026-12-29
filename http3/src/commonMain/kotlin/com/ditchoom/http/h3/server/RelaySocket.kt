@file:OptIn(
    ExperimentalDatagramApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalAtomicApi::class,
    InternalIoApi::class,
    EngineApi::class,
)

package com.ditchoom.http.h3.server

import com.ditchoom.address.IpFamily
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.tunnel.RateAnswer
import com.ditchoom.http.h3.tunnel.RelayPeer
import com.ditchoom.http.h3.tunnel.TunnelRateGate
import com.ditchoom.http.h3.tunnel.UdpRelayLimits
import com.ditchoom.http.h3.tunnel.UdpRelaySenderStep
import com.ditchoom.http.h3.tunnel.UdpTunnelRate
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ConcurrentReceiveException
import com.ditchoom.io.datagram.DatagramDrop
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.DatagramSendException
import com.ditchoom.udp.DatagramSendOptions
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Somebody who wrote to a relay's socket, whose address the proxy may send to, and who was heard from lately. Only [RelaySocket] makes one,
 * out of a datagram it received, and [RelaySocket.send] takes nothing else: that is why nobody can aim a relay at an address of their choice.
 */
internal sealed class RelaySender(
    address: SocketAddress,
    quarterId: Long,
) : RelayPeer(address, quarterId) {
    /** Whether it wrote again after something was sent to it. That is no proof that it received it: whoever forges one datagram forges two. */
    abstract fun hasAnswered(): Boolean
}

/** Whether the proxy has anything to do with an address. */
internal enum class RelayVerdict { Allowed, Refused }

internal fun interface RelayJudge {
    /** Asked once about each new sender, before anything of it is passed on or remembered. It may take its time: the others are heard meanwhile. */
    suspend fun judge(sender: SocketAddress): RelayVerdict
}

/** What became of a datagram for a sender. */
internal enum class RelaySent {
    Sent,

    /** The socket had no room, or did not take it. */
    Dropped,

    /** The sender has to write again first. */
    OverAllowance,

    /** It is remembered no more. */
    Forgotten,

    /** The socket is over. */
    Closed,
}

/** Told what a [RelaySocket] receives and forgets, by any of its coroutines. */
internal interface RelayListener {
    /** Whether a datagram of somebody new at [from] could be passed on at all. Asked before it counts as one. */
    fun mayCall(from: SocketAddress): Boolean

    /** A datagram of [sender]'s, lent for the call. */
    fun received(
        sender: RelaySender,
        payload: ReadBuffer,
    )

    /** [step] became of the one at [address]. */
    fun sender(
        address: SocketAddress,
        step: UdpRelaySenderStep,
    )

    /** Nothing can be sent to [sender] any more. */
    fun forgotten(sender: RelaySender)
}

/**
 * The public socket of a relay, and all of the rule that nobody can be aimed at (the draft leaves it to the proxy, sections 8.1 and 9):
 *
 * - something is sent only to a [RelaySender], and one exists only for an address a datagram came from, once the [judge] allowed it;
 * - until it has written again after that, it gets at most [TIMES_RECEIVED] times what came from it, headers counted (as RFC 9000 section 8
 *   has it for an address that is not validated), and later at most [ROOM] octets for each time it writes;
 * - it is forgotten after `senderSilence` without a word of its own, whatever is sent to it;
 * - at most `senders` are remembered. A new one takes the place of one that never wrote again, or else of the one that is silent longest, but
 *   never of one that showed that it receives what is sent to it: it uses the QUIC connection id it was given ([QuicPacketIds]).
 *
 * A source address can be forged, and the client behind the relay may be the forger's friend: it knows every octet it sends, so nothing in a
 * datagram proves an address against the two of them. What they gain is bounded by what the client itself sends:
 * `docs/docs/http3/udp-relay.md`. The proof is worth something against a stranger, and there it keeps places.
 *
 * One coroutine [receive]s, one [judges] and one [forgetsTheSilent]; any thread may [send] and [find]. Once they have ended, [over] gives
 * back what nobody judged. A datagram of a known sender allocates nothing.
 */
internal class RelaySocket(
    private val channel: AnyPeerDatagramChannel,
    private val limits: UdpRelayLimits,
    private val quarterId: Long,
    private val judge: RelayJudge,
    private val clock: Clock,
    private val factory: BufferFactory,
) {
    private val silence = limits.senderSilence.inWholeNanoseconds
    private val senders = AtomicReference<List<Remembered>>(emptyList())
    private val news = TunnelRateGate(UdpTunnelRate.PerSecond.of(limits.newSendersPerSecond, Int.MAX_VALUE.bytes))
    private val letIn = AtomicLong(0)
    private val refusals = AtomicLong(0)

    /** First words, the oldest first, each until it is judged. Put in by who [receive]s, taken out by who [judges]. */
    private val waiting = AtomicReference<List<FirstWord>>(emptyList())

    /** Something was added to [waiting]. */
    private val more = Channel<Unit>(Channel.CONFLATED)

    /** Senders let in so far. */
    val sendersLetIn: Long get() = letIn.load()

    /** Datagrams of unknown senders that were dropped. */
    val refused: Long get() = refusals.load()

    /** How many are remembered. */
    val size: Int get() = senders.load().size

    /** Lends [found] the sender at the address of these bits, in the form [com.ditchoom.http.h3.tunnel.AddressForm] reads them, or answers [nobody]'s. */
    inline fun <R> find(
        hi: Long,
        lo: Long,
        port: Int,
        found: (RelaySender) -> R,
        nobody: () -> R,
    ): R {
        val known = known()
        for (i in known.indices) if (known[i].isAt(hi, lo, port)) return found(known[i])
        return nobody()
    }

    internal fun known(): List<RelaySender> = senders.load()

    /** Sends [payload] to [to] when the rule allows it. */
    fun send(
        to: RelaySender,
        payload: ReadBuffer,
    ): RelaySent {
        when (to) {
            is Remembered ->
                when (to.take(payload, clock.now().raw, silence)) {
                    Allowance.Enough -> Unit
                    Allowance.Spent -> return RelaySent.OverAllowance
                    Allowance.Forgotten -> return RelaySent.Forgotten
                }
        }
        val sent =
            try {
                channel.send(to.address, payload, NEVER_FRAGMENTED)
            } catch (_: DatagramSendException) {
                // The system refused this address: the others' datagrams still go.
                DatagramSend.Dropped.PathGone
            }
        return when (sent) {
            DatagramSend.Sent -> RelaySent.Sent
            is DatagramSend.Dropped ->
                when (sent.reason) {
                    DatagramDrop.Closed -> RelaySent.Closed
                    DatagramDrop.PathGone, DatagramDrop.Full, DatagramDrop.TooBig -> RelaySent.Dropped
                }
        }
    }

    /** Hands everything that arrives from a known sender to [to], until the socket is over, and answers why. Who is new waits for [judges]. */
    suspend fun receive(to: RelayListener): End {
        val handler =
            DatagramHandler { datagram ->
                if (!fromKnown(datagram.peer, datagram.unguarded(), to)) firstWord(datagram, to)
            }
        while (true) {
            when (val step = channel.receiveStep(handler)) {
                ReceiveStep.Delivered -> Unit
                is DatagramReceipt.Closed -> return step.end
                ReceiveStep.Overlapped -> throw ConcurrentReceiveException()
            }
        }
    }

    private fun fromKnown(
        from: SocketAddress,
        payload: ReadBuffer,
        to: RelayListener,
    ): Boolean {
        val known = senders.load()
        for (i in known.indices) {
            if (known[i].address != from) continue
            // One that is forgotten at this very moment is new again.
            if (!known[i].wrote(payload, clock.now().raw, silence)) return false
            to.received(known[i], payload)
            return true
        }
        return false
    }

    /** Copies what somebody new wrote, to be passed on once it is judged. */
    private fun firstWord(
        datagram: ReceivedDatagram,
        to: RelayListener,
    ) {
        val from = datagram.peer
        val seen = waiting.load()
        // More of one that waits already is no new sender: a QUIC client's first flight may be two datagrams.
        val isMore = seen.any { it.from == from }
        if (seen.size >= MOST_WAITING || !to.mayCall(from) || !isMore && news.ask(0, clock.now().raw) == RateAnswer.TooFast) {
            refusals.addAndFetch(1L).let { }
            return
        }
        val payload = datagram.unguarded()
        val word = factory.allocate(payload.remaining().coerceAtLeast(1).bytes)
        word.write(payload)
        word.resetForRead()
        val new = FirstWord(from, word)
        while (true) {
            val before = waiting.load()
            if (waiting.compareAndSet(before, before + new)) break
        }
        more.trySend(Unit)
    }

    /** Judges whoever is new, one after the other, as long as it is not cancelled. */
    suspend fun judges(to: RelayListener) {
        while (true) {
            judgeWaiting(to)
            more.receive()
        }
    }

    /** Judges those who wait now. */
    internal suspend fun judgeWaiting(to: RelayListener) {
        while (true) {
            val first = waiting.load().firstOrNull() ?: return
            judged(first, to)
            while (true) {
                val before = waiting.load()
                if (waiting.compareAndSet(before, before.drop(1))) break
            }
            first.word.freeIfNeeded()
        }
    }

    /** Gives back the words nobody judged. Nobody receives or judges any more. */
    fun over() {
        for (word in waiting.exchange(emptyList())) word.word.freeIfNeeded()
    }

    private suspend fun judged(
        new: FirstWord,
        to: RelayListener,
    ) {
        // Its first datagram was judged while this one waited.
        if (fromKnown(new.from, new.word, to)) return
        if (judge.judge(new.from) == RelayVerdict.Refused) {
            refusals.addAndFetch(1L).let { }
            return to.sender(new.from, UdpRelaySenderStep.Refused)
        }
        val sender = Remembered(new.from, quarterId, new.word.remaining(), clock.now().raw)
        when (val entry = remember(sender)) {
            Entry.Full -> {
                refusals.addAndFetch(1L).let { }
                return
            }
            is Entry.InPlaceOf -> forget(entry.other, to)
            Entry.Free -> Unit
        }
        letIn.addAndFetch(1L).let { }
        to.sender(new.from, UdpRelaySenderStep.LetIn)
        to.received(sender, new.word)
    }

    private fun remember(sender: Remembered): Entry {
        while (true) {
            val seen = senders.load()
            // The same address once more: gone but not swept yet, or on another interface, whose link the wire has no word for.
            val same = seen.firstOrNull { it.key == sender.key }
            val out =
                when {
                    same != null -> if (same.forgetIfSilent(clock.now().raw, silence)) Entry.InPlaceOf(same) else Entry.Full
                    seen.size < limits.senders -> Entry.Free
                    else -> placeOfOneIn(seen)
                }
            val left =
                when (out) {
                    Entry.Full -> return out
                    Entry.Free -> seen
                    is Entry.InPlaceOf -> seen - out.other
                }
            if (senders.compareAndSet(seen, left + sender)) return out
        }
    }

    /**
     * The place somebody new gets when all are taken: each is asked once, in the order they go, and [Remembered.letGo] alone decides. So one
     * that shows this very moment that it receives is passed over, and nothing here waits for another answer.
     */
    private fun placeOfOneIn(full: List<Remembered>): Entry {
        val now = clock.now().raw
        // Who never wrote again goes first, and of those alike the one that is silent longest.
        val (answered, others) = full.partition { it.hasAnswered() }
        val first = (longestSilent(others) + longestSilent(answered)).firstOrNull { it.letGo(now, silence) } ?: return Entry.Full
        return Entry.InPlaceOf(first)
    }

    /** [senders], the one that is silent longest first, as it is now: they go on writing while they are put in order. */
    private fun longestSilent(senders: List<Remembered>): List<Remembered> =
        senders.map { it to it.lastWrote }.sortedBy { it.second }.map { it.first }

    private fun forget(
        sender: Remembered,
        to: RelayListener,
    ) {
        sender.forget()
        to.forgotten(sender)
        to.sender(sender.address, UdpRelaySenderStep.Forgotten)
    }

    /** Gives up the memory of whoever was silent too long, as long as it is not cancelled. Nothing is sent to such a one even before. */
    suspend fun forgetsTheSilent(to: RelayListener) {
        while (true) {
            val now = clock.now().raw
            val oldest = senders.load().minOfOrNull { it.lastWrote } ?: now
            if (oldest + silence > now) {
                clock.sleepUntil(Nanos(oldest + silence))
            } else {
                forgetSilent(now, to)
            }
        }
    }

    internal fun forgetSilent(
        now: Long,
        to: RelayListener,
    ) {
        while (true) {
            val seen = senders.load()
            val gone = seen.filter { it.forgetIfSilent(now, silence) }
            if (gone.isEmpty()) return
            if (!senders.compareAndSet(seen, seen - gone.toSet())) continue
            for (sender in gone) {
                to.forgotten(sender)
                to.sender(sender.address, UdpRelaySenderStep.Forgotten)
            }
            return
        }
    }

    /** What came of making room for a sender. */
    private sealed interface Entry {
        data object Free : Entry

        class InPlaceOf(
            val other: Remembered,
        ) : Entry

        data object Full : Entry
    }

    /** What somebody new at [from] wrote, who is not judged yet. */
    private class FirstWord(
        val from: SocketAddress,
        val word: PlatformBuffer,
    )

    private companion object {
        /** RFC 9298 section 3.1: no fragmentation on the way. */
        val NEVER_FRAGMENTED = DatagramSendOptions.Default.withFragmentation(Fragmentation.Forbidden)

        /** The first words that wait at once; one more is dropped, as in a full socket. */
        const val MOST_WAITING = 16
    }
}

/** What a sender's memory says to a datagram for it. */
private enum class Allowance { Enough, Spent, Forgotten }

/** The one kind of [RelaySender] there is, and nobody but this file can make it. */
private class Remembered(
    address: SocketAddress,
    quarterId: Long,
    octets: Int,
    now: Long,
) : RelaySender(address, quarterId) {
    /** The headers of a packet to or from it with UDP in it, the least one costs whoever gets it. */
    private val headers = if (address.ip.unmapped().family == IpFamily.V6) V6_HEADERS else V4_HEADERS
    private val stage = AtomicInt(KNOCKED)

    /** The octets that may still be sent to it, or [FORGOTTEN]: for good, and the one word that decides. */
    private val room = AtomicLong(cost(octets) * TIMES_RECEIVED)
    private val heard = AtomicLong(now)

    /** The QUIC connection id it was given last, or [QuicPacketIds.NONE]. */
    private val given = AtomicLong(QuicPacketIds.NONE)

    val lastWrote: Long get() = heard.load()

    override fun hasAnswered(): Boolean = stage.load().let { it == ANSWERED || it == PROVEN }

    /** It wrote [payload]. Answers false when it is remembered no more. */
    fun wrote(
        payload: ReadBuffer,
        now: Long,
        silence: Long,
    ): Boolean {
        if (wasSilent(now, silence)) return false
        if (stage.load() == TOLD) stage.compareAndSet(TOLD, ANSWERED).let { }
        if (stage.load() == ANSWERED && QuicPacketIds.isTo(given.load(), payload)) stage.compareAndSet(ANSWERED, PROVEN).let { }
        val answered = hasAnswered()
        while (true) {
            val seen = room.load()
            if (seen == FORGOTTEN) return false
            val more = if (answered) ROOM else minOf(seen + cost(payload.remaining()) * TIMES_RECEIVED, ROOM)
            if (room.compareAndSet(seen, more)) break
        }
        heard.store(now)
        return true
    }

    /** Takes what sending [payload] costs. */
    fun take(
        payload: ReadBuffer,
        now: Long,
        silence: Long,
    ): Allowance {
        if (wasSilent(now, silence)) return Allowance.Forgotten
        val cost = cost(payload.remaining())
        while (true) {
            val seen = room.load()
            if (seen == FORGOTTEN) return Allowance.Forgotten
            if (seen < cost) return Allowance.Spent
            if (room.compareAndSet(seen, seen - cost)) break
        }
        if (stage.load() != PROVEN) {
            val id = QuicPacketIds.chosenIn(payload)
            if (id != QuicPacketIds.NONE) given.store(id)
        }
        if (stage.load() == KNOCKED) stage.compareAndSet(KNOCKED, TOLD).let { }
        return Allowance.Enough
    }

    fun isForgotten(
        now: Long,
        silence: Long,
    ): Boolean = room.load() == FORGOTTEN || wasSilent(now, silence)

    private fun wasSilent(
        now: Long,
        silence: Long,
    ): Boolean = now - heard.load() >= silence

    fun forget() = room.store(FORGOTTEN)

    /** Gives its place up to somebody new. Answers false when it showed that it receives, and it keeps its place. */
    fun letGo(
        now: Long,
        silence: Long,
    ): Boolean {
        while (true) {
            if (forgetIfSilent(now, silence)) return true
            val seen = stage.load()
            if (seen == PROVEN) return false
            if (!stage.compareAndSet(seen, OUT)) continue
            forget()
            return true
        }
    }

    /** Whether it is over now, for its silence. */
    fun forgetIfSilent(
        now: Long,
        silence: Long,
    ): Boolean = isForgotten(now, silence).also { if (it) forget() }

    private fun cost(octets: Int): Long = octets.toLong() + headers

    private companion object {
        /** It wrote, and nothing was sent to it. */
        const val KNOCKED = 0

        /** Something was sent to it. */
        const val TOLD = 1

        /** It wrote after that. */
        const val ANSWERED = 2

        /** It wrote to the connection id it was given: it receives what is sent to it. */
        const val PROVEN = 3

        /** Somebody new has its place. */
        const val OUT = 4

        const val FORGOTTEN = -1L

        const val V4_HEADERS = 28
        const val V6_HEADERS = 48
    }
}

/** How often over what came from somebody who has not written again yet may be sent to it. */
private const val TIMES_RECEIVED = 3

/** What may be sent to one who wrote again before it does so once more: more than a connection of 100 Mbit a second has under way in 80 ms. */
private const val ROOM = 1_048_576L
