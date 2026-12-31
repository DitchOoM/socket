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
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.isBuilt
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.trusttable.CertificateCheckTable
import com.ditchoom.trusttable.TABLE_HOST
import com.ditchoom.trusttable.TableAnswer
import com.ditchoom.trusttable.TableIdentity
import com.ditchoom.trusttable.TableServer
import com.ditchoom.trusttable.TrustTableEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** QUIC in the table of server checks that every engine answers alike. */
class QuicCertificateTableTests {
    /** What the engine cannot make yet; empty before a release. */
    private val notBuiltYet: Set<String> =
        CertificateCheckTable
            .rows()
            .filterNot { isBuilt(it.check) }
            .map { it.name }
            .toSet()

    @Test
    fun eachCheckAnswersAsTheTableSays() =
        recordedBlocking { withTimeout(5.minutes) { CertificateCheckTable.run(QuicTableEngine(), notBuiltYet) } }

    @Test
    fun noSessionCrossesTwoChecks() =
        recordedBlocking {
            val engine = QuicTableEngine()
            withTimeout(5.minutes) { CertificateCheckTable.runEveryPair(engine, notBuiltYet) }
            // The control: the sessions were there to be offered, and one that the same check won is.
            engine.serving(TableServer.Good.identity) { port ->
                val own = CertificateCheckTable.rows().single { it.name == "own roots only" }.check
                repeat(2) { engine.dial(port, own) }
            }
            assertTrue(engine.resumed > 0, "no connection resumed a session")
        }
}

private class QuicTableEngine : TrustTableEngine {
    private val sessions = TellingWhenKept(QuicSessionMemory(TransportConfig.Default.clocks))

    /** How many connections resumed a session. */
    var resumed = 0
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
        val connect =
            connectQuicOnCore(to, options, TransportConfig.Default.leaked(), 10.seconds) {
                if (it.handshake.resumption is QuicResumptionOutcome.Resumed) resumed++
                // The server's ticket follows its handshake: the next dial of this server finds it.
                withTimeoutOrNull(5.seconds) { sessions.next.await() }
            }
        return when (connect) {
            is QuicConnect.Connected -> TableAnswer.Opens
            is QuicConnect.Refused ->
                if (connect.refusal ==
                    QuicRefusal.Option.Trust.NotBuiltYet
                ) {
                    TableAnswer.NotBuiltYet
                } else {
                    fail("refused: ${connect.refusal}")
                }
            is QuicConnect.Failed ->
                when (val end = connect.end) {
                    is QuicConnectionEnd.Refused.Certificate.Theirs -> TableAnswer.of(end.refusal)
                    // BoringSSL refused the chain in the handshake and says only the alert it sent, which connectQuic answers as TrustFailure.Alerted.
                    is QuicConnectionEnd.Closed.ByUs.App ->
                        if (end.error in chainAlerts) TableAnswer.Chain else fail("$connect")
                    else -> fail("$connect")
                }
            else -> fail("$connect")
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

        /** `bad_certificate`, `certificate_expired`, `certificate_unknown` and `unknown_ca` (RFC 8446 section 6.2). */
        val chainAlerts: Set<QuicError> = setOf(42, 45, 46, 48).map { QuicError.CryptoError(it) }.toSet()
    }
}
