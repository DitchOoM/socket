@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.udp

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.posix.IPPROTO_IP
import platform.posix.IPPROTO_IPV6
import platform.posix.setsockopt

/** Asks the kernel to report each datagram's TOS or traffic class, which carries the ECN bits; false when it will not. */
internal fun askForEcn(
    fd: Int,
    family: Int,
): Boolean =
    memScoped {
        val on = alloc<IntVar>()
        on.value = 1
        val v4 = setsockopt(fd, IPPROTO_IP, IP_RECVTOS, on.ptr, 4.convert()) == 0
        if (family == 6) {
            val v6 = setsockopt(fd, IPPROTO_IPV6, IPV6_RECVTCLASS, on.ptr, 4.convert()) == 0
            v4 && v6
        } else {
            v4
        }
    }

/** `IP_RECVTOS` and `IPV6_RECVTCLASS`: the Linux numbers, which the platform bindings do not name. */
private const val IP_RECVTOS = 13
private const val IPV6_RECVTCLASS = 66
