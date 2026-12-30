@file:OptIn(InternalIoApi::class, ProtocolAuthor::class)

package com.ditchoom.udp

import com.ditchoom.address.IpFamily
import com.ditchoom.address.IpKind
import com.ditchoom.address.kind
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.Value
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail

/**
 * Why a [MulticastDatagramChannel] did not do what it was asked with a group. The channel stays open and keeps the groups it has, except for
 * [ChannelClosed]. Ask [kind] first; the cases below say what it was about, then exactly what.
 *
 * ```kotlin skip="what to show is the app's own"
 * channel.joinGroup(membership).getOrElse { why ->
 *     when (why) {
 *         is MulticastRefused.Interface -> pickAnotherInterface()
 *         is MulticastRefused.Membership.AlreadyJoined -> Unit
 *         else -> show(why.kind)
 *     }
 * }
 * ```
 */
@ExperimentalDatagramApi
sealed interface MulticastRefused : Failure {
    /** The channel was closed before the call reached its socket, so nothing was changed: open another one. */
    @Value
    class ChannelClosed(
        /** What was asked. */
        val operation: MulticastOperation,
    ) : MulticastRefused {
        override val kind: FailureKind get() = FailureKind.stopped

        override fun toString(): String = "Failure/MulticastRefused/ChannelClosed(${operation.label})"
    }

    /** The interface named cannot be used for it. */
    sealed interface Interface : MulticastRefused {
        /** The interface that was named. */
        val networkInterface: MulticastInterface

        /** This host has no such interface (any more), or it has no address to join from. */
        @Value
        class NotFound(
            override val networkInterface: MulticastInterface,
        ) : Interface {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "Failure/MulticastRefused/Interface/NotFound($networkInterface)"
        }

        /** This platform cannot take an interface named this way: Node has no call for a [MulticastInterface.ByIndex]. */
        @Value
        class NotSelectable(
            override val networkInterface: MulticastInterface,
        ) : Interface {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "Failure/MulticastRefused/Interface/NotSelectable($networkInterface)"
        }
    }

    /** A group could not be joined or left. */
    sealed interface Membership : MulticastRefused {
        /** The group, and the interface it was to be received on. */
        val membership: MulticastMembership

        /** The address is no multicast address, or not one of the channel's family. */
        @Value
        class NotAGroup(
            override val membership: MulticastMembership,
        ) : Membership {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "Failure/MulticastRefused/Membership/NotAGroup($membership)"
        }

        /** The channel is a member of the group on that interface already: it receives it. */
        @Value
        class AlreadyJoined(
            override val membership: MulticastMembership,
        ) : Membership {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "Failure/MulticastRefused/Membership/AlreadyJoined($membership)"
        }

        /** The channel is no member of the group on that interface, so there is nothing to leave. */
        @Value
        class NotJoined(
            override val membership: MulticastMembership,
        ) : Membership {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "Failure/MulticastRefused/Membership/NotJoined($membership)"
        }

        /** The system lets this socket join no further group. */
        @Value
        class TooMany(
            override val membership: MulticastMembership,
        ) : Membership {
            override val kind: FailureKind get() = FailureKind.busy

            override fun toString(): String = "Failure/MulticastRefused/Membership/TooMany($membership)"
        }

        /** The system does not let this app join: on iOS and tvOS without the multicast entitlement or the user's local network permission. */
        @Value
        class NotPermitted(
            override val membership: MulticastMembership,
        ) : Membership {
            override val kind: FailureKind get() = FailureKind.needsUser(UserAction.AllowLocalNetwork)

            override fun toString(): String = "Failure/MulticastRefused/Membership/NotPermitted($membership)"
        }

        /** The platform failed to join or leave with [code], which no case above names. */
        @Value
        class Failed(
            override val membership: MulticastMembership,
            /** Whether it was a join or a leave. */
            val operation: MulticastOperation,
            val code: PlatformCode,
            /** The platform's own words. Diagnostic only. */
            val platform: PlatformDetail,
        ) : Membership {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String =
                "Failure/MulticastRefused/Membership/Failed(${operation.label}, $membership, $code${platform.suffix()})"
        }
    }

    /** The platform failed to set the hop limit, the loopback or the outbound interface, with [code]. */
    @Value
    class OptionFailed(
        /** What was asked. */
        val operation: MulticastOperation,
        val code: PlatformCode,
        /** The platform's own words. Diagnostic only. */
        val platform: PlatformDetail,
    ) : MulticastRefused {
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/MulticastRefused/OptionFailed(${operation.label}, $code${platform.suffix()})"
    }
}

/** What was asked of a multicast channel: the call a [MulticastRefused] refused. */
@ExperimentalDatagramApi
enum class MulticastOperation(
    internal val label: String,
) {
    JoinGroup("joinGroup"),
    LeaveGroup("leaveGroup"),
    SetHopLimit("setHopLimit"),
    SetLoopback("setLoopback"),
    SetOutboundInterface("setOutboundInterface"),
}

/** This refusal of a group, as every engine maps its own error to one, for a caller who asked [operation] for [membership]. */
@ExperimentalDatagramApi
internal fun DatagramRefusal.Group.of(
    membership: MulticastMembership,
    operation: MulticastOperation,
    code: PlatformCode,
    platform: PlatformDetail,
): MulticastRefused =
    when (this) {
        DatagramRefusal.Group.NotAGroup -> MulticastRefused.Membership.NotAGroup(membership)
        DatagramRefusal.Group.NoSuchInterface -> MulticastRefused.Interface.NotFound(membership.networkInterface)
        DatagramRefusal.Group.AlreadyJoined -> MulticastRefused.Membership.AlreadyJoined(membership)
        DatagramRefusal.Group.NotJoined -> MulticastRefused.Membership.NotJoined(membership)
        DatagramRefusal.Group.TooMany -> MulticastRefused.Membership.TooMany(membership)
        DatagramRefusal.Group.NotPermitted -> MulticastRefused.Membership.NotPermitted(membership)
        is DatagramRefusal.Group -> MulticastRefused.Membership.Failed(membership, operation, code, platform)
    }

/** Whether this names a group a channel of [family] can be a member of: a system says it in many ways, or takes the join and hears nothing. */
@ExperimentalDatagramApi
internal fun MulticastMembership.isGroupOf(family: IpFamily): Boolean = group.ip.family == family && group.ip.kind == IpKind.Multicast
