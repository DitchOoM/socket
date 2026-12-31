package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A server accepts 0-RTT only under the limits its ticket was issued with: one whose stream limits dropped since rejects
 * it, and the client then opens only what the server it reached grants; one whose limits are the same accepts it
 * (RFC 9000 section 7.4.1: a server that accepts 0-RTT must not reduce the limits the client remembers; RFC 9001
 * section 4.6.2: rejecting 0-RTT resets what the client assumed).
 */
class ZeroRttLimitsVirtualTests {
    private fun options(uni: Long) =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withSessionStore(QuicSessionStore.NotKept)
            .withIncomingStreams(IncomingStreams.Accept(unidirectional = QuicStreamLimit(uni.toUInt())))

    private val tls = platformTlsConfig().withSessionTicketKeys(QuicSessionTicketKeys.Shared(keyMaterial()))

    @Test
    fun aServerWhoseStreamLimitsDroppedSinceItsTicketRejectsZeroRtt() {
        val outcome = resumedWithEarlyStreams(issuedUnder = 100, reachedUnder = 1)
        assertIs<QuicEarlyDataOutcome.NotAccepted>(assertIs<QuicResumptionOutcome.Resumed>(outcome).earlyData)
    }

    @Test
    fun aServerWhoseStreamLimitsAreTheSameAcceptsZeroRtt() {
        val outcome = resumedWithEarlyStreams(issuedUnder = 100, reachedUnder = 100)
        assertEquals(QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted), outcome)
    }

    /**
     * A client offering 0-RTT with a ticket from a server that granted 100 unidirectional streams reaches one that cannot
     * open the ticket (other ticket keys), so it takes a full handshake, rejects 0-RTT, and grants one stream. The ticket's
     * remembered limit does not outlive the handshake: the client waits at the reached server's limit of one stream
     * (RFC 9000 section 7.4.1).
     */
    @Test
    fun aClientThatOfferedZeroRttWaitsAtTheLimitOfTheServerThatRejectedIt() {
        var issued: QuicSessionTicket? = null
        VirtualPair.with(options(100), tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
            issued = assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
        }
        val otherKeys = platformTlsConfig().withSessionTicketKeys(QuicSessionTicketKeys.Shared(keyMaterial(seed = 11)))
        VirtualPair.with(options(1), tls = otherKeys, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val resumption = QuicResumption.ResumeWithEarlyData(checkNotNull(issued)) {}
            val client = pair.reconnect(options(1).withResumption(resumption))
            launch { runCatching { client.connection.runEarlyData(resumption, client.offer) { client.connection.established() } } }
            pair.runUntil(within = 5.seconds) { client.connection.state.value is ConnectionPhase.Established }
            pair.runFor(pair.oneWay * 4)
            var first = false
            launch {
                client.connection.halves.openSendOnly()
                first = true
            }
            pair.runUntil { first }
            var second = false
            launch {
                runCatching { client.connection.halves.openSendOnly() }
                second = true
            }
            pair.runFor(1.seconds)
            assertEquals(false, second, "the second open waits at the reached server's limit of one; ${client.connection.resumption}")
        }
    }

    /** A ticket from a server allowing [issuedUnder] unidirectional streams, resumed with an early one against [reachedUnder]. */
    private fun resumedWithEarlyStreams(
        issuedUnder: Long,
        reachedUnder: Long,
    ): QuicResumptionOutcome {
        var issued: QuicSessionTicket? = null
        VirtualPair.with(options(issuedUnder), tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
            issued = assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
        }
        lateinit var outcome: QuicResumptionOutcome
        VirtualPair.with(options(reachedUnder), tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val resumption =
                QuicResumption.ResumeWithEarlyData(checkNotNull(issued)) {
                    openUni().orFail().sendAndFinish(bytes(), 1.hours)
                }
            val client = pair.reconnect(options(reachedUnder).withResumption(resumption))
            launch { runCatching { client.connection.runEarlyData(resumption, client.offer) { client.connection.established() } } }
            pair.runUntil(within = 5.seconds) { client.connection.state.value is ConnectionPhase.Established }
            outcome = client.connection.resumption
        }
        return outcome
    }

    private fun bytes() =
        BufferFactory.deterministic().allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private fun keyMaterial(seed: Int = 7): ReadBuffer {
        val key = BufferFactory.managed().allocate(QuicSessionTicketKeys.Shared.KEY_BYTES.bytes)
        repeat(QuicSessionTicketKeys.Shared.KEY_BYTES) { key.writeByte((it * seed + 3).toByte()) }
        key.resetForRead()
        return key
    }

    private companion object {
        const val PAYLOAD = 600
    }
}
