@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.posix.AF_INET6
import platform.posix.NI_MAXHOST
import platform.posix.NI_NUMERICHOST
import platform.posix.getnameinfo
import platform.posix.if_nametoindex
import platform.posix.sockaddr_in6

/** The system's own listing, each address written by getnameinfo, which appends the zone of a link-local one. */
internal actual fun linkLocalAddressesWithZones(): List<String> =
    memScoped {
        val first = allocPointerTo<ifaddrs>()
        if (getifaddrs(first.ptr) != 0) return@memScoped emptyList()
        val found = mutableListOf<String>()
        val text = allocArray<ByteVar>(NI_MAXHOST)
        var at = first.value
        while (at != null) {
            val address = at.pointed.ifa_addr
            if (address != null && address.pointed.sa_family.toInt() == AF_INET6) {
                val named =
                    getnameinfo(address, sizeOf<sockaddr_in6>().toUInt(), text, NI_MAXHOST.toUInt(), null, 0u, NI_NUMERICHOST) == 0
                if (named && text.toKString().startsWith("fe80:")) found += text.toKString()
            }
            at = at.pointed.ifa_next
        }
        freeifaddrs(first.value)
        found
    }

internal actual fun interfaceIndex(name: String): Int = if_nametoindex(name).toInt()
