@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.EACCES
import platform.posix.EADDRINUSE
import platform.posix.EADDRNOTAVAIL
import platform.posix.EAFNOSUPPORT
import platform.posix.EHOSTUNREACH
import platform.posix.EINVAL
import platform.posix.ENETUNREACH
import platform.posix.ENOBUFS
import platform.posix.ENODEV
import platform.posix.ENOMEM
import platform.posix.ENXIO
import platform.posix.EPERM
import platform.posix.ETOOMANYREFS
import platform.posix.errno
import platform.posix.strerror

/** What a `socket_mc_*` call that returned [result] did, asked as [operation]. Reads the errno, so it is the first thing after the call. */
@ExperimentalDatagramApi
internal fun optionAnswer(
    result: Int,
    operation: MulticastOperation,
): Outcome<Unit, Failure> {
    if (result == 0) return Outcome.Ok
    val code = errno
    return Outcome.failed(MulticastRefused.OptionFailed(operation, PlatformCode.Errno(code), wordsOf(code)))
}

/** What a join or a leave that returned [result] did. Reads the errno, so it is the first thing after the call. */
@ExperimentalDatagramApi
internal fun membershipAnswer(
    result: Int,
    membership: MulticastMembership,
    operation: MulticastOperation,
): Outcome<Unit, Failure> {
    if (result == 0) return Outcome.Ok
    val code = errno
    return Outcome.failed(groupRefusal(code, operation).of(membership, operation, PlatformCode.Errno(code), wordsOf(code)))
}

private fun wordsOf(code: Int): PlatformDetail = PlatformDetail.of(strerror(code)?.toKString())

@ExperimentalDatagramApi
internal fun groupRefusal(
    code: Int,
    operation: MulticastOperation,
): DatagramRefusal.Group =
    when (code) {
        ENODEV, ENXIO, ENETUNREACH, EHOSTUNREACH -> DatagramRefusal.Group.NoSuchInterface
        EADDRINUSE -> DatagramRefusal.Group.AlreadyJoined
        // A join on an interface that has no address to join from; a leave of what was not joined.
        EADDRNOTAVAIL ->
            if (operation == MulticastOperation.JoinGroup) DatagramRefusal.Group.NoSuchInterface else DatagramRefusal.Group.NotJoined
        EINVAL, EAFNOSUPPORT -> DatagramRefusal.Group.NotAGroup
        ENOBUFS, ENOMEM, ETOOMANYREFS -> DatagramRefusal.Group.TooMany
        EPERM, EACCES -> DatagramRefusal.Group.NotPermitted
        else -> DatagramRefusal.Group.Os.of(code)
    }
