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
    ) : JdkMulticast,
        GroupSocket {
        private val keys = HashMap<Membership, MembershipKey>()
        private val memberships = Memberships(spec.bind.address().family, this)
        private val ownHops = spec.hopLimit.fold(known = { it }, unknown = { SYSTEM_HOPS })
        private var leavesBy = Via.Unknown
        private var hops = ownHops

        val groups: LinkGroups get() = memberships

        /** Sets what [options] asks of a datagram to a group; false when the interface it names is not there. */
        fun prepare(options: SendOptions): Boolean {
            val via = options.via()
            if (via != Via.Unknown && via != leavesBy) {
                val named = named(via)
                if (named !is Named.There) return false
                try {
                    channel.setOption(StandardSocketOptions.IP_MULTICAST_IF, named.at)
                } catch (gone: IOException) {
                    return false
                }
                leavesBy = via
            }
            val wanted = options.hopLimit().fold(known = { it }, unknown = { ownHops })
            if (wanted != hops) {
                channel.setOption(StandardSocketOptions.IP_MULTICAST_TTL, wanted)
                hops = wanted
            }
            return true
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
                when (val named = named(membership.via)) {
                    is Named.There -> named.at
                    Named.NotThere -> return GroupChange.Refused(DatagramRefusal.Group.NoSuchInterface)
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

        /** The interface [via] names; for none, the one the channel was told to send by, as the JDK joins on no other choice of the system's. */
        private fun named(via: Via): Named {
            val found =
                try {
                    via.fold(
                        known = { NetworkInterface.getByIndex(it.value.toInt()) },
                        unknown = { channel.getOption(StandardSocketOptions.IP_MULTICAST_IF) },
                    )
                } catch (unlisted: IOException) {
                    return Named.NotThere
                }
            return if (found == null) Named.NotThere else Named.There(found)
        }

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

        private sealed interface Named {
            class There(
                val at: NetworkInterface,
            ) : Named

            data object NotThere : Named
        }

        private companion object {
            /** What every system sends to a group with unless told otherwise (RFC 1112 section 6.1). */
            const val SYSTEM_HOPS = 1
        }
    }
}
