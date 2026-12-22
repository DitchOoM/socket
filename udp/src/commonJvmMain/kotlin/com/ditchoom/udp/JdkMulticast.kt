@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.Via
import java.io.IOException
import java.net.NetworkInterface
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel
import java.nio.channels.MembershipKey

/** What a JDK channel has of multicast. */
internal sealed interface JdkMulticast {
    /** The link's channel was replaced by [channel]. */
    fun moveTo(channel: DatagramChannel)

    data object None : JdkMulticast {
        override fun moveTo(channel: DatagramChannel) = Unit
    }

    /**
     * The memberships of a channel, and the two socket options a datagram to a group goes out by. The JDK has neither per datagram, so
     * [prepare] sets one when it differs from the last datagram's: nothing is set, and nothing is made, while they stay the same.
     */
    class Joins(
        private var channel: DatagramChannel,
        private val spec: LinkSpec,
        limits: InterfaceLimits,
        byIndex: (Int) -> NetworkInterface? = NetworkInterface::getByIndex,
    ) : JdkMulticast,
        GroupSocket {
        private val keys = HashMap<Membership, MembershipKey>()
        private val memberships = Memberships(spec.bind.address().family, this)
        private val interfaces = FoundInterfaces(limits, byIndex)
        private val ownHops = spec.hopLimit.fold(known = { it }, unknown = { SYSTEM_HOPS })
        private var leavesBy = Via.Unknown
        private var hops = ownHops

        val groups: LinkGroups get() = memberships

        /** Sets what [options] asks of a datagram to a group; false when the interface it names is not there. */
        fun prepare(options: SendOptions): Boolean {
            val via = options.via()
            if (via != Via.Unknown && via != leavesBy) {
                if (!leaveBy(via)) return false
                leavesBy = via
            }
            val wanted = options.hopLimit().fold(known = { it }, unknown = { ownHops })
            if (wanted != hops) {
                channel.setOption(StandardSocketOptions.IP_MULTICAST_TTL, wanted)
                hops = wanted
            }
            return true
        }

        /** The interface as it was last found, and where the system does not take that one any more, as it is now. */
        private fun leaveBy(via: Via): Boolean =
            when (val found = interfaces.of(via)) {
                is FoundInterface.There -> set(found.at) || lookedUpAgain(via)
                FoundInterface.NotThere -> false
            }

        private fun lookedUpAgain(via: Via): Boolean {
            val now = interfaces.lookedUp(via)
            return now is FoundInterface.There && set(now.at)
        }

        private fun set(at: NetworkInterface): Boolean =
            try {
                channel.setOption(StandardSocketOptions.IP_MULTICAST_IF, at)
                true
            } catch (gone: IOException) {
                false
            }

        override fun moveTo(channel: DatagramChannel) {
            this.channel = channel
            keys.clear()
            leavesBy = Via.Unknown
            hops = ownHops
            memberships.rejoin()
        }

        override fun join(membership: Membership): GroupChange {
            if (!channel.isOpen) return GroupChange.NotAGroupLink
            val on =
                when (val found = interfaces.lookedUp(membership.via)) {
                    is FoundInterface.There -> found.at
                    FoundInterface.NotThere -> return GroupChange.Refused(DatagramRefusal.Group.NoSuchInterface)
                }
            val group = membership.group.toInetSocketAddress()?.address ?: return GroupChange.Refused(DatagramRefusal.Group.NotAGroup)
            val key =
                try {
                    when (val source = membership.source) {
                        GroupSource.Any -> channel.join(group, on)
                        is GroupSource.Only -> channel.join(group, on, source.sender.address())
                    }
                } catch (e: IOException) {
                    return GroupChange.Refused(refusalOfJoin(e))
                } catch (mixed: IllegalStateException) {
                    // A member already, of every sender or of some: the JDK takes one kind per group and interface.
                    return GroupChange.Refused(DatagramRefusal.Group.AlreadyJoined)
                } catch (unfit: IllegalArgumentException) {
                    return GroupChange.Refused(DatagramRefusal.Group.NotAGroup)
                } catch (noSources: UnsupportedOperationException) {
                    return GroupChange.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
                }
            keys[membership] = key
            return GroupChange.Done
        }

        override fun leave(membership: Membership): GroupChange {
            if (!channel.isOpen) return GroupChange.NotAGroupLink
            keys.remove(membership)?.drop()
            return GroupChange.Done
        }

        private fun PeerKey.address() = toInetSocketAddress()?.address

        private fun refusalOfJoin(e: IOException): DatagramRefusal.OpenRefusal {
            val said = e.message.orEmpty()
            return when {
                "No such device" in said || "assign requested address" in said || "not configured" in said ->
                    DatagramRefusal.Group.NoSuchInterface
                "in use" in said -> DatagramRefusal.Group.AlreadyJoined
                "No buffer space" in said || "Too many" in said -> DatagramRefusal.Group.TooMany
                "not permitted" in said || "Permission denied" in said -> DatagramRefusal.Group.NotPermitted
                else -> refusalOf(e, 0).forOpen()
            }
        }

        private companion object {
            /** What every system sends to a group with unless told otherwise (RFC 1112 section 6.1). */
            const val SYSTEM_HOPS = 1
        }
    }
}

private sealed interface FoundInterface {
    class There(
        val at: NetworkInterface,
    ) : FoundInterface

    data object NotThere : FoundInterface
}

/**
 * The interfaces a link's groups are on, by index. The JDK reads the host's whole table for one lookup (milliseconds on a host with many), so
 * each is looked up when a group is joined on it or a datagram first names it, and again once the engine heard that the network changed
 * ([InterfaceLimits.changed]).
 */
private class FoundInterfaces(
    private val limits: InterfaceLimits,
    private val byIndex: (Int) -> NetworkInterface?,
) {
    private var foundUnder = limits.table()
    private var indexes = IntArray(FEW)
    private val found = ArrayList<FoundInterface.There>(FEW)

    fun of(via: Via): FoundInterface {
        val now = limits.table()
        if (now !== foundUnder) {
            found.clear()
            foundUnder = now
        }
        val index = indexOf(via)
        for (i in found.indices) if (indexes[i] == index) return found[i]
        return lookedUp(via)
    }

    /** As it is now, whatever was found before. */
    fun lookedUp(via: Via): FoundInterface {
        val index = indexOf(via)
        val at =
            try {
                if (index == NO_INDEX) null else byIndex(index)
            } catch (unlisted: IOException) {
                null
            }
        for (i in found.indices) {
            if (indexes[i] != index) continue
            found.removeAt(i)
            for (j in i until found.size) indexes[j] = indexes[j + 1]
            break
        }
        if (at == null) return FoundInterface.NotThere
        if (found.size == indexes.size) indexes = indexes.copyOf(indexes.size * 2)
        indexes[found.size] = index
        return FoundInterface.There(at).also { found.add(it) }
    }

    private fun indexOf(via: Via): Int = via.fold(known = { it.value.toInt() }, unknown = { NO_INDEX })

    private companion object {
        const val FEW = 4
        const val NO_INDEX = -1
    }
}
