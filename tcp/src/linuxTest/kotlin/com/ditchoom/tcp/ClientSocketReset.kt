@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.getpeername
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.sockaddr_in
import platform.posix.socklen_tVar

/** This process's one IPv4 socket connected to [peerPort]. Asked before the reset: a reset socket names no peer any more. */
internal fun socketConnectedTo(peerPort: Int): Int = (0 until MAX_DESCRIPTORS).single { remotePortOf(it) == peerPort }

/**
 * Returns once [socket] has been reset, without reading it. poll() with no events asked for reports only POLLERR and
 * POLLHUP, which the socket has from the reset on; asking does not clear them.
 */
internal fun awaitReset(socket: Int) =
    memScoped {
        val watched = alloc<pollfd>()
        watched.fd = socket
        watched.events = 0
        check(poll(watched.ptr, 1u, RESET_ARRIVES_WITHIN_MILLIS) == 1) { "no reset reached the client's socket" }
    }

private fun remotePortOf(fd: Int): Int? =
    memScoped {
        val address = alloc<sockaddr_in>()
        val length = alloc<socklen_tVar>()
        length.value = sizeOf<sockaddr_in>().convert()
        if (getpeername(fd, address.ptr.reinterpret(), length.ptr) != 0 || address.sin_family.toInt() != AF_INET) return null
        val network = address.sin_port.toInt()
        ((network and 0xFF) shl 8) or (network shr 8)
    }

private const val MAX_DESCRIPTORS = 1024

/** A bound on a failure only: the reset is an answer on loopback, waited for by event. */
private const val RESET_ARRIVES_WITHIN_MILLIS = 10_000
