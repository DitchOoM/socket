package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.writeFully
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.quiche.ByteStreamOrigin
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.quiche.replay.conditions.REPLAY_DEADLINE
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicEarlyDataRejection
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Session resumption and 0-RTT on a core client and a core server over a 60 ms round trip, on virtual time: a resumed
 * request written as 0-RTT is answered one round trip sooner than the same request on a fresh connection, a server that
 * does not mark the early stream replay-safe answers only after the handshake completes, and 0-RTT a server declines
 * arrives once, as 1-RTT.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoreResumptionVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            // Each test offers the tickets it means to: a fresh connection here is one that offers none.
            .withSessionStore(QuicSessionStore.NotKept)

    @Test
    fun aRequestWrittenAsZeroRttIsAnsweredOneRoundTripSoonerThanOnAFreshConnection() =
        VirtualPair.with(options, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val serving = serve(pair, ReplaySafety.MarkedSafe)
            val ticket = ticketOf(pair)

            val fresh = timedRequest(pair, Request.Fresh(options))
            val resumed = timedRequest(pair, early(ticket))

            assertEquals(QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered), fresh.outcome)
            assertEquals(QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted), resumed.outcome)
            assertEquals("ack:$REQUEST", fresh.reply)
            assertEquals("ack:$REQUEST", resumed.reply)
            assertTrue(fresh.nanos >= 2 * RTT_NANOS, "a fresh request takes the handshake's round trip and its own: ${fresh.ms()}")
            assertTrue(resumed.nanos < RTT_NANOS + SLACK_NANOS, "a 0-RTT request is answered in one round trip: ${resumed.ms()}")
            assertTrue(
                fresh.nanos - resumed.nanos >= RTT_NANOS - SLACK_NANOS,
                "resumption saved a round trip: fresh ${fresh.ms()}, resumed ${resumed.ms()}",
            )
            assertEquals(listOf(REQUEST, REQUEST), serving.read, "each request reached the server once")
            serving.job.cancel()
        }

    @Test
    fun anEarlyStreamNotMarkedReplaySafeIsReadOnlyOnceTheHandshakeCompletes() =
        VirtualPair.with(options, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val serving = serve(pair, ReplaySafety.Default)
            val ticket = ticketOf(pair)
            val resumed = timedRequest(pair, early(ticket))

            assertEquals(QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted), resumed.outcome)
            assertEquals(listOf(Origin.Early), serving.origins, "the request arrived as 0-RTT")
            assertTrue(
                resumed.nanos >= 2 * RTT_NANOS,
                "the server read the replayable request only after the client's Finished arrived: ${resumed.ms()}",
            )
            assertEquals("ack:$REQUEST", resumed.reply)
            assertEquals(listOf(REQUEST), serving.read)
            serving.job.cancel()
        }

    @Test
    fun zeroRttTheServerDeclinesArrivesExactlyOnceAsOneRtt() {
        val keys = QuicSessionTicketKeys.Shared(keyMaterial())
        val tls = coreTlsConfig().withSessionTicketKeys(keys)
        var issued: QuicSessionTicket? = null
        VirtualPair.with(options, tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            issued =
                ticketOf(pair)
        }
        val ticket = assertNotNull(issued)
        // The same key, so the ticket still resumes; early data off, so its 0-RTT is declined.
        VirtualPair.with(options, tls = tls) { pair ->
            val serving = serve(pair, ReplaySafety.MarkedSafe)
            val sentFrom = pair.now()
            val resumed = timedRequest(pair, early(ticket))

            assertEquals(
                QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.DeclinedByPeer)),
                resumed.outcome,
            )
            assertTrue(pair.sentBy(End.Client, sentFrom).any { carriesZeroRtt(it.bytes) }, "the client wrote its request as 0-RTT")
            assertEquals(listOf(REQUEST), serving.read, "the declined request arrived once, after the handshake")
            assertEquals(listOf(Origin.Confirmed), serving.origins)
            assertEquals("ack:$REQUEST", resumed.reply)
            serving.job.cancel()
        }
    }

    @Test
    fun aTicketOfferedToAnotherServerIsAFullHandshakeAndItsEarlyRequestArrivesOnce() {
        var issued: QuicSessionTicket? = null
        VirtualPair.with(options, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair -> issued = ticketOf(pair) }
        val ticket = assertNotNull(issued)
        // A server of its own ticket key cannot open the first server's ticket.
        VirtualPair.with(options, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val serving = serve(pair, ReplaySafety.MarkedSafe)
            val resumed = timedRequest(pair, early(ticket))

            assertEquals(QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.TicketNotResumed), resumed.outcome)
            assertEquals(listOf(REQUEST), serving.read, "the request the client wrote as 0-RTT arrived once, after the handshake")
            assertEquals("ack:$REQUEST", resumed.reply)
            serving.job.cancel()
        }
    }

    // ---- harness ----

    private enum class ReplaySafety { Default, MarkedSafe }

    private enum class Origin { Early, Confirmed }

    /** What the server's handlers saw: each request's bytes and the origin of its stream, in arrival order. */
    private class Serving(
        val job: Job,
        val read: MutableList<String>,
        val origins: MutableList<Origin>,
    )

    /** Every connection the server offers answers each stream's request with `ack:` and the request. */
    private fun CoroutineScope.serve(
        pair: VirtualPair,
        safety: ReplaySafety,
    ): Serving {
        val read = ArrayList<String>()
        val origins = ArrayList<Origin>()
        val job =
            launch {
                while (true) {
                    val connection = pair.server.accept()
                    launch {
                        val stream = connection.acceptStream()
                        origins += if (stream.origin is ByteStreamOrigin.Early) Origin.Early else Origin.Confirmed
                        if (safety == ReplaySafety.MarkedSafe) stream.markReplaySafe()
                        val request = stream.readText()
                        read += request
                        stream.writeFully(text("ack:$request"), REPLAY_DEADLINE)
                        stream.finishWriting()
                    }
                }
            }
        return Serving(job, read, origins)
    }

    private suspend fun ticketOf(pair: VirtualPair): QuicSessionTicket {
        pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
        return assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
    }

    /** What a timed request connects with, and where its stream comes from. */
    private sealed interface Request {
        val options: QuicClientOptions

        /** A connection with no ticket: the request goes once it is established. */
        class Fresh(
            override val options: QuicClientOptions,
        ) : Request

        /** A resumption whose 0-RTT block writes the request and hands its stream to [stream]. */
        class Early(
            override val options: QuicClientOptions,
            val stream: CompletableDeferred<QuicStream>,
        ) : Request
    }

    /** Resumes [ticket] with the request written as 0-RTT. */
    private fun early(ticket: QuicSessionTicket): Request.Early {
        val written = CompletableDeferred<QuicStream>()
        val resumption =
            QuicResumption.ResumeWithEarlyData(ticket) {
                val stream = open().orFail()
                stream.send.sendAndFinish(text(REQUEST), REPLAY_DEADLINE)
                written.complete(stream)
            }
        return Request.Early(options.withResumption(resumption), written)
    }

    private class Timed(
        val nanos: Long,
        val reply: String,
        val outcome: QuicResumptionOutcome,
    ) {
        fun ms(): String = "${nanos / 1_000_000} ms"
    }

    /** A new client sends [REQUEST] as [request] says; how long from its start until it has the whole reply. */
    private suspend fun CoroutineScope.timedRequest(
        pair: VirtualPair,
        request: Request,
    ): Timed {
        val client = pair.reconnect(request.options)
        val started = pair.now()
        val connection = client.connection
        val timed = CompletableDeferred<Timed>()
        launch {
            connection.runEarlyData(request.options.resumption, client.offer) { connection.established() }
            val reply =
                when (request) {
                    is Request.Early ->
                        request.stream
                            .await()
                            .receive
                            .readText(REPLAY_DEADLINE)
                    is Request.Fresh ->
                        connection
                            .openStream()
                            .also {
                                it.writeFully(text(REQUEST), REPLAY_DEADLINE)
                                it.finishWriting()
                            }.readText()
                }
            timed.complete(Timed(pair.now() - started, reply, connection.resumption))
        }
        pair.runUntil(within = 10.seconds) { timed.isCompleted }
        return timed.getCompleted()
    }

    private suspend fun QuicByteStream.readText(): String {
        val out = StringBuilder()
        while (true) {
            when (val chunk = read(REPLAY_DEADLINE) { it.readText(it.remaining()) }) {
                is ScopedReadResult.Data -> out.append(chunk.value)
                ScopedReadResult.End, ScopedReadResult.Reset -> return out.toString()
            }
        }
    }

    private fun text(payload: String): ReadBuffer {
        val out = BufferFactory.Default.allocate(payload.length.bytes)
        out.writeText(payload)
        out.resetForRead()
        return out
    }

    private fun keyMaterial(): ReadBuffer {
        val key = BufferFactory.managed().allocate(QuicSessionTicketKeys.Shared.KEY_BYTES.bytes)
        repeat(QuicSessionTicketKeys.Shared.KEY_BYTES) { key.writeByte((it * 7 + 3).toByte()) }
        key.resetForRead()
        return key
    }

    private companion object {
        const val REQUEST = "early-hello"
        const val RTT_NANOS = 60_000_000L
        const val SLACK_NANOS = 10_000_000L
    }
}
