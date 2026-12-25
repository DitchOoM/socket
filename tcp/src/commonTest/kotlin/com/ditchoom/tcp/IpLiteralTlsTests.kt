@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.address.Sni
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A TLS client dialling an IP literal: it sends no SNI (RFC 6066 section 3 allows a DNS name only, and a JSSE server answers
 * an IP there with a fatal alert), connects with the certificate check off, and with it on matches the IP against the
 * certificate's IP SANs.
 */
class IpLiteralTlsTests {
    private fun tcp() = networkCapabilities().transports.contains(TransportKind.TCP)

    @Test
    fun theOneSniRuleSendsNoNameForAnIpLiteral() {
        assertEquals(Sni.None, Host("127.0.0.1").sni)
        assertEquals(Sni.None, Host("::1").sni)
        assertEquals(Sni.None, Host("fe80::1").sni)
        assertEquals(Sni.None, Host("[::1]").sni)
        assertEquals(Sni.Name(Host("localhost") as Host.Name), Host("localhost").sni)
        assertEquals(Sni.Name(Host("example.com") as Host.Name), Host("example.com").sni)
        assertEquals(Sni.Name(Host("a1.b2") as Host.Name), Host("a1.b2").sni)
    }

    @Test
    fun noHostTextNamesAZone() {
        for (text in listOf("fe80::1%en0", "[fe80::1%en0]", "[fe80::1%25en0]", "::1%lo0")) {
            assertIs<HostParse.Invalid>(Host.parse(text), text)
        }
    }

    // A zone is given typed, the way an application that means one gives it: a Host.Literal of an address parsed with its zone.
    @Test
    fun anIpv6AddressWithAZoneSendsNoNameEitherWay() {
        assertEquals(Sni.None, hostAsAnApplicationGivesIt("fe80::1%en0").sni)
        assertEquals(Sni.None, hostAsAnApplicationGivesIt("[fe80::1%en0]").sni)
        assertEquals(Sni.None, hostAsAnApplicationGivesIt("::1%lo0").sni)
    }

    @Test
    fun theCertificateIsMatchedOnTheAddressWithoutItsBracketsOrZone() {
        assertEquals("fe80::1", hostAsAnApplicationGivesIt("fe80::1%en0").certificateHost)
        assertEquals("fe80::1", hostAsAnApplicationGivesIt("[fe80::1%en0]").certificateHost)
        assertEquals("::1", Host("[::1]").certificateHost)
        assertEquals("::1", Host("::1").certificateHost)
        assertEquals("127.0.0.1", Host("127.0.0.1").certificateHost)
        assertEquals("localhost", Host("localhost").certificateHost)
        assertEquals("example.com", Host("example.com").certificateHost)
    }

    @Test
    fun aClientHelloToAnIpLiteralCarriesNoServerName() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcp()) return@runTestNoTimeSkipping
            val names = serverNameOfClientHelloTo("127.0.0.1") ?: return@runTestNoTimeSkipping
            assertEquals(ServerNameSeen.Absent, names)
        }

    @Test
    fun aClientHelloToADnsNameCarriesItAsTheServerName() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcp()) return@runTestNoTimeSkipping
            val names = serverNameOfClientHelloTo("localhost") ?: return@runTestNoTimeSkipping
            assertEquals(ServerNameSeen.Named("localhost"), names)
        }

    @Test
    fun anIpLiteralConnectsWithTheCertificateCheckOff() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcp() || cannotStartNodeTlsServerHere(IpLiteralTlsTests::class)) return@runTestNoTimeSkipping
            val server = startSessionTlsServer(TlsVersion.Tls13)
            try {
                val config =
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(10.seconds),
                        tls = TlsConfig.Insecure,
                    )
                connectTcp(Dial("127.0.0.1", server.port), config) {
                    write { writeText("hi") }.orThrow()
                }.orReturn { error("no connection: $it") }
            } finally {
                server.close()
            }
        }

    @Test
    fun anIpLiteralTheCertificateNamesIsAcceptedWhenTheNameIsChecked() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            // A simulator with no trust daemon accepts any chain it cannot evaluate (NWHelpers.def).
            if (!tcp() || cannotCheckTlsChainHere(IpLiteralTlsTests::class)) return@runTestNoTimeSkipping
            val server = startTrustedNameServer(TlsVersion.Tls13)
            try {
                trustingTheTestCertificate { trusted ->
                    val check = CertificateCheck.Required(HostnameCheck.Required)
                    val config = anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check))
                    assertEquals(HandshakeSeen.Full, trusted.client(config).handshakeAs("127.0.0.1", server.port))
                }
            } finally {
                server.close()
            }
        }

    /**
     * The certificate names ::1, and the address is dialled in the forms a caller may write it: in brackets, and with a zone.
     * Each must be matched on the address ([certificateHost]) by every platform's engine, not on the text it was written as.
     * The name resolution answers loopback for the address, so the dial reaches the server wherever ::1 is not bound.
     */
    @Test
    fun anIpv6LiteralInBracketsOrWithAZoneIsMatchedOnTheAddressWhenTheNameIsChecked() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcp() || cannotCheckTlsChainHere(IpLiteralTlsTests::class)) return@runTestNoTimeSkipping
            val check = CertificateCheck.Required(HostnameCheck.Required)
            val config = anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check))
            // A server of its own per form: the three are one address, and a session cache keys a session by the peer's
            // address and port, so a second form dialling the first's server would (correctly) resume its session and
            // never check the certificate against its name. A new port is a new peer, so each form is a full handshake.
            for (host in listOf("[::1]", "::1%lo0", "[::1%lo0]")) {
                val server = startTrustedNameServer(TlsVersion.Tls13)
                try {
                    trustingTheTestCertificate { trusted ->
                        assertEquals(HandshakeSeen.Full, trusted.client(config).handshakeAs(host, server.port), host)
                    }
                } finally {
                    server.close()
                }
            }
        }

    /** What the first TLS record a client sent to [host] said of the name; null, after a recorded skip, where no server can run here. */
    private suspend fun serverNameOfClientHelloTo(host: String): ServerNameSeen? {
        val server =
            TcpListener.bindLoopback(0).orReturn {
                recordSkip(IpLiteralTlsTests::class, SkipReason.TransportUnavailable("no loopback listener can be bound here: $it"))
                return null
            }
        try {
            val hello = CompletableDeferred<List<Byte>>()
            return coroutineScope {
                val serving =
                    launch(Dispatchers.Default) {
                        server.serve {
                            val first = readCopyOrNull(Deadline.Within(10.seconds))
                            val bytes = ArrayList<Byte>()
                            if (first != null) {
                                while (first.hasRemaining()) bytes.add(first.readByte())
                                first.freeIfNeeded()
                            }
                            hello.complete(bytes)
                        }
                    }
                try {
                    val config =
                        TcpConfig.client(
                            TransportConfig.Default
                                .leaked()
                                .withConnectTimeout(10.seconds)
                                .withNameResolution(anyNameIsLoopback(TlsConfig.Insecure).nameResolution),
                            tls = TlsConfig.Insecure,
                        )
                    // The server never answers, so the handshake fails; what it received is the point.
                    connectTcp(loopbackDialAs(host, server.port.number), config) { }
                    parseServerName(withTimeout(10.seconds) { hello.await() }.toByteArray())
                } finally {
                    serving.cancelAndJoin()
                }
            }
        } finally {
            server.stopAccepting()
        }
    }

    private fun parseServerName(record: ByteArray): ServerNameSeen {
        fun u8(i: Int) = record[i].toInt() and 0xFF

        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        if (record.size < 44 || u8(0) != 0x16 || u8(5) != 0x01) fail("not a ClientHello: ${record.size} bytes")
        var i = 5 + 4 + 2 + 32
        i += 1 + u8(i)
        i += 2 + u16(i)
        i += 1 + u8(i)
        val end = i + 2 + u16(i)
        i += 2
        while (i + 4 <= end) {
            val type = u16(i)
            val len = u16(i + 2)
            if (type == 0) {
                // server_name_list: length(2), name_type(1), host_name length(2), host_name
                val nameLen = u16(i + 4 + 3)
                return ServerNameSeen.Named(record.decodeToString(i + 4 + 5, i + 4 + 5 + nameLen))
            }
            i += 4 + len
        }
        return ServerNameSeen.Absent
    }

    private sealed interface ServerNameSeen {
        data object Absent : ServerNameSeen

        data class Named(
            val name: String,
        ) : ServerNameSeen
    }
}
