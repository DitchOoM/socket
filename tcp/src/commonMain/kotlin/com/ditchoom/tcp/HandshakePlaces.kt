@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.IpAddress
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.jvm.JvmInline

/** Handshakes a server runs at once, and so the places of its [HandshakePlaces]. */
internal const val MAX_PENDING_HANDSHAKES = 1024

/**
 * Whose a connection is, for the share of a server's places one client may keep: an IPv4 address (also as a dual-stack socket reports it), or
 * the first 64 bits of an IPv6 one, which one network's hosts have in common and one host can fill with addresses.
 */
@JvmInline
internal value class ClientKey private constructor(
    private val raw: Long,
) {
    /** Spread over an Int, for a table. */
    fun mixed(): Int {
        val x = raw * -0x61c8864680b583ebL
        return (x xor (x ushr 32)).toInt()
    }

    companion object {
        /** An address the system did not tell: all of them are one client. */
        val Untold = ClientKey(-1L)

        fun v4(bits: Int) = ClientKey((0xffffL shl 32) or (bits.toLong() and 0xffffffffL))

        fun v6(
            hi: Long,
            lo: Long,
        ) = if (hi == 0L && lo ushr 32 == 0xffffL) v4(lo.toInt()) else ClientKey(hi)

        fun of(address: IpAddress): ClientKey =
            when (address) {
                is IpAddress.V4 -> v4(address.bits)
                is IpAddress.V6 -> v6(address.hi, address.lo)
            }
    }
}

/** What a handshake says of the client's bytes while it runs. */
internal interface Arrival {
    /** It waits for bytes of the client's and has none. */
    fun waits()

    /** Bytes of the client's came. */
    fun heard()

    /** Nobody asks: a dial's handshake. */
    object Unwatched : Arrival {
        override fun waits() = Unit

        override fun heard() = Unit
    }
}

/** What a place of [HandshakePlaces] holds. */
internal sealed interface HandshakePlace {
    data object Free : HandshakePlace
}

/** One accepted connection whose handshake is not over, as [HandshakePlaces] holds it. */
internal open class HandshakingClient(
    val from: ClientKey,
) : HandshakePlace,
    Arrival {
    /** Where a connection is on its way; it never goes back. */
    internal enum class Standing {
        /** Accepted, and nothing asked of it yet. */
        Arrived,

        /** The server waits for its first byte. A client that means to connect sends its hello with, or right behind, the last packet of its connect. */
        Silent,

        /** It has sent something. */
        Heard,

        /** Its handshake is done: it waits for the server's collector and is not turned away. */
        Finished,

        /** It made room for another. */
        TurnedAway,

        /** Its place was given back. */
        Over,
    }

    private val standing = AtomicReference(Standing.Arrived)

    /** Its place, and its number in the order of arrival. The accepting side's. */
    internal var place = 0
    internal var number = 0L

    override fun waits() {
        standing.compareAndSet(Standing.Arrived, Standing.Silent).let { }
    }

    override fun heard() {
        move(Standing.Heard) { it < Standing.Heard }.let { }
    }

    /** The handshake is done. False when the connection was turned away meanwhile: it is closed then, not handed on. */
    fun finished(): Boolean = move(Standing.Finished) { it < Standing.Finished }

    fun wasTurnedAway(): Boolean = standing.load() == Standing.TurnedAway

    internal fun isSilent(): Boolean = standing.load() == Standing.Silent

    internal fun isUnfinished(): Boolean = standing.load() < Standing.Finished

    /** Takes its place from it, if it still [stands] as the choice found it. */
    internal fun turnAway(stands: (Standing) -> Boolean): Boolean = move(Standing.TurnedAway, stands)

    internal fun over(): Standing = standing.exchange(Standing.Over)

    private inline fun move(
        to: Standing,
        from: (Standing) -> Boolean,
    ): Boolean {
        while (true) {
            val now = standing.load()
            if (!from(now)) return false
            if (standing.compareAndSet(now, to)) return true
        }
    }
}

/** What an accepted connection was answered. */
internal sealed interface Admission<out C> {
    /** It has a place. */
    data object Placed : Admission<Nothing>

    /** It has the place of [turnedAway], whose handshake its engine ends now. */
    class InPlaceOf<C>(
        val turnedAway: C,
    ) : Admission<C>

    /** It has none and is closed. */
    data object NoRoom : Admission<Nothing>
}

/**
 * The places of a TLS server's handshakes, and who gets one when all are taken: **clients that say nothing cannot keep out the ones that do,
 * and no address keeps more than its share from the others.**
 *
 * While a place is free every connection gets one. When none is, the address with the most places decides:
 *
 * - It has more than an eighth: its oldest silent connection makes room, and with no silent one its oldest unfinished, unless the newcomer's
 *   address has its own share already. That one replaces its own oldest silent connection, or is turned away.
 * - No address has more than its share: the oldest silent connection of all makes room; with no silent one the newcomer is turned away.
 *
 * Why the oldest silent one: a client sends its hello at once, so of all that wait it is the one least likely to come. A connection that has
 * spoken makes no room for another of its own address: under more honest clients than places, each would lose its place to the next
 * and none would finish. Behind a proxy every client has one address, and there the silent ones still make room.
 *
 * It costs no thread and no timer, 4 to 8 KiB for a listener, and nothing is looked at before the last place is taken.
 *
 * [admit] and [ended] are the accepting side's, one call at a time; [leave] is any thread's.
 */
internal class HandshakePlaces<C : HandshakingClient>(
    private val max: Int = MAX_PENDING_HANDSHAKES,
    /** Hears how many connections were turned away, in all exactly as many as were: see [TurnedAwayCount]. */
    told: (count: Int) -> Unit,
) {
    /** Every one that is not free is a [C]: only [admit] takes one. */
    private val places = AtomicArray<HandshakePlace>(max) { HandshakePlace.Free }
    private val taken = AtomicInt(0)

    /** Turned away, and their sockets not closed yet: they hold descriptors past [max], so they are bounded too. */
    private val leaving = AtomicInt(0)
    private val share = maxOf(1, max / SHARES)
    private val turnedAway = TurnedAwayCount(told)
    private var next = 0
    private var arrivals = 0L

    /** Made when the last place was taken for the first time. */
    private val choice by lazy(LazyThreadSafetyMode.NONE) { Choice() }

    fun admit(newcomer: C): Admission<C> {
        newcomer.number = arrivals++
        // Only this side takes a place, so one it finds free stays free until it does.
        while (taken.load() < max) {
            for (i in 0 until max) {
                val at = (next + i) % max
                if (places.loadAt(at) === HandshakePlace.Free) {
                    next = (at + 1) % max
                    take(at, newcomer)
                    taken.addAndFetch(1).let { }
                    return Admission.Placed
                }
            }
        }
        turnedAway.one()
        // Every pass that ends here without an answer saw its choice move on by itself: it spoke, finished or left.
        while (leaving.load() < share) {
            when (val chosen = choice.make(newcomer)) {
                Chosen.Nobody -> return Admission.NoRoom
                is Chosen.One ->
                    if (chosen.client.turnAway(chosen.stands)) {
                        leaving.addAndFetch(1).let { }
                        take(chosen.client.place, newcomer)
                        return Admission.InPlaceOf(chosen.client)
                    }
            }
        }
        return Admission.NoRoom
    }

    private fun take(
        at: Int,
        client: C,
    ) {
        client.place = at
        places.storeAt(at, client)
    }

    /** [client]'s handshake is over, handed on or not, and its socket is somebody else's or closed. Once for each that was admitted. */
    fun leave(client: C) {
        if (client.over() == HandshakingClient.Standing.TurnedAway) {
            leaving.addAndFetch(-1).let { }
            return
        }
        // The place first: the accepting side looks for one as soon as the count says there is one.
        places.storeAt(client.place, HandshakePlace.Free)
        if (taken.decrementAndFetch() == max / 2) turnedAway.calm()
    }

    /** The listener ended: what was not told of yet is. */
    fun ended() = turnedAway.calm()

    private sealed interface Chosen<out C> {
        data object Nobody : Chosen<Nothing>

        class One<C>(
            val client: C,
            val stands: (HandshakingClient.Standing) -> Boolean,
        ) : Chosen<C>
    }

    /** Who makes room, looked for in one pass over the places and one over the clients found there. */
    private inner class Choice {
        /** By address: the place of its first connection, plus one; 0 where no address is. A power of two, at least twice [max]. */
        private val firstOf = IntArray((max * 2 - 1).takeHighestOneBit() * 2)

        /** By the place of an address's first connection: how many it has. */
        private val countAt = IntArray(max)

        /** By place: the place of its address's first connection. */
        private val groupOf = IntArray(max)

        /** The places as this choice found them: free again after it, so that no connection is kept. */
        private val found = Array<HandshakePlace>(max) { HandshakePlace.Free }

        fun make(newcomer: C): Chosen<C> {
            try {
                return chosenFor(newcomer)
            } finally {
                found.fill(HandshakePlace.Free)
            }
        }

        private fun chosenFor(newcomer: C): Chosen<C> {
            firstOf.fill(0)
            countAt.fill(0)
            var most = NONE
            var newcomers = NONE
            for (i in 0 until max) {
                val by = places.loadAt(i)
                found[i] = by
                if (by !is HandshakingClient) continue
                val group = groupOf(by.from, i)
                groupOf[i] = group
                countAt[group]++
                if (most == NONE || countAt[group] > countAt[most]) most = group
                if (by.from == newcomer.from) newcomers = group
            }
            if (most == NONE) return Chosen.Nobody
            if (countAt[most] <= share) return oldestSilent { true }
            val biggest = oldestSilent { groupOf[it] == most }
            return when {
                biggest is Chosen.One -> biggest
                newcomers == NONE || countAt[newcomers] < share -> oldest({ groupOf[it] == most }, UNFINISHED) { it.isUnfinished() }
                else -> oldestSilent { groupOf[it] == newcomers }
            }
        }

        private fun groupOf(
            from: ClientKey,
            place: Int,
        ): Int {
            var at = from.mixed() and (firstOf.size - 1)
            while (true) {
                val first = firstOf[at]
                if (first == 0) {
                    firstOf[at] = place + 1
                    return place
                }
                if ((found[first - 1] as HandshakingClient).from == from) return first - 1
                at = (at + 1) and (firstOf.size - 1)
            }
        }

        private inline fun oldestSilent(among: (Int) -> Boolean): Chosen<C> = oldest(among, SILENT) { it.isSilent() }

        private inline fun oldest(
            among: (Int) -> Boolean,
            noinline stands: (HandshakingClient.Standing) -> Boolean,
            standsNow: (HandshakingClient) -> Boolean,
        ): Chosen<C> {
            var oldest: HandshakePlace = HandshakePlace.Free
            for (i in 0 until max) {
                val one = found[i]
                if (one !is HandshakingClient || !among(i) || !standsNow(one)) continue
                if (oldest !is HandshakingClient || one.number < oldest.number) oldest = one
            }
            // What is in a place came through [admit].
            @Suppress("UNCHECKED_CAST")
            return if (oldest is HandshakingClient) Chosen.One(oldest as C, stands) else Chosen.Nobody
        }
    }

    private companion object {
        /** One address keeps an eighth of the places from the others, as it does of a QUIC server's handshakes. */
        const val SHARES = 8
        const val NONE = -1
        val SILENT: (HandshakingClient.Standing) -> Boolean = { it == HandshakingClient.Standing.Silent }
        val UNFINISHED: (HandshakingClient.Standing) -> Boolean = { it < HandshakingClient.Standing.Finished }
    }
}

/**
 * Connections turned away, told in few words however many there are: the first at once, then two, four, eight and so on together, and the rest
 * when it is over. What is told adds up to exactly what was counted. Any thread.
 */
internal class TurnedAwayCount(
    private val told: (count: Int) -> Unit,
) {
    private val untold = AtomicInt(0)
    private val tellAt = AtomicInt(1)

    fun one() {
        val due = tellAt.load()
        if (untold.addAndFetch(1) < due) return
        tellAt.compareAndSet(due, minOf(due * 2, LARGEST)).let { }
        tell()
    }

    /** Places are free again, or the listener ended. */
    fun calm() {
        tellAt.store(1)
        tell()
    }

    private fun tell() {
        val count = untold.exchange(0)
        if (count > 0) told(count)
    }

    private companion object {
        const val LARGEST = 1 shl 20
    }
}
