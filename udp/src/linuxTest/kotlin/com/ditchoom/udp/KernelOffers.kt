@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.udp

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.cinterop.IntVar
import platform.posix.AF_INET
import platform.posix.SOCK_DGRAM
import platform.posix.close
import platform.posix.getsockopt
import platform.posix.socket
import platform.posix.socklen_tVar

/** What this kernel offers a UDP socket, asked with `getsockopt` directly and not through the engine under test. */
internal class KernelOffers(
    val segments: Boolean,
    val coalesce: Boolean,
) {
    companion object {
        private const val SOL_UDP = 17
        private const val UDP_SEGMENT = 103
        private const val UDP_GRO = 104

        fun probe(): KernelOffers =
            memScoped {
                val fd = socket(AF_INET, SOCK_DGRAM, 0)
                check(fd >= 0)
                val value = alloc<IntVar>()
                val length = alloc<socklen_tVar>()
                length.value = 4u
                val segments = getsockopt(fd, SOL_UDP, UDP_SEGMENT, value.ptr, length.ptr) == 0
                length.value = 4u
                val coalesce = getsockopt(fd, SOL_UDP, UDP_GRO, value.ptr, length.ptr) == 0
                close(fd)
                KernelOffers(segments, coalesce)
            }
    }
}
