package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.Stack
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What a listener says it bound is what was asked, read back from the system and not from the listener: a bind that names an
 * address listens on that address alone, and one that names none listens on every address. An engine that cannot listen on
 * the one address asked refuses the bind with a reason.
 */
class ListenAddressContractTests {
    private fun tcp() = tcpAvailable()

    private fun wildcard(address: String) = address == "*" || address == "0.0.0.0" || address == "[::]"

    /** The addresses of [reported] that are not wildcards, and whether any is. */
    private fun assertListensOn(
        asked: BindTo,
        reported: List<String>,
        exactly: Set<String>,
    ) {
        assertEquals(exactly, reported.toSet(), "asked $asked, the system reports $reported")
    }

    /** [readBack] of what [asked] makes of [port]'s port, with another one when somebody took it before our bind did. */
    private suspend fun readBack(
        asked: (LocalPort) -> BindTo,
        port: (Int) -> LocalPort,
        tls: Boolean,
        check: suspend (asked: BindTo, reported: List<String>) -> Unit,
    ) {
        repeat(PORTS_TRIED - 1) {
            try {
                return readBack(asked(port(freePort())), tls, check)
            } catch (e: TransportException) {
                if (e.failure !is TransportFailure.Listen.AddressInUse) throw e
            }
        }
        readBack(asked(port(freePort())), tls, check)
    }

    private suspend fun readBack(
        asked: BindTo,
        tls: Boolean,
        check: suspend (asked: BindTo, reported: List<String>) -> Unit,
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
            check(asked, reported)
        } finally {
            server.close()
        }
    }

    private suspend fun allCases(tls: Boolean) {
        val loopbackV4 = setOf("127.0.0.1")
        for (port in listOf<(Int) -> LocalPort>({ LocalPort.Ephemeral }, { LocalPort.At(Port(it)) })) {
            readBack({ where -> BindTo.loopback(where, IpFamily.V4) }, port, tls) { asked, got -> assertListensOn(asked, got, loopbackV4) }
            readBack({ where -> BindTo.at(IpAddress("127.0.0.1"), where) }, port, tls) { asked, got ->
                assertListensOn(asked, got, loopbackV4)
            }
            readBack({ where -> BindTo.anyAddress(where, Stack.V4Only) }, port, tls) { asked, got ->
                assertTrue(got.isNotEmpty() && got.all { wildcard(it) }, "asked every IPv4 address, the system reports $got")
            }
            readBack({ where -> BindTo.anyAddress(where, Stack.Dual) }, port, tls) { asked, got ->
                assertTrue(got.isNotEmpty() && got.all { wildcard(it) }, "asked every address, the system reports $got")
            }
            if (ipv6Loopback()) {
                readBack({ where -> BindTo.loopback(where, IpFamily.V6) }, port, tls) { asked, got ->
                    assertListensOn(asked, got, setOf("[::1]"))
                }
            }
            val lan = lanAddress()
            if (lan != null) {
                val address = IpAddress(lan)
                readBack({ where -> BindTo.at(address, where) }, port, tls) { asked, got ->
                    assertListensOn(asked, got, setOf(lan))
                }
            }
        }
    }

    /** A port that was free a moment ago: the system's own pick, released. Another process may take it before we bind it. */
    private suspend fun freePort(): Int {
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
        } catch (e: Throwable) {
            println("no IPv6 loopback listener: $e")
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

    /**
     * The first connection the listener accepts is the one dialled to 127.0.0.1 after the attempt on the other address: the
     * listener never got that attempt, whether the system refused it or left it without an answer.
     */
    @Test
    fun aLoopbackListenerNeverGetsAConnectionToTheMachinesOwnOtherAddress() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val lan = lanAddress() ?: return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
            try {
                val accepted = server.bind(loopbackAt(0))
                val port = server.port().number
                coroutineScope {
                    val firstAccepted =
                        async {
                            val connection = accepted.first()
                            try {
                                connection.remotePort().number()
                            } finally {
                                connection.close()
                            }
                        }
                    val attempt = TcpConnection.connect(Dial(lan, port), TransportConfig.Default.leaked().withConnectTimeout(2.seconds))
                    val notReached = attempt.fold({ connectedTo(lan, it) }, ::notReached)
                    val own = TcpConnection.connect(Dial("127.0.0.1", port), TransportConfig.Default.leaked())
                    val connection = own.getOrElse { fail("no connection to 127.0.0.1: $it") }
                    try {
                        assertEquals(
                            connection.localPort().number(),
                            firstAccepted.await(),
                            "the listener got the attempt on $lan ($notReached)",
                        )
                    } finally {
                        connection.close()
                    }
                }
            } finally {
                server.close()
            }
        }

    private suspend fun connectedTo(
        address: String,
        connection: TcpConnection,
    ): Nothing {
        connection.close()
        fail("connected to $address, where a listener that asked for 127.0.0.1 is not")
    }

    /** The two ways an attempt does not reach a listener on another address. */
    private enum class NotReached { Refused, NoAnswer }

    /** Windows repeats a refused SYN for about 2 s, and a firewall may drop it: no answer there, a refusal elsewhere. */
    private fun notReached(why: Failure): NotReached =
        when (val failure = (why as? Unreachable)?.why) {
            is TransportFailure.Connect.Refused -> NotReached.Refused
            is TransportFailure.Timeout.Connect, is TransportFailure.Connect.OsTimedOut -> NotReached.NoAnswer
            else -> fail("neither refused nor unanswered: $failure ($why)")
        }

    @Test
    fun anAddressThatIsNotThisMachinesIsRefusedAtTheBind() =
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

    private companion object {
        const val PORTS_TRIED = 10
    }
}
