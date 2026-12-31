package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.address.HostProblem
import com.ditchoom.address.InvalidHost
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsResumption
import com.ditchoom.transport.tls.TlsVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Reconnecting to a TLS server resumes the session, and only to the same port under the same trust: resuming skips the
 * certificate. The evidence is the server's own ([startSessionTlsServer]).
 */
class TlsReconnectTests {
    private val resumed = if (reconnectsOver(TlsVersion.Tls13) == Reconnects.NotResumed) TlsVersion.Tls12 else TlsVersion.Tls13

    @Test
    fun reconnectingResumesOnTls13() = reconnectingResumes(TlsVersion.Tls13)

    @Test
    fun reconnectingResumesOnTls12() = reconnectingResumes(TlsVersion.Tls12)

    private fun reconnectingResumes(version: TlsVersion) =
        sessionTest(version, tellsSessionsApart = true) { server ->
            val seen = List(3) { handshakeWith(server.port, TlsConfig.Insecure).first }
            when (reconnectsOver(version)) {
                Reconnects.Resumed -> assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed, HandshakeSeen.Resumed), seen)
                Reconnects.ResumedEverySecondTime ->
                    assertEquals(
                        listOf(HandshakeSeen.Full, HandshakeSeen.Resumed, HandshakeSeen.Full),
                        seen,
                    )
                // The platform's public API offers no resumption: the server sees a full handshake every time.
                Reconnects.NotResumed -> assertEquals(List(3) { HandshakeSeen.Full }, seen)
            }
        }

    @Test
    fun theClientSaysWhatTheServerSawOnTls13() = theClientSaysWhatTheServerSaw(TlsVersion.Tls13)

    @Test
    fun theClientSaysWhatTheServerSawOnTls12() = theClientSaysWhatTheServerSaw(TlsVersion.Tls12)

    /** [Tls.Negotiated.resumption] never contradicts the server: a full handshake is [TlsResumption.Full], a resumed one is not; only Network.framework does not say. */
    private fun theClientSaysWhatTheServerSaw(version: TlsVersion) =
        sessionTest(version, tellsSessionsApart = true) { server ->
            repeat(3) {
                val (seen, resumption) = resumptionWith(server.port)
                val agrees =
                    when (resumption) {
                        TlsResumption.Unreported -> tlsServerEngine == TlsServerEngine.NetworkFramework
                        TlsResumption.Full -> seen == HandshakeSeen.Full
                        // TLS 1.3 resumes only from a ticket (RFC 8446 §2.2).
                        TlsResumption.Ticket -> seen == HandshakeSeen.Resumed
                        TlsResumption.SessionId, TlsResumption.Resumed -> seen == HandshakeSeen.Resumed && version == TlsVersion.Tls12
                    }
                assertTrue(agrees, "connection ${it + 1}: the server saw $seen, the client said $resumption")
            }
        }

    /** The protocols offered are no part of a session (RFC 8446 section 4.2.10 ties them to 0-RTT only). */
    @Test
    fun aResumedConnectionNegotiatesItsOwnProtocol() =
        sessionTest(resumed, listOf("h2", "http/1.1"), tellsSessionsApart = true) { server ->
            val seen =
                listOf(ApplicationProtocol("h2"), ApplicationProtocol("http/1.1")).map {
                    handshakeWith(server.port, TlsConfig.Insecure.withApplicationProtocols(listOf(it)))
                }
            assertEquals(
                listOf(
                    HandshakeSeen.Full to ProtocolNegotiation.Agreed(ApplicationProtocol("h2")),
                    HandshakeSeen.Resumed to ProtocolNegotiation.Agreed(ApplicationProtocol("http/1.1")),
                ),
                seen,
            )
        }

    @Test
    fun aSessionIsNotOfferedToAnotherPortOnTls13() = aSessionIsNotOfferedToAnotherPort(TlsVersion.Tls13)

    @Test
    fun aSessionIsNotOfferedToAnotherPortOnTls12() = aSessionIsNotOfferedToAnotherPort(TlsVersion.Tls12)

    private fun aSessionIsNotOfferedToAnotherPort(version: TlsVersion) =
        sessionTest(version, tellsSessionsApart = true) { server ->
            handshakeWith(server.port, TlsConfig.Insecure)
            assertEquals(HandshakeSeen.Full, handshakeWith(server.otherPort, TlsConfig.Insecure).first)
        }

    @Test
    fun anUncheckedSessionIsNotResumedByAConnectionThatChecksOnTls13() = anUncheckedSessionIsNotResumed(TlsVersion.Tls13)

    @Test
    fun anUncheckedSessionIsNotResumedByAConnectionThatChecksOnTls12() = anUncheckedSessionIsNotResumed(TlsVersion.Tls12)

    private fun anUncheckedSessionIsNotResumed(version: TlsVersion) =
        sessionTest(version, checksTheChain = true) { server ->
            handshakeWith(server.port, TlsConfig.Insecure)
            assertTlsRefused(
                dialFailure(
                    "127.0.0.1",
                    server.port,
                    TcpConfig
                        .client(
                            TransportConfig.Default
                                .leaked()
                                .withConnectTimeout(10.seconds),
                            tls = TlsConfig.Default,
                        ),
                ),
            )
        }

    private fun sessionTest(
        version: TlsVersion,
        alpn: List<String> = emptyList(),
        tellsSessionsApart: Boolean = false,
        checksTheChain: Boolean = false,
        block: suspend (SessionTlsServer) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        val needs = if (checksTheChain) arrayOf(HostNeed.NodeTlsServer, HostNeed.TrustEvaluation) else arrayOf(HostNeed.NodeTlsServer)
        if (cannotRunHere(TlsReconnectTests::class, *needs)) return@runTestNoTimeSkipping
        // The server tells a full handshake from a resumed one by the session's creation time, which ART keeps in whole seconds.
        if (tellsSessionsApart && skippedOnArt(TlsReconnectTests::class, "ART's SSLSession.creationTime has one-second granularity")) {
            return@runTestNoTimeSkipping
        }
        val server = startSessionTlsServer(version, alpn)
        try {
            block(server)
        } finally {
            server.close()
        }
    }
}

/** Connects, says hi, and answers what the server saw (its tickets come before its first byte) and the protocol agreed on. */
internal suspend fun handshakeWith(
    port: Int,
    tls: TlsConfig,
): Pair<HandshakeSeen, ProtocolNegotiation> =
    connectTcp(Dial("127.0.0.1", port), tls, config = (TransportConfig.Default.leaked().withConnectTimeout(10.seconds))) {
        val socket = this
        socket.write { writeText("hi") }.orThrow()
        HandshakeSeen.valueOf(socket.readString(deadline = 10.seconds)) to socket.negotiated.alpn
    }.orReturn { error("no connection: $it") }

/** What the server saw of a connection to [port], and what the client says of it. */
private suspend fun resumptionWith(port: Int): Pair<HandshakeSeen, TlsResumption> =
    connectTcp(
        Dial("127.0.0.1", port),
        TlsConfig.Insecure,
        config =
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(10.seconds),
    ) {
        write { writeText("hi") }.orThrow()
        HandshakeSeen.valueOf(readString(deadline = 10.seconds)) to negotiated.resumption
    }.orReturn { error("no connection: $it") }

/**
 * [text] as a host an application hands over: no host text names a zone (RFC 6874 is not offered, [HostProblem.ZoneInText]), so a text
 * with one is the address parsed with its zone, the typed `Host.Literal` an application builds for a link-local peer.
 */
internal fun hostAsAnApplicationGivesIt(text: String): Host =
    when (val parsed = Host.parse(text)) {
        is HostParse.Parsed -> parsed.host
        is HostParse.Invalid ->
            if (parsed.problem is HostProblem.ZoneInText) {
                Host.Literal(IpAddress(text.removePrefix("[").removeSuffix("]")))
            } else {
                throw InvalidHost(parsed.text, parsed.problem)
            }
    }

/** [handshakeWith] through this unopened socket, whose config is [anyNameIsLoopback]'s. */
internal suspend fun TcpClientConnection.handshakeAs(
    host: String,
    port: Int,
): HandshakeSeen =
    try {
        open(loopbackDialAs(host, port))
        write { writeText("hi") }.orThrow()
        HandshakeSeen.valueOf(readString(deadline = 10.seconds))
    } finally {
        close()
    }

/**
 * A dial that reaches the loopback server on [port] while presenting [host] as the peer's identity: a name resolves (through
 * [anyNameIsLoopback]) to loopback, and an address literal, which names itself and is never resolved, is dialed at the
 * loopback endpoint with the literal as its identity.
 */
internal fun loopbackDialAs(
    host: String,
    port: Int,
): Dial =
    when (val identity = hostAsAnApplicationGivesIt(host)) {
        is Host.Name -> Dial.HostPort(identity, Port(port))
        is Host.Literal -> Dial.Endpoints(SocketAddress(IpAddress("127.0.0.1"), Port(port)), identity = identity)
    }

internal fun anyNameIsLoopback(tls: TlsConfig) =
    TcpConfig.client(
        TransportConfig.Default.leaked().withConnectTimeout(10.seconds).withNameResolution(
            NameResolution.Via {
                Resolution.Resolved(listOf(IpAddress("127.0.0.1")))
            },
        ),
        tls = tls,
    )

/** A self-signed root that issued nothing a test server presents. */
internal val UNRELATED_ROOT_PEM =
    """
    -----BEGIN CERTIFICATE-----
    MIIBXjCCAQSgAwIBAgIUCheJiyuV6cy79Qs+M8Ku5J2ax5EwCgYIKoZIzj0EAwIw
    FDESMBAGA1UEAwwJdW5yZWxhdGVkMCAXDTI2MTIwODIzMzEzMVoYDzIxMjYxMTE0
    MjMzMTMxWjAUMRIwEAYDVQQDDAl1bnJlbGF0ZWQwWTATBgcqhkjOPQIBBggqhkjO
    PQMBBwNCAAS1p2AvJ4Syof+jS9OCeajpIro7rbP7ri9N1RtXZA6KIxxfIxmyciwT
    4dNcgx9INz8ss68cuFIH8BBzMEGGFgjRozIwMDAdBgNVHQ4EFgQUIXi1eKOegCJI
    C2fVifId18jZ9dgwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNIADBFAiB9
    vbLhccB4zrI/wGNi6yLMtVspnWqT/l/nxC2tGC/z3wIhAO27Gay2lq46uFhnDQPW
    8ehPg4ZcYCkKy79EFp4B0GY9
    -----END CERTIFICATE-----
    """.trimIndent()
