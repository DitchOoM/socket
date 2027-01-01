@file:OptIn(com.ditchoom.transport.tls.InsecureTlsApi::class) // a verifier alone decides

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.Offer
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.quiche.replay.conditions.REPLAY_DEADLINE
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.session.SessionTrust
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Nothing a client writes reaches a server before the server passed its check after the handshake, on a real core
 * client and server on virtual time, through the connect's own [ServerCheck.connected]: an early-data block that runs
 * after the handshake runs only after the check, 0-RTT the handshake did not accept (which the core replays as 1-RTT)
 * waits for the check, a resumed connection is checked against its chain like a fresh one, and a chain that could not
 * be copied fails the check, resumed or not.
 */
class CoreServerCheckVirtualTests {
    private fun options(verdict: ServerCertVerdict) =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withSessionStore(QuicSessionStore.NotKept)
            .withCertificateCheck(CertificateCheck.VerifiersOnly.of(ChangingVerifier(RecordingVerifier(verdict))))

    @Test
    fun anEarlyDataBlockThatRunsAfterTheHandshakeNeverRunsForAServerThatFailsItsCheck() =
        VirtualPair.with(options(TRUSTED), serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.accept() // the pair's own first connection, so what the server offers next is the client's under test
            val serving = serve(pair)
            var ran = false
            val refusing = options(REJECTED).withResumption(early(unusableTicket()) { ran = true })
            val client = pair.reconnect(refusing)
            assertIs<Offer.Unusable>(client.offer, "quiche refused the ticket: the block runs after the handshake")
            val connect = connectOf(client, refusing)
            pair.runUntil { connect.done() }
            pair.runFor(pair.oneWay * 6)
            assertTrue(connect.outcome.startsWith(REFUSED), connect.outcome)
            assertTrue(!ran, "the block never ran against a server that failed its check")
            assertEquals(emptyList(), serving.read, "no stream byte reached the server")
            serving.job.cancel()
        }

    @Test
    fun theEarlyDataBlockOfAServerThatClosedAtOnceEndsTheSameWhicheverLandsFirst() {
        val closeFirst = blockAgainstAClosingServer(CloseOrder.BeforeTheBlock)
        val blockFirst = blockAgainstAClosingServer(CloseOrder.AfterTheConnect)
        assertEquals(blockFirst, closeFirst, "the connect and its first operation do not depend on when the close landed")
        assertEquals(RETURNED, closeFirst.first)
        assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Closed.ByPeer.App(QuicAppErrorCode(APP_CODE)), closeFirst.second)
    }

    @Test
    fun zeroRttAFullHandshakeDeclinedWaitsForTheCheckAndNeverReachesAServerThatFailsIt() {
        val ticket = ticketFromAnotherServer()
        VirtualPair.with(options(TRUSTED), serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.accept() // the pair's own first connection, so what the server offers next is the client's under test
            val serving = serve(pair)
            // The check takes long enough for anything the client sent at completion to reach the server first.
            val answer = CompletableDeferred<Unit>()
            val slow = ServerCertVerifier { answer.await().let { REJECTED } }
            val refusing =
                options(
                    REJECTED,
                ).withCertificateCheck(CertificateCheck.VerifiersOnly.of(ChangingVerifier(slow))).withResumption(early(ticket) {})
            val client = pair.reconnect(refusing)
            assertIs<Offer.Offered>(client.offer, "quiche took the ticket: the request goes as 0-RTT")
            val connect = connectOf(client, refusing)
            pair.runUntil { client.connection.state.value is ConnectionPhase.Established }
            pair.runFor(pair.oneWay * 6)
            answer.complete(Unit)
            pair.runUntil { connect.done() }
            pair.runFor(pair.oneWay * 6)
            assertTrue(connect.outcome.startsWith(REFUSED), connect.outcome)
            assertEquals(
                QuicResumptionOutcome.FullHandshake(com.ditchoom.quic.QuicFullHandshakeReason.TicketNotResumed),
                client.connection.resumption,
            )
            assertEquals(emptyList(), serving.read, "the declined 0-RTT was not sent again to a server that failed its check")
            serving.job.cancel()
        }
    }

    @Test
    fun zeroRttAFullHandshakeDeclinedReachesATrustedServerOnceTheCheckPassed() {
        val ticket = ticketFromAnotherServer()
        VirtualPair.with(options(TRUSTED), serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.accept() // the pair's own first connection, so what the server offers next is the client's under test
            val serving = serve(pair)
            val trusting = options(TRUSTED).withResumption(early(ticket) {})
            val client = pair.reconnect(trusting)
            val connect = connectOf(client, trusting)
            pair.runUntil { connect.done() && serving.read.isNotEmpty() }
            assertEquals(RETURNED, connect.outcome)
            assertEquals(listOf(REQUEST), serving.read, "the declined 0-RTT arrived once, after the check passed")
            serving.job.cancel()
        }
    }

    @Test
    fun aResumedConnectionIsCheckedAgainstItsChainAndFailsClosedWhenItCannotBeCopied() =
        VirtualPair.with(options(TRUSTED), serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val ticket = ticketOf(pair)
            val verifier = RecordingVerifier(TRUSTED)
            val resumed =
                options(
                    TRUSTED,
                ).withCertificateCheck(
                    CertificateCheck.VerifiersOnly.of(ChangingVerifier(verifier)),
                ).withResumption(QuicResumption.Resume(ticket))
            val client = pair.reconnect(resumed)
            val connect = connectOf(client, resumed)
            pair.runUntil { connect.done() }
            assertEquals(RETURNED, connect.outcome)
            assertIs<QuicResumptionOutcome.Resumed>(client.connection.resumption)
            assertTrue(verifier.leafBytes > 0, "a resumed session carries its server's chain, and the verifier read it")

            val cut = pair.reconnect(resumed, wrapApi = { ShortChain(it) })
            val failed = connectOf(cut, resumed)
            pair.runUntil { failed.done() }
            assertIs<QuicResumptionOutcome.Resumed>(cut.connection.resumption)
            assertTrue(
                failed.outcome.startsWith(REFUSED),
                "a resumed connection whose chain was not copied fails closed: ${failed.outcome}",
            )
        }

    /** quiche says a certificate is there and then hands over less of it. */
    private class ShortChain(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        override fun connPeerCertChainAt(
            conn: QuicheConn,
            index: Int,
            buf: Long,
            bufLen: Int,
        ): Int {
            val length = inner.connPeerCertChainAt(conn, index, buf, bufLen)
            return if (bufLen > 0 && length > 1) length - 1 else length
        }
    }

    private enum class CloseOrder { BeforeTheBlock, AfterTheConnect }

    /**
     * A client whose ticket quiche refused, so its early-data block runs after the handshake and the check, against a
     * server that closes the moment it is offered the connection: the connect's outcome and its first operation's close.
     */
    private fun blockAgainstAClosingServer(order: CloseOrder): Pair<String, QuicConnectionEnd> {
        var seen: Pair<String, QuicConnectionEnd>? = null
        VirtualPair.with(options(TRUSTED), serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.accept() // the pair's own first connection, so what the server offers next is the client's under test
            val writing = options(TRUSTED).withResumption(early(unusableTicket()) {})
            val client = pair.reconnect(writing)
            var closed = false
            val closing = {
                launch {
                    pair.accept().close(QuicError.ApplicationError(APP_CODE))
                    closed = true
                }
            }
            val connect =
                when (order) {
                    CloseOrder.BeforeTheBlock -> {
                        closing()
                        pair.runUntil { closed && client.connection.end() is EdgeEnd.Ended }
                        connectOf(client, writing).also { pair.runUntil { it.done() } }
                    }
                    CloseOrder.AfterTheConnect -> {
                        val connect = connectOf(client, writing).also { pair.runUntil { it.done() } }
                        closing()
                        pair.runUntil { closed && client.connection.end() is EdgeEnd.Ended }
                        connect
                    }
                }
            seen = connect.outcome to assertFailsWith<QuicCloseException> { client.connection.openStream() }.end
        }
        return checkNotNull(seen)
    }

    /** A ticket issued by a server of other ticket keys: quiche takes it, the server here cannot resume it. */
    private fun ticketFromAnotherServer(): QuicSessionTicket {
        var issued: QuicSessionTicket? = null
        VirtualPair.with(
            options(TRUSTED),
            serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) },
        ) { pair -> issued = ticketOf(pair) }
        return checkNotNull(issued)
    }

    /** The pair's first ticket, kept once the client's check of its server passed, as a connect's is. */
    private suspend fun CoroutineScope.ticketOf(pair: VirtualPair): QuicSessionTicket {
        val connect = connectOf(pair.client, options(TRUSTED))
        pair.runUntil { connect.done() }
        assertEquals(RETURNED, connect.outcome)
        pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
        return assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
    }

    /** Bytes that are not a ticket: quiche refuses them, so there is no 0-RTT. */
    private fun unusableTicket(): QuicSessionTicket =
        QuicSessionTicket.issued(
            text("not a ticket"),
            ApplicationProtocol("test"),
            SessionTrust.of(Host("localhost"), options(TRUSTED).certificateCheck, emptyList()),
        )

    /**
     * An early-data block that writes [REQUEST] on a stream of its own and finishes it, after [also]. A connection that
     * already ended answers the open, or the write, with its end as a value, and the block returns.
     */
    private fun early(
        ticket: QuicSessionTicket,
        also: () -> Unit,
    ) = QuicResumption.ResumeWithEarlyData(ticket) {
        also()
        open().fold(
            { stream ->
                stream.send.seam
                    .write(text(REQUEST), SendEnd.Finish, Deadline.Within(REPLAY_DEADLINE))
                    .let { }
            },
            { },
        )
    }

    /** What every connection the server offers received on its streams. */
    private class Serving(
        val job: Job,
        val read: MutableList<String>,
        val offered: IntArray,
    )

    private fun CoroutineScope.serve(pair: VirtualPair): Serving {
        val read = ArrayList<String>()
        val offered = IntArray(1)
        val job =
            launch {
                while (true) {
                    val connection = pair.server.accept()
                    offered[0]++
                    launch {
                        val stream =
                            try {
                                connection.acceptStream()
                            } catch (ended: QuicCloseException) {
                                return@launch
                            }
                        stream.markReplaySafe()
                        val out = StringBuilder()
                        while (true) {
                            when (val chunk = stream.read(REPLAY_DEADLINE) { it.readText(it.remaining()) }) {
                                is ScopedReadResult.Data -> out.append(chunk.value)
                                ScopedReadResult.End, ScopedReadResult.Reset -> break
                            }
                        }
                        read += out.toString()
                    }
                }
            }
        return Serving(job, read, offered)
    }

    private fun text(payload: String): ReadBuffer {
        val out = BufferFactory.Default.allocate(payload.length.bytes)
        out.writeText(payload)
        out.resetForRead()
        return out
    }

    private companion object {
        const val APP_CODE = 0x2AL
        const val REQUEST = "early-hello"
        val TRUSTED: ServerCertVerdict = ServerCertVerdict.Trusted
        val REJECTED: ServerCertVerdict = ServerCertVerdict.Rejected("not ours")
    }
}
