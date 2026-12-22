package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.Stack
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a listener says it bound is what was asked, read back from the system and not from the listener: a bind that names an
 * address listens on that address alone, and one that names none listens on every address. An engine that cannot listen on
 * the one address asked refuses the bind with a reason; none listens wider.
 */
class ListenAddressContractTests {
    private fun tcp() = networkCapabilities().transports.contains(TransportKind.TCP)

    private fun wildcard(address: String) = address == "*" || address == "0.0.0.0" || address == "[::]"

    /** The addresses of [reported] that are not wildcards, and whether any is. */
    private fun assertListensOn(
        asked: BindTo,
        reported: List<String>,
        exactly: Set<String>,
    ) {
        assertEquals(exactly, reported.toSet(), "asked $asked, the system reports $reported")
    }

    private suspend fun readBack(
        asked: BindTo,
        tls: Boolean,
        check: suspend (port: Int, reported: List<String>) -> Unit,
    ) {
        val server =
            PlatformTcpListener.allocate(
                TcpConfig.server(TransportConfig.Default.leaked(), tls = if (tls) testServerTls() else ServerTls.Plaintext),
            )
        try {
            if (tls && server !is TlsTerminatingServer) return
            server.bind(asked)
            val port = server.port().number
            val reported = listeningLocalAddresses(port) ?: return
            check(port, reported)
        } finally {
            server.close()
        }
    }

    private suspend fun allCases(tls: Boolean) {
        val loopbackV4 = setOf("127.0.0.1")
        for (port in listOf<(Int) -> LocalPort>({ LocalPort.Ephemeral }, { LocalPort.At(Port(it)) })) {
            // a named port is the one a first bind was given
            val named = namedPort()
            val where = port(named)
            readBack(BindTo.loopback(where, IpFamily.V4), tls) { _, got -> assertListensOn(BindTo.loopback(where), got, loopbackV4) }
            readBack(BindTo.at(IpAddress("127.0.0.1"), where), tls) { _, got ->
                assertListensOn(BindTo.at(IpAddress("127.0.0.1"), where), got, loopbackV4)
            }
            readBack(BindTo.anyAddress(where, Stack.V4Only), tls) { _, got ->
                assertTrue(got.isNotEmpty() && got.all { wildcard(it) }, "asked every IPv4 address, the system reports $got")
            }
            readBack(BindTo.anyAddress(where, Stack.Dual), tls) { _, got ->
                assertTrue(got.isNotEmpty() && got.all { wildcard(it) }, "asked every address, the system reports $got")
            }
            if (ipv6Loopback()) {
                readBack(BindTo.loopback(where, IpFamily.V6), tls) { _, got ->
                    assertListensOn(BindTo.loopback(where, IpFamily.V6), got, setOf("[::1]"))
                }
            }
            val lan = lanAddress()
            if (lan != null) {
                val address = IpAddress(lan)
                readBack(BindTo.at(address, where), tls) { _, got ->
                    assertListensOn(BindTo.at(address, where), got, setOf(lan))
                }
            }
        }
    }

    /** A port that was free a moment ago: the system's own pick, released. */
    private suspend fun namedPort(): Int {
        val probe = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
        return try {
            probe.bind(loopbackAt(0))
            probe.port().number
        } finally {
            probe.close()
        }
    }

    private suspend fun ipv6Loopback(): Boolean {
        val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
        return try {
            server.bind(BindTo.loopback(LocalPort.Ephemeral, IpFamily.V6))
            true
        } catch (_: Throwable) {
            // swallowed-cause-ok: a bind that fails means this machine has no IPv6 loopback; the case is skipped
            false
        } finally {
            server.close()
        }
    }

    @Test
    fun aPlainListenerListensOnTheAddressAskedAndNoOther() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            allCases(tls = false)
        }

    @Test
    fun aTlsListenerListensOnTheAddressAskedAndNoOther() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            allCases(tls = true)
        }

    @Test
    fun aLoopbackListenerRefusesAConnectionToTheMachinesOwnOtherAddress() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val lan = lanAddress() ?: return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
            try {
                server.bind(loopbackAt(0))
                val dialed =
                    runCatching {
                        // swallowed-cause-ok: the refusal is the assertion, read below
                        TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(10.seconds)).also {
                            it.open(Dial(lan, server.port().number))
                        }
                    }
                dialed.getOrNull()?.close()
                assertTrue(
                    dialed.exceptionOrNull() is TransportException,
                    "a connection to $lan reached a listener that asked for 127.0.0.1",
                )
            } finally {
                server.close()
            }
        }

    @Test
    fun anAddressThatIsNotThisMachinesIsRefusedAtTheBindAndNeverListenedOnWider() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
            try {
                // 192.0.2.1 is a documentation address (RFC 5737): no interface of this machine holds it.
                val refused = runCatching { server.bind(BindTo.at(IpAddress("192.0.2.1"), LocalPort.Ephemeral)) }
                val thrown = refused.exceptionOrNull()
                assertTrue(thrown is TransportException, "a bind to an address no interface holds gave $refused")
                assertTrue(thrown.failure is TransportFailure.Listen.AddressNotLocal, "refused as ${thrown.failure}")
            } finally {
                server.close()
            }
        }
}
