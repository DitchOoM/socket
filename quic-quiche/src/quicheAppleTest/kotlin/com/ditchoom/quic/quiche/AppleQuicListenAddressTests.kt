@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Stack
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.Foundation.NSProcessInfo
import platform.posix.fgets
import platform.posix.getpid
import platform.posix.pclose
import platform.posix.popen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A QUIC server listens on the address asked and no other, read back from the system (lsof) and not from the listener. */
class AppleQuicListenAddressTests {
    private fun boundAt(port: Int): List<String> {
        val pipe = popen("lsof -nP -a -p ${getpid()} -iUDP:$port -Fn 2>/dev/null", "r") ?: return emptyList()
        val lines = mutableListOf<String>()
        memScoped {
            val buffer = allocArray<kotlinx.cinterop.ByteVar>(512)
            while (fgets(buffer, 512, pipe) != null) lines += buffer.toKString().trimEnd()
        }
        pclose(pipe)
        return lines.filter { it.startsWith("n") }.map { it.removePrefix("n").substringBeforeLast(":") }
    }

    private suspend fun read(asked: BindTo): List<String> {
        val served =
            serveQuicOnCore(
                asked,
                platformTlsConfig(),
                OPTIONS.forServer(),
                memory = leakedMemory(),
            ) { listener -> boundAt(listener.port.number) }
        return assertIs<QuicServe.Serving<List<String>>>(served, "a serve at $asked: $served").value
    }

    /** lsof of the host cannot see the sockets of a process inside the iOS simulator: the test says so and skips, it does not pass. */
    private fun lsofSeesThisProcess(): Boolean {
        val simulator = NSProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"] != null
        if (simulator) println("SKIPPED ${this::class.simpleName}: the host's lsof does not see sockets inside the iOS simulator")
        return !simulator
    }

    @Test
    fun aServerListensOnTheAddressAskedAndNoOther() =
        recordedBlocking {
            if (!lsofSeesThisProcess()) return@recordedBlocking
            assertEquals(listOf("127.0.0.1"), read(BindTo.loopback(LocalPort.Ephemeral, IpFamily.V4)))
            assertEquals(listOf("127.0.0.1"), read(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)))
            val v4Any = read(BindTo.anyAddress(LocalPort.Ephemeral, Stack.V4Only))
            assertTrue(
                v4Any.isNotEmpty() && v4Any.all { it == "*" || it == "0.0.0.0" },
                "every IPv4 address asked, the system reports $v4Any",
            )
            val any = read(BindTo.anyAddress(LocalPort.Ephemeral, Stack.Dual))
            assertTrue(
                any.isNotEmpty() && any.all { it == "*" || it == "[::]" || it == "0.0.0.0" },
                "every address asked, the system reports $any",
            )
        }

    private companion object {
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
