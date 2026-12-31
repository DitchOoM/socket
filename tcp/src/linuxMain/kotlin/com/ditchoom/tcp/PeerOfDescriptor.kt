@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.loop.uring.linux.sockaddr
import com.ditchoom.io.loop.uring.linux.sockaddr_storage
import com.ditchoom.io.loop.uring.linux.socklen_tVar
import com.ditchoom.tcp.linux.*
import kotlinx.cinterop.*
import platform.posix.AF_INET
import platform.posix.AF_INET6

/** [known] of the peer's address and its family, or [none] when the system does not tell it (any more). */
internal inline fun <T> withRemoteAddress(
    sockfd: Int,
    none: () -> T,
    known: (address: CPointer<sockaddr>, family: Int) -> T,
): T =
    memScoped {
        val addr = alloc<sockaddr_storage>()
        val addrLen = alloc<socklen_tVar>()
        addrLen.value = sizeOf<sockaddr_storage>().convert()
        val sockaddrPtr = addr.ptr.reinterpret<sockaddr>()
        if (socket_getpeername(sockfd, sockaddrPtr, addrLen.ptr) == 0) known(sockaddrPtr, addr.ss_family.toInt()) else none()
    }

/** How many bytes the peer of [sockfd] acknowledged in all (`tcpi_bytes_acked`), or 0 from a kernel that does not say (before Linux 4.1). */
internal fun bytesAcked(sockfd: Int): Long =
    memScoped {
        // By offset, as every field before it has had its place since it was added: no struct layout is compiled in.
        val info = allocArray<ULongVar>(TCP_INFO_LONGS)
        val length = alloc<UIntVar>()
        length.value = (TCP_INFO_LONGS * sizeOf<ULongVar>().toInt()).toUInt()
        val told = platform.posix.getsockopt(sockfd, platform.posix.IPPROTO_TCP, TCP_INFO_OPTION, info, length.ptr) == 0
        if (told && length.value.toInt() >= (BYTES_ACKED_AT + 1) * sizeOf<ULongVar>().toInt()) info[BYTES_ACKED_AT].toLong() else 0L
    }

private const val TCP_INFO_OPTION = 11
private const val TCP_INFO_LONGS = 32

/** `tcpi_bytes_acked` is at byte 120 of `struct tcp_info`, the 15th word of eight. */
private const val BYTES_ACKED_AT = 15

/** Whose connection comes from [addr]. */
internal fun clientKeyOf(
    addr: CPointer<sockaddr>,
    family: Int,
): ClientKey =
    when (family) {
        AF_INET -> {
            val addr4 = addr.reinterpret<sockaddr_in>().pointed
            ClientKey.v4(ntohl(addr4.sin_addr.s_addr).toInt())
        }
        AF_INET6 -> {
            val addr6 = addr.reinterpret<sockaddr_in6>().pointed
            val words = addr6.sin6_addr.ptr.reinterpret<UIntVar>()

            fun word(at: Int): Long = ntohl(words[at]).toLong()
            ClientKey.v6((word(0) shl 32) or word(1), (word(2) shl 32) or word(3))
        }
        else -> ClientKey.Untold
    }
