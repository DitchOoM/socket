package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.observe.LoopOnly
import com.ditchoom.quic.quiche.isWildcard
import com.ditchoom.transport.loop.Nanos

/** Whether the host still has an address on an interface that is up. */
internal fun interface HostAddresses {
    fun has(address: PathKey): HostHas
}

/** What [HostAddresses.has] found. */
internal enum class HostHas {
    Has,
    Gone,

    /** The interfaces could not be listed: the address is kept. */
    Unknown,
}

/**
 * Arm A as a planner: a wildcard listener gets a socket bound to each local address its clients reach it on, up to
 * [SocketBounds.members], because a reply from a socket bound to its source costs Darwin half what the wildcard's named
 * source costs and does not serialize across threads. The first datagram the wildcard reads on an address with no member
 * asks for one; an IPv6 link-local address never gets one ([OpenRefused.Unscoped]: it needs a scope a member is not bound
 * with). After a platform refusal no member is asked for until [SocketBounds.retry] passed. A full set gives up the places
 * of members whose addresses the host no longer has ([Retired.AddressGone]), asked of [host] only then; with none to give
 * up the set stays full ([OpenRefused.SetFull]), retried as a refusal is. Members live by their address, never by a
 * lease: [validated] and [gone] are not theirs. Loop thread.
 */
@LoopOnly
internal class PerLocalAddress(
    private val bounds: SocketBounds,
    private val host: HostAddresses,
) : SocketPlanner {
    override val arrivals: Arrivals get() = Arrivals.Heard

    /** The members opened, by address, and the ticket each was published as. */
    private val members = ArrayList<Member>()

    /** Retirements asked for and not yet answered, then the one open waiting. */
    private val retiring = ArrayList<PlannerAsk.Retire>()
    private var opening: Opening = Opening.None

    /** When the last open was refused, while one counts. */
    private var refused: Refusal = Refusal.None

    /** The last arrival found to have a member or an open asked: the rest of its run is not looked at again. */
    private var served: ArrivedOn = ArrivedOn.Unreported

    /** The opens not asked for or refused, by kind. */
    val refusals = OpenRefusals()

    /** The members held now. */
    val size: Int get() = members.size

    override fun arrived(
        on: SocketScope,
        to: ArrivedOn,
        from: PathKey,
        now: Nanos,
    ) {
        if (to === served) return
        val address =
            when (to) {
                is ArrivedOn.At -> to.local
                is ArrivedOn.Unreported -> return
            }
        when (on) {
            is SocketScope.Wildcard -> Unit
            // A member's or a connected socket's datagrams are already on a socket of their own.
            is SocketScope.Local, is SocketScope.Tuple -> return
        }
        if (address.isWildcard()) return
        if (memberAt(address) || pendingAt(address)) {
            served = to
            return
        }
        if (address.isLinkLocal()) return refusals.count(OpenRefused.Unscoped)
        when (val was = refused) {
            is Refusal.At -> if (now.value - was.at.value < bounds.retry.nanos) return refusals.count(OpenRefused.Backoff)
            is Refusal.None -> Unit
        }
        if (members.size - retiring.size >= bounds.members && !retireGone()) {
            refused = Refusal.At(now)
            return refusals.count(OpenRefused.SetFull)
        }
        opening = Opening.Asked(PlannerAsk.Open(SocketScope.Local(address), SocketTicket.FIRST), address)
        served = to
    }

    override fun validated(
        tuple: SocketScope.Tuple,
        now: Nanos,
    ) = Unit

    override fun gone(
        tuple: SocketScope.Tuple,
        now: Nanos,
    ) = Unit

    override fun next(now: Nanos): PlannerAsk {
        if (retiring.isNotEmpty()) return retiring[0]
        return when (val open = opening) {
            is Opening.Asked -> open.ask
            is Opening.None -> PlannerAsk.Nothing
        }
    }

    override fun answered(
        ask: PlannerAsk.Act,
        answer: PlannerAnswer,
        now: Nanos,
    ) {
        when (ask) {
            is PlannerAsk.Retire -> {
                retiring.remove(ask)
                served = ArrivedOn.Unreported
                for (i in members.indices) {
                    if (members[i].ticket == ask.ticket) {
                        members.removeAt(i)
                        break
                    }
                }
            }
            is PlannerAsk.Open -> {
                val asked =
                    when (val open = opening) {
                        is Opening.Asked -> if (open.ask === ask) open else return
                        is Opening.None -> return
                    }
                opening = Opening.None
                served = ArrivedOn.Unreported
                when (answer) {
                    is PlannerAnswer.Opened -> members.add(Member(asked.address, answer.ticket))
                    is PlannerAnswer.Refused -> {
                        refused = Refusal.At(now)
                        refusals.count(answer.why)
                    }
                    is PlannerAnswer.Left -> Unit
                }
            }
        }
    }

    /** Asks to retire every member whose address the host no longer has; whether any was. */
    private fun retireGone(): Boolean {
        var any = false
        for (member in members) {
            if (retiringNow(member.ticket)) continue
            when (host.has(member.address)) {
                HostHas.Gone -> {
                    retiring.add(PlannerAsk.Retire(member.ticket, Retired.AddressGone))
                    any = true
                }
                HostHas.Has, HostHas.Unknown -> Unit
            }
        }
        return any
    }

    private fun retiringNow(ticket: SocketTicket): Boolean {
        for (ask in retiring) if (ask.ticket == ticket) return true
        return false
    }

    private fun memberAt(address: PathKey): Boolean {
        for (member in members) if (member.address.sameAddress(address)) return true
        return false
    }

    private fun pendingAt(address: PathKey): Boolean =
        when (val open = opening) {
            is Opening.Asked -> open.address.sameAddress(address)
            is Opening.None -> false
        }

    private class Member(
        val address: PathKey,
        val ticket: SocketTicket,
    )

    private sealed interface Opening {
        data object None : Opening

        class Asked(
            val ask: PlannerAsk.Open,
            val address: PathKey,
        ) : Opening
    }

    private sealed interface Refusal {
        data object None : Refusal

        class At(
            val at: Nanos,
        ) : Refusal
    }
}

/** Opens a planner did not ask for, or asked for and was refused, by kind. Loop thread. */
@LoopOnly
internal class OpenRefusals {
    var byPlatform = 0
        private set
    var setFull = 0
        private set
    var unscoped = 0
        private set
    var backoff = 0
        private set
    var noSiblings = 0
        private set

    fun count(why: OpenRefused) {
        when (why) {
            is OpenRefused.ByPlatform -> byPlatform++
            is OpenRefused.SetFull -> setFull++
            is OpenRefused.Unscoped -> unscoped++
            is OpenRefused.Backoff -> backoff++
            is OpenRefused.NoSiblings -> noSiblings++
        }
    }
}

/** The same address, whatever the port. */
private fun PathKey.sameAddress(other: PathKey): Boolean = family == other.family && hi == other.hi && lo == other.lo

/** fe80::/10. */
private fun PathKey.isLinkLocal(): Boolean = family == 6 && (hi ushr 54) == 0x3faL

/** The host's addresses as `qnet` lists them, one 24-byte [record] reused for each question. Loop thread. */
internal class NativeHostAddresses(
    private val shim: NetShim,
    private val record: NativeBytes,
) : HostAddresses {
    override fun has(address: PathKey): HostHas {
        putRecord(record, 0, address)
        val has = shim.hostHas(record.address)
        return when {
            has > 0 -> HostHas.Has
            has == 0 -> HostHas.Gone
            else -> HostHas.Unknown
        }
    }
}

/** A stack that cannot list the host's addresses: every address is kept. */
internal object UnknownHostAddresses : HostAddresses {
    override fun has(address: PathKey): HostHas = HostHas.Unknown
}
