package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.StreamOpenPolicy
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A client that resumes a session, from the default session store, with a server that now grants fewer streams opens
 * only as many as that server grants: the limits a ticket remembers serve 0-RTT only (RFC 9000 section 7.4.1). The
 * server here sends no early data and the client offers none, so the server's handshake parameters are the limits.
 */
class ResumedStreamLimitsVirtualTests {
    private fun options(uni: Long) =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
            incomingStreams = IncomingStreams.Accept(unidirectional = QuicStreamLimit(uni.toUInt())),
            streamOpenPolicy = StreamOpenPolicy.Bounded(1.hours),
            // The process's own memory, which the default store keeps tickets in: the pair keeps tickets of its own
            // only for the default store itself.
            sessionStore = QuicSessionStore.InMemory(QuicSessionMemory.Process),
        )

    @Test
    fun aClientResumedFromTheDefaultStoreWaitsAtTheLimitTheServerItReachedGrants() =
        VirtualPair.with(options(uni = 100)) { pair ->
            pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
            val firstKey = QuicSessionKey.of(Host("localhost"), Port(pair.server.port), options(uni = 1))
            pair.restartServer(options(uni = 1))
            // The new server took another port: the ticket is moved to its key, as when the system hands a later
            // server the port an earlier one had.
            val ticket = assertIs<QuicSessionTicketState.Issued>(QuicSessionMemory.Process.take(firstKey)).ticket
            QuicSessionMemory.Process.keep(QuicSessionKey.of(Host("localhost"), Port(pair.server.port), options(uni = 1)), ticket)
            val client = pair.reconnect(options(uni = 1)).connection
            pair.runUntil { client.state.value is com.ditchoom.quic.quiche.core.edge.ConnectionPhase.Established }
            pair.runFor(pair.oneWay * 4)

            var first = false
            launch {
                client.halves.openSendOnly()
                first = true
            }
            pair.runUntil { first }
            var second = false
            launch {
                runCatching { client.halves.openSendOnly() }
                second = true
            }
            pair.runFor(1.seconds)
            assertEquals(
                false,
                second,
                "the second open waits at the reached server's limit of one stream; resumption ${client.resumption}",
            )
            var report: StallReport? = null
            launch { report = client.stallReport(5.seconds) }
            pair.runUntil { report != null }
            assertEquals(1, assertIs<InsideAnswer.Answered>(report!!.inside).view.opensWaiting)
        }
}
