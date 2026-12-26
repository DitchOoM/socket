@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.transport

import com.ditchoom.address.IpAddress
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.AI_NUMERICHOST
import platform.posix.EADDRNOTAVAIL
import platform.posix.EAFNOSUPPORT
import platform.posix.EHOSTUNREACH
import platform.posix.ENETUNREACH
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_DGRAM
import platform.posix.addrinfo
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.getsockname
import platform.posix.memset
import platform.posix.sockaddr_storage
import platform.posix.socket
import platform.posix.socklen_tVar

internal actual fun platformHostResolver(): HostResolver = LinuxHostResolver

/** `getaddrinfo`, every record, on a blocking-IO thread the caller can cancel its wait for (see [BlockingHostResolver]). */
private val LinuxHostResolver: HostResolver = blockingLookupResolver({ networkOfThisHost() }, PosixLookup::lookup)

/** The addresses this host would send from ([AskedOn.towards]). Nothing here waits, so any thread may ask: a literal is parsed, not looked up. */
internal fun networkOfThisHost(): AskedOn {
    val sources = ArrayList<IpAddress>()
    for (address in AskedOn.towards) {
        if (!sourceTo(address, sources)) return AskedOn.Unseen
    }
    return AskedOn.DefaultNetwork(sources.toSet())
}

/** Adds the source address towards [address], or nothing when there is no route; false when the system refused for another reason. */
private fun sourceTo(
    address: String,
    into: MutableList<IpAddress>,
): Boolean =
    memScoped {
        val hints = alloc<addrinfo>()
        memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
        hints.ai_flags = AI_NUMERICHOST
        hints.ai_socktype = SOCK_DGRAM
        val result = allocPointerTo<addrinfo>()
        if (getaddrinfo(address, AskedOn.DNS_PORT.toString(), hints.ptr, result.ptr) != 0) return@memScoped false
        val to = result.value ?: return@memScoped false
        try {
            val socket = socket(to.pointed.ai_family, SOCK_DGRAM or SOCK_CLOEXEC, 0)
            if (socket < 0) return@memScoped errno == EAFNOSUPPORT
            try {
                if (connect(socket, to.pointed.ai_addr, to.pointed.ai_addrlen) != 0) {
                    return@memScoped errno == ENETUNREACH || errno == EHOSTUNREACH || errno == EADDRNOTAVAIL
                }
                val from = alloc<sockaddr_storage>()
                val length = alloc<socklen_tVar>()
                length.value = sizeOf<sockaddr_storage>().convert()
                if (getsockname(socket, from.ptr.reinterpret(), length.ptr) != 0) return@memScoped false
                with(PosixLookup) { collect(from.ptr.reinterpret(), length.value, into) }
                true
            } finally {
                close(socket)
            }
        } finally {
            freeaddrinfo(to)
        }
    }
