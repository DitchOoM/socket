@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.runBlocking
import platform.posix.IPPROTO_TCP
import platform.posix.SOL_SOCKET
import platform.posix.SO_ACCEPTCONN
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import platform.posix.getdtablesize
import platform.posix.getsockopt
import platform.posix.socklen_tVar
import kotlin.test.Test
import kotlin.test.assertEquals

class LinuxListenerQueueTests {
    @Test
    fun aListenerWithoutANumberOfItsOwnHasTheSystemsLargestQueue() =
        runBlocking {
            val before = listeningQueues()
            val server = PlatformTcpListener.allocate()
            server.bindLoopback()
            try {
                assertEquals(minOf(65535u, somaxconn()), (listeningQueues() - before.keys).values.single())
            } finally {
                server.close()
            }
        }

    /** The queue length of every listening socket of this process, by descriptor. */
    private fun listeningQueues(): Map<Int, UInt> =
        memScoped {
            val listens = alloc<IntVar>()
            val length = alloc<socklen_tVar>()
            val info = allocArray<UIntVar>(TCP_INFO_WORDS)
            buildMap {
                for (fd in 0 until getdtablesize()) {
                    length.value = sizeOf<IntVar>().toUInt()
                    if (getsockopt(fd, SOL_SOCKET, SO_ACCEPTCONN, listens.ptr, length.ptr) != 0 || listens.value == 0) continue
                    length.value = (TCP_INFO_WORDS * sizeOf<UIntVar>().toInt()).toUInt()
                    if (getsockopt(fd, IPPROTO_TCP, TCP_INFO, info, length.ptr) == 0) put(fd, info[TCPI_SACKED])
                }
            }
        }

    private fun somaxconn(): UInt =
        memScoped {
            val file = checkNotNull(fopen("/proc/sys/net/core/somaxconn", "r")) { "no somaxconn" }
            val line = allocArray<kotlinx.cinterop.ByteVar>(32)
            fgets(line, 32, file)
            fclose(file)
            line.toKString().trim().toUInt()
        }

    private companion object {
        const val TCP_INFO = 11

        /** `tcp_get_info` (net/ipv4/tcp.c): for a listening socket this word of `struct tcp_info` is its queue's limit. */
        const val TCPI_SACKED = 7
        const val TCP_INFO_WORDS = 26
    }
}
