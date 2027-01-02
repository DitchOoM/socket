package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.trusttable.CertificateCheckTable
import com.ditchoom.trusttable.TABLE_HOST
import com.ditchoom.trusttable.TableAnswer
import com.ditchoom.trusttable.TableCertificates
import com.ditchoom.trusttable.TableIdentity
import com.ditchoom.trusttable.TableServer
import com.ditchoom.trusttable.TrustTableEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** QUIC in the table of server checks that every engine answers alike. */
class QuicCertificateTableTests {
    @Test
    fun eachCheckAnswersAsTheTableSays() = recordedBlocking { withTimeout(5.minutes) { CertificateCheckTable.run(QuicTableEngine()) } }

    @Test
    fun noSessionCrossesTwoChecks() =
        recordedBlocking {
            val engine = QuicTableEngine()
            withTimeout(5.minutes) { CertificateCheckTable.runEveryPair(engine) }
            // The control: the sessions were there to be offered, and one that the same check won is.
            engine.serving(TableServer.Good.identity) { port ->
                val own = CertificateCheckTable.rows().single { it.name == "own roots only" }.check
                repeat(2) { engine.dial(port, own) }
            }
            assertTrue(engine.resumed > 0, "no connection resumed a session")
        }

    /** What a refusal says, whoever judged the chain: BoringSSL in the handshake, here with roots of the app's own. */
    @Test
    fun aRefusalInTheHandshakeSaysWhichRuleWhichRootsAndWhichCertificates() =
        recordedBlocking {
            val own = CertificateCheckTable.rows().single { it.name == "own roots only" }.check as CertificateCheck.Required
            val says =
                mapOf(
                    TableServer.WrongName to ChainFault.NameMismatch,
                    TableServer.Expired to ChainFault.Expired,
                    TableServer.UnknownAuthority to ChainFault.UntrustedIssuer,
                    TableServer.SelfSigned to ChainFault.UntrustedIssuer,
                )
            for ((server, fault) in says) {
                val rejection =
                    assertIs<PeerCertificateRejection.ChainNotVerified>(assertIs<TrustFailure.Chain>(refusalOf(server, own)).rejection)
                assertEquals(fault, rejection.verdict.fault, "$server")
                assertTrue(assertIs<PlatformVerifyError.X509>(rejection.verdict.platformError).text.isNotEmpty())
                assertEquals(TABLE_HOST, rejection.serverName)
                assertEquals(TrustStoreUsed.SuppliedAnchors, rejection.trustStore)
                val sent = assertIs<PresentedChain.Certificates>(rejection.chain).certificates
                assertTrue(sent.isNotEmpty() && sent.all { it.subject.startsWith("/") && it.issuer.startsWith("/") }, "$sent")
            }
            val pinned = TableServer.Good.identity.keyPin()
            val path = listOf(TableServer.AnotherKey.identity.keyPin(), TableCertificates.authorityPin())
            assertEquals(
                TrustFailure.Key(path, setOf(pinned)),
                refusalOf(TableServer.PinnedAddedToTheList, own.withPins(KeyPins.of(pinned))),
            )
        }

    private suspend fun refusalOf(
        server: TableServer,
        check: CertificateCheck,
    ): TrustFailure {
        val engine = QuicTableEngine()
        engine.serving(server.identity) { port -> assertNotEquals(TableAnswer.Opens, engine.dial(port, check)) }
        return checkNotNull(engine.refusal)
    }
}

private class QuicTableEngine : TrustTableEngine {
    private val sessions = TellingWhenKept(QuicSessionMemory(TransportConfig.Default.clocks))

    /** How many connections resumed a session. */
    var resumed = 0
        private set

    /** Why the last refused server was refused. */
    var refusal: TrustFailure? = null
        private set

    override suspend fun serving(
        identity: TableIdentity,
        block: suspend (port: Int) -> Unit,
    ) = coroutineScope {
        val tls = QuicTlsConfig.of(TlsIdentity.Pem(identity.chainPem.toReadBuffer(), identity.keyPem.toReadBuffer()))
        val listener =
            assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(
                serveQuicOnCore(BindTo.at(LOOPBACK, LocalPort.Ephemeral), tls, coreTestOptions.forServer(), memory = leakedMemory()),
            ).value
        val serving = launch { listener.serve { awaitEnd() } }
        try {
            block(listener.port.number)
        } finally {
            serving.cancel()
            listener.closeAll()
        }
    }

    override suspend fun dial(
        port: Int,
        check: CertificateCheck,
    ): TableAnswer {
        val to: Dial = candidatesDial(listOf(SocketAddress(LOOPBACK, Port(port))), TABLE_HOST)
        val options: QuicClientOptions = coreTestOptions.withCertificateCheck(check).withSessionStore(QuicSessionStore.Supplied(sessions))
        sessions.next = CompletableDeferred()
        // What the connect tells while it waits: a check still running after five seconds says so (StillWaiting), which a handshake that ends
        // as timed out, with the peer heard from, does not say of itself.
        val told = Channel<Observed>(Channel.UNLIMITED)
        val config = TransportConfig.Default.leaked().observe(AllLayers.Warning, Observer { told.trySend(it) })
        val connect =
            connectQuicOnCore(to, options, config, 10.seconds) {
                if (it.handshake.resumption is QuicResumptionOutcome.Resumed) resumed++
                // The server's ticket follows its handshake: the next dial of this server finds it.
                withTimeoutOrNull(5.seconds) { sessions.next.await() }
            }
        return when (connect) {
            is QuicConnect.Connected -> TableAnswer.Opens
            is QuicConnect.Failed ->
                when (val end = connect.end) {
                    is QuicConnectionEnd.Refused.Certificate.Theirs -> TableAnswer.of(end.refusal.also { refusal = it })
                    else -> fail("$connect; told while it ran: ${told.soFar()}")
                }
            else -> fail("$connect; told while it ran: ${told.soFar()}")
        }
    }

    private class TellingWhenKept(
        private val memory: QuicSessionMemory,
    ) : QuicSessionCache by memory {
        var next = CompletableDeferred<Unit>()

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            memory.keep(server, ticket)
            next.complete(Unit).let { }
        }
    }

    private companion object {
        val LOOPBACK = IpAddress("127.0.0.1")
    }
}

/** What was told until now, from whichever thread it came. */
private fun Channel<Observed>.soFar(): List<Observed> = generateSequence { tryReceive().getOrNull() }.toList()
