@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.pinRefusalOf

/**
 * What a qnet call said went wrong, once, in the link vocabulary: [code] is a (positive) `QN_E*` code. [limit] is the most a
 * datagram carries here, for a refusal as too large (zero where the link does not know it). An error qnet has no code for
 * is [DatagramRefusal.LinkRefusal.Broken.Os] with the system's own number, or [DatagramRefusal.LinkRefusal.Broken.Unnamed] where it gave none (`QN_OTHER`).
 */
internal fun refusalOfQnet(
    code: Int,
    limit: Int,
): DatagramRefusal =
    when (code) {
        Qn.EAGAIN -> DatagramRefusal.NotNow.WouldBlock
        Qn.EMSGSIZE ->
            if (limit > 0) {
                DatagramRefusal.PeerRefusal.TooLarge.Over(limit.bytes)
            } else {
                DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
            }
        Qn.ENETUNREACH -> DatagramRefusal.LinkRefusal.NetworkGone
        Qn.EHOSTUNREACH -> DatagramRefusal.PeerRefusal.Unreachable.Host
        Qn.ECONNREFUSED -> DatagramRefusal.PeerRefusal.Unreachable.Port
        Qn.ENOBUFS -> DatagramRefusal.NotNow.NoBuffers
        Qn.EACCES, Qn.EPERM -> DatagramRefusal.PeerRefusal.NotPermitted
        Qn.EBADF -> DatagramRefusal.LinkRefusal.Closed
        // The system took the socket back: a send says EPIPE, a read says ENOTCONN (Darwin, to a suspended app) or ECONNABORTED (Android).
        Qn.EPIPE, Qn.EABORTED -> DatagramRefusal.LinkRefusal.Broken.Aborted
        Qn.EIO -> DatagramRefusal.LinkRefusal.Broken.Io
        Qn.EADDRINUSE -> DatagramRefusal.Address.InUse
        Qn.EADDRNOTAVAIL -> DatagramRefusal.Address.Unavailable
        Qn.EAFNOSUPPORT -> DatagramRefusal.Address.FamilyUnsupported
        Qn.ENOMEM -> DatagramRefusal.LinkRefusal.Broken.OutOfMemory
        Qn.EINVAL -> DatagramRefusal.LinkRefusal.Broken.Invalid
        Qn.ENOPROTOOPT, Qn.ENOSYS -> DatagramRefusal.LinkRefusal.Broken.Unsupported
        Qn.EMFILE -> DatagramRefusal.Descriptors.Process
        Qn.ENFILE -> DatagramRefusal.Descriptors.System
        Qn.EUNPINNABLE -> DatagramRefusal.Pin.Unpinnable
        Qn.ENODEV -> DatagramRefusal.PeerRefusal.Unreachable.Interface
        Qn.EPROTO -> DatagramRefusal.PeerRefusal.Unreachable.HeaderRefused
        else ->
            DatagramRefusal.LinkRefusal.Broken.Os
                .of(code - Qn.OS)
    }

/** [refusalOfQnet] of a send: "no such protocol" is an option's word when a socket is set up, and the peer's host's when a datagram is sent. */
internal fun refusalOfQnetSend(
    code: Int,
    limit: Int,
): DatagramRefusal = if (code == Qn.ENOPROTOOPT) DatagramRefusal.PeerRefusal.Unreachable.Protocol else refusalOfQnet(code, limit)

/** [refusalOfQnetSend] for a read, where "not permitted" is no filter's word on a datagram that leaves but the socket's own (ICMP's is `EACCES`). */
internal fun refusalOfQnetRead(code: Int): DatagramRefusal =
    if (code == Qn.EPERM) {
        DatagramRefusal.LinkRefusal.Broken.Os
            .of(EPERM_NUMBER)
    } else {
        refusalOfQnetSend(code, 0)
    }

/** `EPERM`, which every POSIX system numbers alike. */
private const val EPERM_NUMBER = 1

/** The refusal of a negated `QN_E*` result of opening a socket: a refused pin carries the platform's own reason above `QN_CAUSE_SHIFT`. */
internal fun refusalOfOpen(negated: Int): DatagramRefusal {
    val code = -negated
    if (code and 0xff == Qn.EPINREFUSED) {
        return pinRefusalOf(refusalOfQnet(code shr Qn.CAUSE_SHIFT, 0))
    }
    return refusalOfQnet(code, 0)
}

/** The refusal of a group [change] (`QN_GROUP_*`): the same codes as anywhere, which mean something of their own there. */
internal fun refusalOfGroup(
    code: Int,
    change: Int,
): DatagramRefusal.Group =
    when (code) {
        Qn.ENODEV -> DatagramRefusal.Group.NoSuchInterface
        Qn.EADDRINUSE -> DatagramRefusal.Group.AlreadyJoined
        // A join on an interface that has no address to join from; a leave of what was not joined.
        Qn.EADDRNOTAVAIL ->
            if (change == Qn.GROUP_JOIN) DatagramRefusal.Group.NoSuchInterface else DatagramRefusal.Group.NotJoined
        Qn.EINVAL, Qn.EAFNOSUPPORT -> DatagramRefusal.Group.NotAGroup
        Qn.ENOBUFS, Qn.ENOMEM -> DatagramRefusal.Group.TooMany
        Qn.EPERM, Qn.EACCES -> DatagramRefusal.Group.NotPermitted
        // The interface has no route the group could be on.
        Qn.ENETUNREACH, Qn.EHOSTUNREACH -> DatagramRefusal.Group.NoSuchInterface
        else -> DatagramRefusal.Group.Os.of(code - Qn.OS)
    }
