package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import kotlin.jvm.JvmInline

/**
 * What a link is, as keyed facts built once when the link opens. A fact a link does not state answers its [LinkFact.unsaid] value, so a
 * read is never null and a new fact never breaks a link that was written before it existed. Read it at setup (a protocol that needs
 * multicast checks [LinkTells] and [LinkHonours] before it runs), not per datagram.
 */
@InternalIoApi
class LinkInfo private constructor(
    private val facts: Array<LinkFact<*>>,
    private val values: Array<Any>,
) {
    /** What this link says of [fact], or the fact's own [LinkFact.unsaid] when it says nothing. */
    @Suppress("UNCHECKED_CAST")
    operator fun <T : Any> get(fact: LinkFact<T>): T {
        for (i in facts.indices) if (facts[i] === fact) return values[i] as T
        return fact.unsaid
    }

    /** Collects what a link states about itself. A fact put twice keeps the last value. */
    class Builder {
        private val facts = ArrayList<LinkFact<*>>()
        private val values = ArrayList<Any>()

        fun <T : Any> put(
            fact: LinkFact<T>,
            value: T,
        ): Builder {
            val at = facts.indexOfFirst { it === fact }
            if (at >= 0) {
                values[at] = value
            } else {
                facts += fact
                values += value
            }
            return this
        }

        fun build(): LinkInfo = LinkInfo(facts.toTypedArray(), values.toTypedArray())
    }

    override fun toString(): String = facts.indices.joinToString(prefix = "LinkInfo(", postfix = ")") { "${facts[it].name}=${values[it]}" }

    @InternalIoApi
    companion object {
        /** A link that states nothing: every read answers the fact's unsaid value. */
        val Nothing: LinkInfo = LinkInfo(emptyArray(), emptyArray())
    }
}

/** One kind of statement a link can make about itself: its [name] (for diagnostics) and what a link that says nothing means by it, [unsaid]. */
@InternalIoApi
class LinkFact<T : Any>(
    val name: String,
    val unsaid: T,
)

/** The facts links state. Each is an object so a link and its reader share one key. */
@InternalIoApi
object LinkFacts {
    /** The per-datagram facts the link fills in its [ReceiveRecords] setters. */
    val Tells: LinkFact<EntrySet<LinkTells>> = LinkFact("tells", EntrySet.none())

    /** The send options and record fields the link obeys. */
    val Honours: LinkFact<EntrySet<LinkHonours>> = LinkFact("honours", EntrySet.none())

    /** What the link does when its peer's host answers "port unreachable". */
    val EarlyRefusal: LinkFact<EarlyRefusal> = LinkFact("earlyRefusal", com.ditchoom.io.datagram.EarlyRefusal.NotGiven)

    /** Which address families the socket takes. */
    val Families: LinkFact<LinkFamilies> = LinkFact("families", LinkFamilies.Unsaid)

    /** Whether the link can join multicast groups, and what the application has to have for them to arrive. */
    val Groups: LinkFact<LinkGroupReach> = LinkFact("groups", LinkGroupReach.NotAGroupLink)

    /** Whether a datagram that asks for nothing itself may be cut on the way. */
    val Fragmentation: LinkFact<LinkFragmentation> = LinkFact("fragmentation", LinkFragmentation.Unsaid)
}

/** The per-datagram facts a link fills. May grow: test with `in`, never `when`. */
@InternalIoApi
enum class LinkTells {
    ArrivalAddress,
    ArrivalInterface,
    Group,
    Mark,
    HopLimit,
}

/** The send options and record fields a link obeys. May grow: test with `in`, never `when`. */
@InternalIoApi
enum class LinkHonours {
    Source,
    Mark,
    HopLimit,
    Dscp,
    Via,

    /** Per datagram. A link without it sends every datagram as its own setting says; no system varies it for IPv4. */
    Fragmentation,
    Segments,

    /** The interface of a datagram to a multicast group. A link with [Via] has this too. */
    GroupVia,

    /** The hop limit of a datagram to a multicast group. A link with [HopLimit] has this too. */
    GroupHopLimit,
}

/**
 * Whether a link can join multicast groups. May grow: match the ones you handle and use `else`. What a platform wants of the application is said here and not by a refusal where the platform
 * itself says nothing: it takes the join and lets no datagram through.
 */
@InternalIoApi
enum class LinkGroupReach {
    /** The link was not opened as one that joins groups, or its engine has none. */
    NotAGroupLink,

    /** What is sent to a group the link joined arrives, and each datagram says which group it was sent to ([LinkTells.Group]). */
    Ready,

    /** Android: the Wi-Fi driver drops multicast unless the application holds a `WifiManager.MulticastLock`. */
    NeedsMulticastLock,

    /** iOS, tvOS, watchOS: the multicast networking entitlement, and the user's local network permission. */
    NeedsEntitlement,

    /**
     * What is sent to a group the link joined arrives, and no datagram says that it was sent to one: [LinkTells.Group] is missing, as on the
     * JDK's channel. A protocol that tells a group's datagrams from others (mDNS) cannot be served by the link.
     */
    ReadyUntold,
}

/** The address families a link's socket takes. Closed. */
@InternalIoApi
enum class LinkFamilies {
    /** The link does not say. */
    Unsaid,
    V4,
    V6,

    /** One socket serves both (dual stack). */
    Both,
}

/**
 * What a link does when its peer's host answers a datagram with "port unreachable". The answer is a hint: the guarantee that a
 * dead peer is noticed is the timeout of whatever sits above the link, which every engine meets the same way. A hint only lets the layer
 * above give up earlier, so a platform that keeps it to itself loses nothing but that head start.
 */
@InternalIoApi
sealed interface EarlyRefusal {
    /** The socket reports the error: a send after it is refused as [DatagramRefusal.PeerRefusal.Unreachable.Port]. */
    data object OnALaterSend : EarlyRefusal

    /**
     * The platform raises the error only on a read of the socket (Windows' JDK channel): every send is taken, and the read that meets
     * the error carries nothing, so no send of the link ever says it.
     */
    data object OnARead : EarlyRefusal

    /** The platform keeps the error until its connection ends: every datagram is taken and a read has nothing. */
    data object NotGiven : EarlyRefusal
}

/**
 * A set of the entries of one enum, as a bare `Int`: the type of the [LinkFact]s that list what a link tells or obeys, so no raw collection
 * is in the shape. The entries of an enum that grows are appended, so a bit stays what it was.
 */
@InternalIoApi
@JvmInline
value class EntrySet<E : Enum<E>> private constructor(
    private val bits: Int,
) {
    operator fun contains(entry: E): Boolean = bits and (1 shl entry.ordinal) != 0

    operator fun plus(entry: E): EntrySet<E> = EntrySet(bits or (1 shl entry.ordinal))

    override fun toString(): String = "EntrySet($bits)"

    @InternalIoApi
    companion object {
        fun <E : Enum<E>> none(): EntrySet<E> = EntrySet(0)

        fun <E : Enum<E>> of(vararg entries: E): EntrySet<E> {
            var set = none<E>()
            for (entry in entries) set += entry
            return set
        }
    }
}
