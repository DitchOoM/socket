@file:OptIn(com.ditchoom.transport.tls.InsecureTlsApi::class) // a verifier alone decides

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.retry
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicEnded
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.TrustTestMaterial
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import com.ditchoom.outcome.End as LinkEnd

/**
 * A server that refuses the client's certificate says so only after the client's handshake completed, so its alert races the connect that
 * is still being handed over. Whichever is first, the caller is told one thing: the refusal when the server passed the check the client
 * asked for, the server's own refusal when it did not, and never a refusal that somebody else could have written. A real client and server
 * on virtual time, the client's certificate one its server's authorities did not sign.
 */
class RefusedClientCertificateOrderTests {
    @Test
    fun aServerCheckedInsideTlsRefusesAlikeBeforeAndAfterTheConnectReturns() {
        val after = refused(NAMED_ROOTS, AlertComes.AfterTheConnect)
        assertRefusedForGood(after)
        assertEquals(after, refused(NAMED_ROOTS, AlertComes.BeforeTheConnectLooks))
    }

    @Test
    fun aServerCheckedAfterTheHandshakeRefusesAlikeBeforeDuringAndAfterItsCheck() {
        val trusting = checkedBy { ServerCertVerdict.Trusted }
        val after = refused(trusting, AlertComes.AfterTheConnect)
        assertRefusedForGood(after)
        assertEquals(after, refused(trusting, AlertComes.BeforeTheConnectLooks))
        val held = CompletableDeferred<ServerCertVerdict>()
        assertEquals(after, refused(checkedBy { held.await() }, AlertComes.WhileTheCheckRuns(held)))
    }

    /** A client that asked for no check knows nobody: the alert is the peer's close in every order. */
    @Test
    fun withoutACheckTheAlertIsThePeersCloseInEveryOrder() {
        val after = refused(CertificateCheck.Skipped, AlertComes.AfterTheConnect)
        assertIs<QuicConnectionEnd.Closed.ByPeer.Protocol>(after.open)
        assertIs<LinkEnd.PeerClosed>(after.open.asEnd())
        assertEquals(after, refused(CertificateCheck.Skipped, AlertComes.BeforeTheConnectLooks))
    }

    /** The server's word on our certificate counts for nothing when we refuse the server: the connect fails for that. */
    @Test
    fun aServerThatFailsItsCheckIsRefusedWhateverItSaidOfOurCertificate() {
        val held = CompletableDeferred<ServerCertVerdict>()
        clientWithAStrangersCertificate(checkedBy { held.await() }) { pair, options ->
            val connect = connectOf(pair.client, options)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            held.complete(ServerCertVerdict.Rejected("not ours"))
            pair.runUntil { connect.done() }
            assertTrue(connect.outcome.startsWith(REFUSED), connect.outcome)
        }
    }

    /**
     * Whoever saw the client's first datagram has the keys of an Initial packet. One that says `certificate_required`, read with the flight
     * that completes the handshake, ends the connection as any peer's close does, and is not the word of the server that passed the check.
     */
    @Test
    fun aRefusalAnybodyCouldHaveWrittenIsNotTheServersWord() {
        for (check in listOf(NAMED_ROOTS, checkedBy { ServerCertVerdict.Trusted })) {
            val options = options(check)
            VirtualPair.with(options, tls = tls(ClientAuth.None), start = PairStart.Started) { pair ->
                pair.hold(End.Server)
                pair.runUntil { pair.heldFrom(End.Server) > 0 }
                // The first flight is lost, so the number of the forged packet is one the client did not read yet.
                pair.takeHeldDatagrams(End.Server)
                pair.hold(End.Server)
                pair.runFor(3.seconds)
                val flight = pair.takeHeldDatagrams(End.Server)
                val last = flight.last()
                val forged = forgedRefusal(pair.sentBy(End.Client).first().bytes)
                pair.deliverNow(flight + FakeDatagramLink.Wired(last.arrives, last.order, last.to, forged, last.port, last.source))
                val client = pair.client.connection
                pair.runUntil { client.end() is EdgeEnd.Ended }
                assertIs<HandshakeFate.Completed>(assertIs<EdgeEnd.Ended>(client.end()).handshake, "the flight completed the handshake")
                val connect = connectOf(pair.client, options)
                pair.runUntil { connect.done() }
                assertEquals(RETURNED, connect.outcome)
                val end = assertFailsWith<QuicCloseException> { client.openStream() }.end
                assertIs<QuicConnectionEnd.Closed.ByPeer.Protocol>(end)
                assertIs<LinkEnd.PeerClosed>(end.asEnd())
            }
        }
    }

    /** When the client reads its server's alert. */
    private sealed interface AlertComes {
        data object AfterTheConnect : AlertComes

        /** The connection ended before the caller's coroutine ran at all. */
        data object BeforeTheConnectLooks : AlertComes

        /** The connection ended while the check of the server waits for [verdict], which then trusts it. */
        class WhileTheCheckRuns(
            val verdict: CompletableDeferred<ServerCertVerdict>,
        ) : AlertComes
    }

    /** What a caller is told of the end by each way to ask for it. */
    private data class Told(
        val connect: String,
        val open: QuicConnectionEnd,
        val accept: QuicConnectionEnd,
        val state: QuicConnectionEnd,
        /** In words: a [LinkEnd] is equal only to itself. */
        val observer: String,
    )

    private fun assertRefusedForGood(told: Told) {
        assertEquals(RETURNED, told.connect)
        assertEquals(TlsAlert.UnknownCa, assertIs<QuicConnectionEnd.Refused.Certificate.Ours>(told.open).alert)
        assertEquals<Retry>(Retry.NotAsIs, assertIs<LinkEnd.Lost>(told.open.asEnd()).kind.retry)
        assertEquals(told.open, told.accept)
        assertEquals(told.open, told.state)
        assertEquals(told.open.asEnd().toString(), told.observer)
    }

    private fun refused(
        check: CertificateCheck,
        comes: AlertComes,
    ): Told {
        var told: Told? = null
        clientWithAStrangersCertificate(check) { pair, options ->
            val client = pair.client.connection
            val ended = { client.end() is EdgeEnd.Ended }
            val connect =
                when (comes) {
                    is AlertComes.AfterTheConnect -> {
                        // The server's words wait on the link until the connect returned.
                        pair.runUntil { client.state.value is ConnectionPhase.Established }
                        pair.hold(End.Server)
                        val connect = connectOf(pair.client, options)
                        pair.runUntil { connect.done() }
                        assertTrue(!ended(), "the connect returned an open connection")
                        pair.release(End.Server)
                        pair.runUntil(done = ended)
                        connect
                    }
                    is AlertComes.BeforeTheConnectLooks -> {
                        pair.runUntil(done = ended)
                        connectOf(pair.client, options)
                    }
                    is AlertComes.WhileTheCheckRuns -> {
                        val connect = connectOf(pair.client, options)
                        pair.runUntil(done = ended)
                        assertTrue(!connect.done(), "the server is still being checked")
                        comes.verdict.complete(ServerCertVerdict.Trusted)
                        connect
                    }
                }
            pair.runUntil { connect.done() }
            told =
                Told(
                    connect.outcome,
                    assertFailsWith<QuicCloseException> { client.openStream() }.end,
                    assertFailsWith<QuicCloseException> { client.acceptStream() }.end,
                    assertIs<ConnectionPhase.Closed>(client.state.value).end,
                    toldToAnObserver(client),
                )
        }
        return checkNotNull(told)
    }

    /** What the observer of a connection that ended before it was handed over is told of its end. */
    private fun toldToAnObserver(client: CoreConnection): String {
        val ends = ArrayList<LinkEnd>()
        val watch = Watch.of(Observer { if (it is QuicEnded) ends += it.end }, DrainStart { it.drain() })
        client.edge.watch.observe(assertIs<Watch.On>(watch), Where.Link("quic"), BufferFactory.managed(), TestTimeSource())
        return ends.single().toString()
    }

    private fun clientWithAStrangersCertificate(
        check: CertificateCheck,
        body: suspend CoroutineScope.(VirtualPair, QuicClientOptions) -> Unit,
    ) {
        val options = options(check)
        val asking = ClientAuth.Optional(TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") })
        VirtualPair.with(
            options,
            tls = tls(asking),
            start = PairStart.Started,
            clientApi = { PresentsAStrangersCertificate(it) },
        ) { pair -> body(pair, options) }
    }

    private fun options(check: CertificateCheck) =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(check)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withSessionStore(QuicSessionStore.NotKept)

    private fun tls(auth: ClientAuth) =
        QuicTlsConfig
            .of(TlsIdentity.Pem(TrustTestMaterial.NAMED_CERT.toReadBuffer(), TrustTestMaterial.NAMED_KEY.toReadBuffer()))
            .withClientAuth(auth)

    /** A client's quiche whose config holds a certificate and its key: the options have no word for one. */
    private class PresentsAStrangersCertificate(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        override fun configNew(version: Int): QuicheConfig =
            inner.configNew(version).also { config ->
                val stranger =
                    TlsIdentity.Pem(TrustTestMaterial.OTHER_CERT.toReadBuffer(), TrustTestMaterial.OTHER_KEY.toReadBuffer())
                useIdentity(inner, config, stranger, BufferFactory.deterministic()).orRefuse()
            }
    }

    private fun checkedBy(verdict: suspend () -> ServerCertVerdict): CertificateCheck =
        CertificateCheck.VerifiersOnly.of(
            object : ServerCertVerifier {
                override suspend fun verify(chain: PeerCertificateChain): ServerCertVerdict = verdict()
            },
        )

    /** An Initial that closes with `certificate_required`, made from nothing but the client's first datagram, [first]. */
    private fun forgedRefusal(first: ByteArray): ByteArray {
        val seen = nativeBytes(first.size)
        for (at in first.indices) seen.putByte(at, first[at])
        val out = nativeBytes(first.size)
        val dcidLength = first[DCID_LENGTH_AT].toInt()
        val scidLengthAt = DCID_LENGTH_AT + 1 + dcidLength
        val written =
            platformQuicheApi().refuse(
                scidAddr = seen.address + scidLengthAt + 1,
                scidLen = first[scidLengthAt].toInt(),
                dcidAddr = seen.address + DCID_LENGTH_AT + 1,
                dcidLen = dcidLength,
                version = 1,
                errorCode = CRYPTO_ERROR + TlsAlert.CertificateRequired.number,
                outAddr = out.address,
                outLen = first.size,
            )
        check(written > 0) { "no Initial was made: $written" }
        return ByteArray(written) { out.byteAt(it).toByte() }
    }

    private companion object {
        const val DCID_LENGTH_AT = 5

        /** The transport error of a TLS alert is this and the alert's number (RFC 9000 section 20.1). */
        const val CRYPTO_ERROR = 0x100L

        /** The server's own certificate as the authority, which TLS itself checks on every platform. */
        val NAMED_ROOTS: CertificateCheck =
            CertificateCheck.Required.Default.withRoots(
                TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") },
            )
    }
}
