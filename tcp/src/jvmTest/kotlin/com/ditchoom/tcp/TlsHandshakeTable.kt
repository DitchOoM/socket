@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Port
import com.ditchoom.io.Clocks
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Script
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What the server saw of the client's name, from the ClientHello's server_name extension. */
internal sealed interface ServerNameOnWire {
    data object Absent : ServerNameOnWire

    data class Named(
        val name: String,
    ) : ServerNameOnWire
}

/** How a TLS client's handshake against an in-memory JSSE server ended, and what name it put on the wire. */
internal sealed interface HandshakeVerdict {
    val sni: ServerNameOnWire

    /** Completed; [protocol] is the ALPN answer. */
    data class Established(
        override val sni: ServerNameOnWire,
        val protocol: String,
    ) : HandshakeVerdict

    /** The server's certificate was refused for [fault] (`ServerCertificateRejectedException`, reason TlsBadCertificate). */
    data class CertificateRefused(
        override val sni: ServerNameOnWire,
        val fault: ChainFault,
    ) : HandshakeVerdict {
        /** The platform's words for it, no part of what a row is held to. */
        var said: String = ""
            private set

        fun saying(text: String): CertificateRefused = also { it.said = text }
    }

    /** The server answered no_application_protocol: `NoApplicationProtocolException` naming the offer. */
    data class NoCommonProtocol(
        override val sni: ServerNameOnWire,
        val offered: List<String>,
    ) : HandshakeVerdict

    /** The connect ended before it began ([TlsFault.ServerNameNotTaken]): JSSE takes no such server name, and the certificate was to be checked against it. */
    data class NameNotTaken(
        val name: String,
    ) : HandshakeVerdict {
        override val sni: ServerNameOnWire get() = ServerNameOnWire.Absent
    }

    /** Failed another way: the exception's type and its reason. */
    data class Failed(
        override val sni: ServerNameOnWire,
        val type: String,
        val reason: String,
    ) : HandshakeVerdict
}

/** What the server of a row is, and what the client trusts. */
internal class Peerhood(
    val identity: TlsNamesFixtures.Identity = TlsNamesFixtures.NAMES,
    val trusts: TlsNamesFixtures.Identity = identity,
    /** The protocols the server supports, in its order; null implements no ALPN. */
    val alpn: List<String>? = null,
)

internal class HandshakeInput(
    val host: String,
    val check: CertificateCheck,
    val offer: List<String> = emptyList(),
    val peer: Peerhood = Peerhood(),
    val protocol: String = "TLSv1.3",
    /** Where the client's engine comes from: the JDK's, unless a row brings another provider's. */
    val contexts: () -> TlsClientContexts = { TlsClientContexts(Clocks.System.wall) },
)

/**
 * A client [JvmTlsHandler] (the stack's own: its engine configuration, its SNI, its error typing) handshaking with a JSSE
 * server engine joined in memory, so a row costs a handshake and no socket. What the engines do with a name they are
 * handed (matching a SAN, a wildcard) is the JDK's; what the row holds is what the stack hands them and how it reports their
 * verdict. Hosts are documentation addresses and reserved names: nothing is resolved or dialled.
 */
internal object HandshakeRig {
    fun run(input: HandshakeInput): HandshakeVerdict =
        withTrust(input.peer.trusts) { runBlocking { withTimeout(30.seconds) { handshake(input) } } }

    private suspend fun handshake(input: HandshakeInput): HandshakeVerdict {
        val server = serverContext(input.peer.identity).createSSLEngine().apply { useClientMode = false }
        server.enabledProtocols = arrayOf(input.protocol)
        input.peer.alpn?.let { names ->
            server.sslParameters = server.sslParameters.also { it.applicationProtocols = names.toTypedArray() }
        }
        val toServer = Channel<ByteArray>(Channel.UNLIMITED)
        val toClient = Channel<ByteArray>(Channel.UNLIMITED)
        val firstFlight = ByteArrayOutputStream()
        var head: ByteBuffer? = null
        val config =
            TlsConfig.Default
                .withCertificateCheck(input.check)
                .withApplicationProtocols(input.offer.map { ApplicationProtocol(it) })
        val client =
            JvmTlsHandler(
                config = config,
                side = TlsSide.Client(hostAsAnApplicationGivesIt(input.host), Port(443)),
                rawRead = { room, _ ->
                    // The room is asked for when bytes are given, as the socket does.
                    val buffer by lazy(LazyThreadSafetyMode.NONE) { room.room() }
                    val chunk =
                        head?.takeIf { it.hasRemaining() }
                            ?: ByteBuffer
                                .wrap(
                                    try {
                                        toClient.receive()
                                    } catch (_: ClosedReceiveChannelException) {
                                        throw TransportException(TransportFailure.Closed.EndOfStream)
                                    },
                                ).also { head = it }
                    val into = buffer.byteBuffer
                    val n = minOf(into.remaining(), chunk.remaining())
                    into.put(into.position(), chunk, chunk.position(), n)
                    into.position(into.position() + n)
                    chunk.position(chunk.position() + n)
                    n
                },
                rawWrite = { buffer, _ ->
                    val from = buffer.byteBuffer
                    val bytes = ByteArray(from.remaining()).also { from.get(it) }
                    if (toServer.isClosedForSend.not()) {
                        synchronized(firstFlight) { if (firstFlight.size() == 0) firstFlight.write(bytes) }
                        toServer.send(bytes)
                    }
                    bytes.size
                },
                contexts = input.contexts(),
                clock = Clocks.System.monotonic,
                answerWithin = Duration.INFINITE,
            )
        var outcome: Throwable? = null
        coroutineScope {
            val serving =
                launch {
                    try {
                        serve(server, toServer, toClient)
                    } catch (_: CancellationException) {
                        // the client is done
                    } catch (_: javax.net.ssl.SSLException) {
                        // The server's own refusal: the alert it owes the client goes out before the connection ends.
                        val out = ByteBuffer.allocate(server.session.packetBufferSize)
                        server.wrap(ByteBuffer.allocate(0), out)
                        out.flip()
                        if (out.hasRemaining()) toClient.send(ByteArray(out.remaining()).also { out.get(it) })
                    } finally {
                        toClient.close()
                    }
                }
            try {
                client.handshake(10.seconds)
            } catch (e: Throwable) {
                outcome = e
            }
            serving.cancel()
        }
        val failure = outcome
        val tree = (failure as? TransportException)?.failure
        // Nothing was sent: there is no ClientHello to read.
        if (tree is TlsFault.ServerNameNotTaken) return HandshakeVerdict.NameNotTaken(tree.name)
        val sni = serverNameOf(synchronized(firstFlight) { firstFlight.toByteArray() })
        if (failure == null) return established(client, sni)
        return when (tree) {
            is TransportFailure.Tls.NoApplicationProtocol -> HandshakeVerdict.NoCommonProtocol(sni, tree.offered.map { it.name })
            is TransportFailure.Tls.ServerCertificateRejected ->
                (tree.rejection as PeerCertificateRejection.ChainNotVerified).let {
                    HandshakeVerdict.CertificateRefused(sni, it.verdict.fault).saying(it.description)
                }
            else ->
                HandshakeVerdict.Failed(sni, failure.javaClass.simpleName, tree?.let { it::class.simpleName } ?: "none")
        }
    }

    private fun established(
        client: JvmTlsHandler,
        sni: ServerNameOnWire,
    ): HandshakeVerdict {
        val settled = client.settled as Tls.Negotiated
        val protocol =
            when (val n = settled.alpn) {
                is ProtocolNegotiation.Agreed -> n.protocol.name
                else -> n.toString()
            }
        return HandshakeVerdict.Established(sni, protocol)
    }

    private suspend fun serve(
        server: SSLEngine,
        toServer: Channel<ByteArray>,
        toClient: Channel<ByteArray>,
    ) {
        server.beginHandshake()
        val flight = ByteArrayOutputStream()
        val fromClient = ByteBuffer.allocate(1 shl 17)
        val app = ByteBuffer.allocate(server.session.applicationBufferSize)
        while (true) {
            when (server.handshakeStatus!!) {
                SSLEngineResult.HandshakeStatus.NEED_TASK -> while (true) server.delegatedTask?.run() ?: break
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val out = ByteBuffer.allocate(server.session.packetBufferSize)
                    server.wrap(ByteBuffer.allocate(0), out)
                    out.flip()
                    flight.write(ByteArray(out.remaining()).also { out.get(it) })
                    if (server.handshakeStatus != SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                        toClient.send(flight.toByteArray())
                        flight.reset()
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP,
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN,
                -> {
                    if (flight.size() > 0) {
                        toClient.send(flight.toByteArray())
                        flight.reset()
                    }
                    while (true) {
                        fromClient.flip()
                        val result = server.unwrap(fromClient, app)
                        fromClient.compact()
                        if (result.status != SSLEngineResult.Status.BUFFER_UNDERFLOW) break
                        fromClient.put(toServer.receive())
                    }
                }
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                SSLEngineResult.HandshakeStatus.FINISHED,
                -> {
                    if (flight.size() > 0) toClient.send(flight.toByteArray())
                    return
                }
            }
        }
    }

    private fun serverContext(identity: TlsNamesFixtures.Identity): SSLContext {
        val password = "names".toCharArray()
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pemBody(identity.key)))
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(identity.certificate.byteInputStream())
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry("server", key, password, arrayOf(certificate))
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }

    private fun pemBody(pem: String): ByteArray =
        Base64.getMimeDecoder().decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString(""))

    /** Runs [block] with the system trust store holding [anchor] alone (`javax.net.ssl.trustStore`), as the live TLS tests do. */
    private fun <T> withTrust(
        anchor: TlsNamesFixtures.Identity,
        block: () -> T,
    ): T {
        val file = File.createTempFile("tls-table-trust", ".p12")
        val keys = listOf("javax.net.ssl.trustStore" to file.path, "javax.net.ssl.trustStorePassword" to "changeit")
        val before = keys.map { (key, _) -> key to System.getProperty(key) }
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setCertificateEntry(
            "anchor",
            CertificateFactory.getInstance("X.509").generateCertificate(anchor.certificate.byteInputStream()),
        )
        file.outputStream().use { store.store(it, "changeit".toCharArray()) }
        keys.forEach { (key, value) -> System.setProperty(key, value) }
        try {
            return block()
        } finally {
            before.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }
            file.delete()
        }
    }

    /** The ClientHello's server_name (RFC 6066 section 3) in the first record [flight] holds. */
    private fun serverNameOf(flight: ByteArray): ServerNameOnWire {
        fun u8(i: Int) = flight[i].toInt() and 0xFF

        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        check(flight.size > 44 && u8(0) == 0x16 && u8(5) == 0x01) { "not a ClientHello: ${flight.size} bytes" }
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
                val nameLen = u16(i + 4 + 3)
                return ServerNameOnWire.Named(flight.decodeToString(i + 4 + 5, i + 4 + 5 + nameLen))
            }
            i += 4 + len
        }
        return ServerNameOnWire.Absent
    }
}

/**
 * What a TLS client does with a host, a [CertificateCheck] and an ALPN offer, through the JVM stack's own handshake code
 * against a JSSE server in memory. The same inputs, on the platforms whose engines are not in-memory, run live
 * (`HostnameCheckTests`, `IpLiteralTlsTests`, `TlsAlpnTests`): this table is where the name rules are held to the wire on the JVM.
 */
internal class TlsHandshakeTable : ConformanceTable<HandshakeVerdict>("tls-jvm-handshake") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 0)

    class Row(
        val id: CaseId.Rfc,
        val input: HandshakeInput,
        val verdict: HandshakeVerdict,
        val notDone: String? = null,
    )

    private val required = CertificateCheck.Required.Default
    private val chainOnly = CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped)

    private fun named(name: String) = ServerNameOnWire.Named(name)

    private val none = ServerNameOnWire.Absent

    private fun row(
        rfc: Int,
        section: String,
        rule: String,
        input: HandshakeInput,
        verdict: HandshakeVerdict,
        notDone: String? = null,
    ) = Row(CaseId.Rfc(rfc, section, rule), input, verdict, notDone)

    private fun ok(
        sni: ServerNameOnWire,
        protocol: String = "NotOffered",
    ) = HandshakeVerdict.Established(sni, protocol)

    private fun notTaken(name: String) = HandshakeVerdict.NameNotTaken(name)

    private fun mismatch(sni: ServerNameOnWire) = HandshakeVerdict.CertificateRefused(sni, ChainFault.NameMismatch)

    private fun at(
        host: String,
        check: CertificateCheck = required,
    ) = HandshakeInput(host, check)

    val rows: List<Row> =
        listOf(
            // RFC 9525 section 6: the reference identity is matched against the SANs of its own type.
            row(9525, "6.3", "a DNS name the certificate lists", at("names.test"), ok(named("names.test"))),
            row(9525, "6.3", "a DNS name the certificate does not list", at("other.test"), mismatch(named("other.test"))),
            row(9525, "6.3", "a wildcard covers one label", at("a.wild.test"), ok(named("a.wild.test"))),
            row(9525, "6.3", "a wildcard does not cover two labels", at("a.b.wild.test"), mismatch(named("a.b.wild.test"))),
            row(9525, "6.3", "a wildcard does not cover its own parent", at("wild.test"), mismatch(named("wild.test"))),
            row(9525, "6.3", "a trailing dot does not change the name", at("names.test."), ok(named("names.test"))),
            // Names of RFC 2181 section 11 that are no host names of RFC 952: JSSE takes neither its SNI nor its name check from them, so a
            // connect that checks the name ends before it dials, and one that checks none goes without SNI.
            row(9525, "6.3", "a name with an underscore under a wildcard", at("a_b.wild.test"), notTaken("a_b.wild.test")),
            row(9525, "6.3", "a label that begins with a hyphen under a wildcard", at("-a.wild.test"), notTaken("-a.wild.test")),
            row(9525, "6.3", "a name with an underscore, written absolute", at("a_b.wild.test."), notTaken("a_b.wild.test")),
            row(9525, "6.3", "a name with an underscore the certificate does not list", at("a_b.names.test"), notTaken("a_b.names.test")),
            row(9525, "6.3", "a name with an underscore, two labels under a wildcard", at("a_b.c.wild.test"), notTaken("a_b.c.wild.test")),
            row(5280, "6", "chain only: a name with an underscore", at("a_b.names.test", chainOnly), ok(none)),
            row(5280, "6", "skipped: a name with an underscore", at("a_b.names.test", CertificateCheck.Skipped), ok(none)),
            row(
                5280,
                "6",
                "chain only: a name with an underscore under an untrusted chain",
                HandshakeInput("a_b.wild.test", chainOnly, peer = Peerhood(TlsNamesFixtures.NAMES, trusts = TlsNamesFixtures.STRANGER)),
                HandshakeVerdict.CertificateRefused(none, ChainFault.UntrustedIssuer),
            ),
            row(
                5280,
                "6",
                "name checked: a name with an underscore under an untrusted chain ends before the chain is looked at",
                HandshakeInput("a_b.wild.test", required, peer = Peerhood(TlsNamesFixtures.NAMES, trusts = TlsNamesFixtures.STRANGER)),
                notTaken("a_b.wild.test"),
            ),
            row(
                9525,
                "6.3",
                "an internationalised name is matched by its A-label",
                at("bücher.example"),
                ok(named("xn--bcher-kva.example")),
            ),
            row(9525, "6.3", "an upper-case internationalised name too", at("BÜCHER.example"), ok(named("xn--bcher-kva.example"))),
            row(9525, "6.3", "an A-label the certificate lists", at("xn--bcher-kva.example"), ok(named("xn--bcher-kva.example"))),
            row(9525, "6.4", "an IPv4 address the certificate lists as an IP SAN", at("192.0.2.1"), ok(none)),
            row(9525, "6.4", "an IPv4 address it does not list", at("192.0.2.2"), mismatch(none)),
            row(9525, "6.4", "an IPv6 address the certificate lists as an IP SAN", at("2001:db8::1"), ok(none)),
            row(9525, "6.4", "an IPv6 address it does not list", at("2001:db8::2"), mismatch(none)),
            row(9525, "6.4", "a bracketed IPv6 literal is the address inside", at("[2001:db8::1]"), ok(none)),
            row(9525, "6.4", "a zone is no part of the address a certificate holds", at("2001:db8::1%en0"), ok(none)),
            row(9525, "6.4", "a bracketed IPv6 literal with a zone", at("[2001:db8::1%en0]"), ok(none)),
            row(9525, "6.4", "a zone does not make another address match", at("2001:db8::2%en0"), mismatch(none)),
            row(9525, "6.4", "an IP the certificate lists is not matched as a DNS name", at("192.0.2.1", chainOnly), ok(none)),
            // CertificateCheck outcomes: chain and name, each on its own.
            row(
                5280,
                "6",
                "name checked: a trusted chain for another name is refused",
                at("other.test", required),
                mismatch(named("other.test")),
            ),
            row(
                5280,
                "6",
                "chain only: a trusted chain for another name is accepted",
                at("other.test", chainOnly),
                ok(named("other.test")),
            ),
            row(
                5280,
                "6",
                "skipped: a trusted chain for another name is accepted",
                at("other.test", CertificateCheck.Skipped),
                ok(named("other.test")),
            ),
            row(
                5280,
                "6",
                "name checked: an untrusted chain is refused",
                HandshakeInput("names.test", required, peer = Peerhood(TlsNamesFixtures.STRANGER, trusts = TlsNamesFixtures.NAMES)),
                HandshakeVerdict.CertificateRefused(named("names.test"), ChainFault.UntrustedIssuer),
            ),
            row(
                5280,
                "6",
                "chain only: an untrusted chain is refused",
                HandshakeInput("names.test", chainOnly, peer = Peerhood(TlsNamesFixtures.STRANGER, trusts = TlsNamesFixtures.NAMES)),
                HandshakeVerdict.CertificateRefused(named("names.test"), ChainFault.UntrustedIssuer),
            ),
            row(
                5280,
                "6",
                "skipped: an untrusted chain is accepted",
                HandshakeInput(
                    "names.test",
                    CertificateCheck.Skipped,
                    peer = Peerhood(TlsNamesFixtures.STRANGER, trusts = TlsNamesFixtures.NAMES),
                ),
                ok(named("names.test")),
            ),
            row(
                5280,
                "6.1.3",
                "chain only: an expired certificate is refused",
                HandshakeInput("names.test", chainOnly, peer = Peerhood(TlsNamesFixtures.EXPIRED, trusts = TlsNamesFixtures.CA)),
                HandshakeVerdict.CertificateRefused(named("names.test"), ChainFault.Expired),
            ),
            row(
                5280,
                "6.1.3",
                "skipped: an expired certificate is accepted",
                HandshakeInput(
                    "names.test",
                    CertificateCheck.Skipped,
                    peer = Peerhood(TlsNamesFixtures.EXPIRED, trusts = TlsNamesFixtures.CA),
                ),
                ok(named("names.test")),
            ),
            // RFC 7301: the offer, and the server's answer to it.
            row(
                7301,
                "3.1",
                "the server's first supported protocol of the offer is agreed",
                HandshakeInput("names.test", required, offer = listOf("h2", "http/1.1"), peer = Peerhood(alpn = listOf("http/1.1"))),
                ok(named("names.test"), "http/1.1"),
            ),
            row(
                7301,
                "3.1",
                "a protocol both support is agreed",
                HandshakeInput("names.test", required, offer = listOf("h2", "http/1.1"), peer = Peerhood(alpn = listOf("h2", "http/1.1"))),
                ok(named("names.test"), "h2"),
            ),
            row(
                7301,
                "3.1",
                "a server without ALPN leaves the offer not negotiated",
                HandshakeInput("names.test", required, offer = listOf("h2")),
                ok(named("names.test"), "NotNegotiated"),
            ),
            row(
                7301,
                "3.1",
                "no offer is not offered, whatever the server supports",
                HandshakeInput("names.test", required, peer = Peerhood(alpn = listOf("h2"))),
                ok(named("names.test"), "NotOffered"),
            ),
            row(
                7301,
                "3.2",
                "a server that supports none of the offer answers no_application_protocol",
                HandshakeInput("names.test", required, offer = listOf("h2", "http/1.1"), peer = Peerhood(alpn = listOf("spdy/3"))),
                HandshakeVerdict.NoCommonProtocol(named("names.test"), listOf("h2", "http/1.1")),
            ),
            row(
                7301,
                "3.2",
                "the same refusal on TLS 1.2",
                HandshakeInput(
                    "names.test",
                    required,
                    offer = listOf("h2"),
                    peer = Peerhood(alpn = listOf("spdy/3")),
                    protocol = "TLSv1.2",
                ),
                HandshakeVerdict.NoCommonProtocol(named("names.test"), listOf("h2")),
            ),
            row(
                7301,
                "3.1",
                "a protocol agreed on TLS 1.2",
                HandshakeInput("names.test", required, offer = listOf("h2"), peer = Peerhood(alpn = listOf("h2")), protocol = "TLSv1.2"),
                ok(named("names.test"), "h2"),
            ),
        )

    override val cases: List<Case<HandshakeVerdict>> = rows.map { Case(it.id, Script(emptyList()), it.verdict) }

    override fun observe(
        case: Case<HandshakeVerdict>,
        steps: List<Step>,
    ): HandshakeVerdict = HandshakeRig.run(rows.first { it.id == case.id }.input)
}
