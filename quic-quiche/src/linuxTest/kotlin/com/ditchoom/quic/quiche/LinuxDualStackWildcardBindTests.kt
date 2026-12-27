@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.IPPROTO_UDP
import platform.posix.SOCK_DGRAM
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.sockaddr_in
import platform.posix.socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The Linux side of `AppleDualStackWildcardBindTests`. Darwin lets a dual-stack `[::]:P` bind succeed while an `AF_INET` wildcard
 * socket holds `0.0.0.0:P`, which then receives every IPv4 datagram (#450). Linux does not: its kernel counts the IPv4 half of a
 * dual-stack bind as taken and refuses the second bind itself with `EADDRINUSE`, so the same two serves are refused, here by the
 * kernel and not by a probe of ours, and no port is ever served deaf.
 */
class LinuxDualStackWildcardBindTests {
    @Test
    fun aServeOnThePortOfAnIpv4WildcardHolderIsRefusedNotDeaf(): Unit = refusedWhileHeld("::")

    @Test
    fun aServeOnTheIpv4WildcardOfAHeldPortIsRefusedNotDeaf(): Unit = refusedWhileHeld("0.0.0.0")

    private fun refusedWhileHeld(host: String): Unit =
        recordedBlocking {
            val holder = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
            assertTrue(holder >= 0, "an AF_INET socket")
            try {
                val port = boundAnywhere(holder)
                val served =
                    serveQuicOnCore(
                        BindTo.at(IpAddress(host), LocalPort.At(Port(port))),
                        platformTlsConfig(),
                        OPTIONS,
                        memory = leakedMemory(),
                    ) { "served" }
                val failed = assertIs<QuicServe.Failed>(served, "a serve on $host port $port while 0.0.0.0:$port is held")
                assertIs<QuicSocketFault.OpenRefused>(failed.fault)
            } finally {
                close(holder)
            }
        }

    /** Binds [fd] to `0.0.0.0:0` and answers the port it was given. */
    private fun boundAnywhere(fd: Int): Int =
        memScoped {
            val addr = alloc<sockaddr_in>()
            addr.sin_family = AF_INET.convert()
            addr.sin_port = 0u
            addr.sin_addr.s_addr = 0u
            assertEquals(0, bind(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()), "bind 0.0.0.0:0")
            val len = alloc<UIntVar>()
            len.value = sizeOf<sockaddr_in>().convert()
            assertEquals(0, getsockname(fd, addr.ptr.reinterpret(), len.ptr), "getsockname")
            val network = addr.sin_port.toInt()
            ((network and 0xFF) shl 8) or ((network shr 8) and 0xFF)
        }

    private companion object {
        val OPTIONS =
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
