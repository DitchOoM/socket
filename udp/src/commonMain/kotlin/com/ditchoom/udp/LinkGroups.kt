package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.Via
import com.ditchoom.outcome.Value

/**
 * The multicast groups of an open link: which it hears, on which interface. Membership changes as interfaces come and go, so it is a call
 * on the open link and not a part of the [LinkSpec]. The loop's thread calls it, as it calls the link.
 *
 * A link opened on a [LinkBind.Group] hears a group once it joined it, and only on the interfaces it joined it on. What it hears says which
 * group and interface it was ([com.ditchoom.io.datagram.LinkTells]). A link re-opened in place joins its groups again by itself.
 * [com.ditchoom.io.datagram.LinkFacts.Groups] says what else the platform wants of the application before a group's datagrams arrive.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
@SubclassOptInRequired(InternalDatagramLoopApi::class)
@MustUseReturnValues
interface LinkGroups {
    /**
     * Hears what is sent to [group] (its address; the port is the link's own) on the interface [via]. A group is joined interface by
     * interface: [Via.Unknown] is refused as [DatagramRefusal.Group.NoSuchInterface], on every system, since only some of them would choose
     * one, and none says which. With [GroupSource.Only] it hears one sender alone (RFC 4607); a group is heard from any sender or from named ones, not both.
     */
    fun join(
        group: PeerKey,
        via: Via,
        source: GroupSource = GroupSource.Any,
    ): GroupChange

    /** Ends what the same [group], [via] and [source] joined. */
    fun leave(
        group: PeerKey,
        via: Via,
        source: GroupSource = GroupSource.Any,
    ): GroupChange

    /** The groups of a link that has none: every change answers [GroupChange.NotAGroupLink]. */
    @InternalDatagramLoopApi
    companion object None : LinkGroups {
        override fun join(
            group: PeerKey,
            via: Via,
            source: GroupSource,
        ): GroupChange = GroupChange.NotAGroupLink

        override fun leave(
            group: PeerKey,
            via: Via,
            source: GroupSource,
        ): GroupChange = GroupChange.NotAGroupLink
    }
}

/** Whose datagrams to a group are heard. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
sealed interface GroupSource {
    /** Every sender's. */
    data object Any : GroupSource

    /** Those of [sender] (its address; the port is not compared). */
    @Value
    class Only(
        val sender: PeerKey,
    ) : GroupSource
}

/** What a [LinkGroups] change did. Closed. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
sealed interface GroupChange {
    data object Done : GroupChange

    /** The link was not opened on a [LinkBind.Group], its engine has no groups, or it is closed. */
    data object NotAGroupLink : GroupChange

    /** That one change was refused; the link and its other groups are as they were. */
    @Value
    class Refused(
        val refusal: DatagramRefusal.Group,
    ) : GroupChange
}

/** Whether these address bits are a multicast address: 224.0.0.0/4 or ff00::/8. */
@OptIn(InternalIoApi::class)
internal fun isGroupAddress(
    family: PeerFamily,
    hi: Long,
    lo: Long,
): Boolean =
    when (family) {
        PeerFamily.V4 -> (lo ushr V4_GROUP_SHIFT) == V4_GROUP_BITS
        PeerFamily.V6 -> (hi ushr V6_GROUP_SHIFT) == V6_GROUP_BITS
        PeerFamily.Unknown -> false
    }

@OptIn(InternalIoApi::class)
internal fun PeerKey.isGroup(): Boolean = isGroupAddress(family, hi, lo)

private const val V4_GROUP_SHIFT = 28
private const val V4_GROUP_BITS = 0xEL
private const val V6_GROUP_SHIFT = 56
private const val V6_GROUP_BITS = 0xFFL

/** One group of one socket, on one interface, from one source or any. */
@OptIn(InternalIoApi::class)
@Value
internal class Membership(
    val group: PeerKey,
    val via: Via,
    val source: GroupSource,
)

/** What an engine's socket does for a change that was found to make sense. */
internal interface GroupSocket {
    fun join(membership: Membership): GroupChange

    fun leave(membership: Membership): GroupChange
}

/**
 * The groups of a link of [family] over [socket]: what no system needs asking for is answered here, the same on every engine (an address
 * that is no group of the family, a second join, a leave of what was not joined), and what was joined is kept, to join it again on a
 * socket that replaces this one.
 */
@OptIn(InternalIoApi::class)
internal class Memberships(
    private val family: PeerFamily,
    private val socket: GroupSocket,
) : LinkGroups {
    private val held = ArrayList<Membership>()

    override fun join(
        group: PeerKey,
        via: Via,
        source: GroupSource,
    ): GroupChange {
        val wanted = of(group, via, source)
        if (!makesSense(wanted)) return GroupChange.Refused(DatagramRefusal.Group.NotAGroup)
        if (via == Via.Unknown) return GroupChange.Refused(DatagramRefusal.Group.NoSuchInterface)
        if (wanted in held) return GroupChange.Refused(DatagramRefusal.Group.AlreadyJoined)
        val done = socket.join(wanted)
        if (done == GroupChange.Done) held += wanted
        return done
    }

    override fun leave(
        group: PeerKey,
        via: Via,
        source: GroupSource,
    ): GroupChange {
        val joined = of(group, via, source)
        if (!makesSense(joined)) return GroupChange.Refused(DatagramRefusal.Group.NotAGroup)
        if (!held.remove(joined)) return GroupChange.Refused(DatagramRefusal.Group.NotJoined)
        // An interface that went away took the membership with it: what the system says then changes nothing here.
        return socket.leave(joined)
    }

    /** The socket was replaced: every group again. One the system refuses now (its interface is gone) is no longer a membership. */
    fun rejoin() {
        val each = held.iterator()
        while (each.hasNext()) if (socket.join(each.next()) != GroupChange.Done) each.remove()
    }

    // A membership is of an address and an interface: the port is the link's, and a scope in the key says no more than `via` does.
    private fun of(
        group: PeerKey,
        via: Via,
        source: GroupSource,
    ): Membership {
        val bare = if (group.family == PeerFamily.V6) PeerKey.v6(0, group.hi, group.lo) else group.onPort(0)
        return Membership(bare, via, source)
    }

    private fun PeerKey.onPort(port: Int): PeerKey = if (family == PeerFamily.V4) PeerKey.v4(port, ipv4) else this

    private fun makesSense(membership: Membership): Boolean =
        membership.group.family == family &&
            membership.group.isGroup() &&
            when (val source = membership.source) {
                GroupSource.Any -> true
                is GroupSource.Only -> source.sender.family == family && !source.sender.isGroup()
            }
}
