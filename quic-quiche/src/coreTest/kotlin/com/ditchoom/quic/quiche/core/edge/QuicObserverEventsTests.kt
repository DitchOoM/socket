@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.CloseAsked
import com.ditchoom.quic.CloseHow
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicAccepted
import com.ditchoom.quic.QuicConnected
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEnded
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicPhaseEnded
import com.ditchoom.quic.QuicPhaseStarted
import com.ditchoom.quic.QuicStepHeld
import com.ditchoom.quic.bind
import com.ditchoom.quic.connect
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.AttemptResult
import com.ditchoom.transport.Buffers
import com.ditchoom.transport.BuffersEnded
import com.ditchoom.transport.ConnectPhase
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PhaseKind
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What a QUIC connect, its end and a listener's handler tell the observer of their config, in order. */
class QuicObserverEventsTests {
    private class Seen {
        val events = Channel<Observed>(Channel.UNLIMITED)
        val observer = Observer { events.trySend(it) }

        suspend fun next(): Observed = withTimeout(WAIT) { events.receive() }

        suspend inline fun <reified T : Observed> expect(): T = assertIs<T>(next())

        /** The next [T], passing over what comes before it. */
        suspend inline fun <reified T : Observed> firstOf(): T {
            while (true) {
                val event = next()
                if (event is T) return event
            }
        }
    }

    @Test
    fun aConnectTellsItsAttempt_thenItsHandshakeSummary_thenItsEnd() =
        recordedBlocking {
            val seen = Seen()
            QuicListener
                .bind(Quiche, 0, ALPN, platformTlsConfig(), options, LOOPBACK) {
                    val serving = launch { serve { awaitEnd() } }
                    QuicConnection
                        .connect(
                            Quiche,
                            LOOPBACK,
                            port,
                            ALPN,
                            options,
                            TransportConfig.Default.leaked().observe(AllLayers.Info, seen.observer),
                        ) { }
                        .orReturn { fail("not connected: $it") }
                    val started = seen.firstOf<QuicPhaseStarted>()
                    assertIs<PhaseKind.Attempt>(started.phase, "an address literal has no resolve phase")
                    val attempt = assertIs<ConnectPhase.Attempt>(seen.firstOf<QuicPhaseEnded>().phase)
                    assertSame(AttemptResult.Won, attempt.result)
                    // The handshake is the winning attempt's own: no start of its own, its end as the attempt won.
                    val handshake = assertIs<ConnectPhase.QuicHandshake>(seen.firstOf<QuicPhaseEnded>().phase)
                    val connected = seen.firstOf<QuicConnected>()
                    assertEquals(listOf(attempt, handshake), connected.timing.phases)
                    val ended = seen.firstOf<QuicEnded>()
                    assertIs<End.WeClosed>(ended.end, "the block returned: we closed")
                    assertTrue(
                        ended.totals.bytesIn.inWholeBytes > 0 && ended.totals.bytesOut.inWholeBytes > 0,
                        "the handshake alone moves bytes: ${ended.totals}",
                    )
                    assertEquals(connected.at, ended.at)
                    serving.cancel()
                }.orReturn { fail("not bound: $it") }
        }

    @Test
    fun aClientConnectionTellsWhatItsMemoryCameToRightAfterItsEnd() =
        recordedBlocking {
            val seen = Seen()
            QuicListener
                .bind(Quiche, 0, ALPN, platformTlsConfig(), options, LOOPBACK) {
                    val serving = launch { serve { awaitEnd() } }
                    QuicConnection
                        .connect(
                            Quiche,
                            LOOPBACK,
                            port,
                            ALPN,
                            options,
                            TransportConfig.Default.leaked().observe(AllLayers.Info + Buffers.Info, seen.observer),
                        ) { }
                        .orReturn { fail("not connected: $it") }
                    val ended = seen.firstOf<QuicEnded>()
                    val buffers = seen.firstOf<BuffersEnded>()
                    assertEquals(ended.at, buffers.at)
                    serving.cancel()
                }.orReturn { fail("not bound: $it") }
        }

    @Test
    fun anAcceptedConnectionTellsWhatItsMemoryCameToRightAfterItsEnd() =
        recordedBlocking {
            val seen = Seen()
            val bug = IllegalStateException("handler bug")
            QuicListener
                .bind(
                    Quiche,
                    0,
                    ALPN,
                    platformTlsConfig(),
                    options,
                    LOOPBACK,
                    TransportConfig.Default.leaked().observe(AllLayers.Info + Buffers.Info, seen.observer),
                ) {
                    val serving = launch { serve { throw bug } }
                    QuicConnection
                        .connect(Quiche, LOOPBACK, port, ALPN, options) { withTimeout(WAIT) { awaitEnd() } }
                        .orReturn { fail("not connected: $it") }
                    val accepted = seen.firstOf<QuicAccepted>()
                    val ended = seen.firstOf<QuicEnded>()
                    val buffers = seen.firstOf<BuffersEnded>()
                    assertEquals(accepted.at, ended.at)
                    assertEquals(accepted.at, buffers.at)
                    serving.cancel()
                }.orReturn { fail("not bound: $it") }
        }

    @Test
    fun aCloseTheAppAsksIsToldWithWhoAskedHowAndWhatItWaitsFor() =
        recordedBlocking {
            val seen = Seen()
            QuicListener
                .bind(Quiche, 0, ALPN, platformTlsConfig(), options, LOOPBACK) {
                    val serving = launch { serve { awaitEnd() } }
                    QuicConnection
                        .connect(
                            Quiche,
                            LOOPBACK,
                            port,
                            ALPN,
                            options,
                            TransportConfig.Default.leaked().observe(AllLayers.Info, seen.observer),
                        ) { }
                        .orReturn { fail("not connected: $it") }
                    val asked = seen.firstOf<CloseAsked>()
                    assertEquals(CloseAsker.App, asked.by)
                    assertEquals(CloseHow.Graceful, asked.how)
                    assertEquals(CloseWaits.PeerAcknowledgement, asked.waits)
                    serving.cancel()
                }.orReturn { fail("not bound: $it") }
        }

    @Test
    fun aHandlerThatThrowsEndsItsConnectionWithThrew() =
        recordedBlocking {
            val seen = Seen()
            val bug = IllegalStateException("handler bug")
            QuicListener
                .bind(
                    Quiche,
                    0,
                    ALPN,
                    platformTlsConfig(),
                    options,
                    LOOPBACK,
                    TransportConfig.Default.leaked().observe(AllLayers.Info, seen.observer),
                ) {
                    val serving = launch { serve { throw bug } }
                    QuicConnection
                        .connect(
                            Quiche,
                            LOOPBACK,
                            port,
                            ALPN,
                            options,
                        ) { withTimeout(WAIT) { awaitEnd() } }
                        .orReturn { fail("not connected: $it") }
                    val accepted = seen.firstOf<QuicAccepted>()
                    val ended = seen.firstOf<QuicEnded>()
                    assertSame(bug, assertIs<End.Threw>(ended.end).cause)
                    assertEquals(accepted.at, ended.at)
                    serving.cancel()
                }.orReturn { fail("not bound: $it") }
        }

    @Test
    fun aStreamHandlerStepThatHoldsItsThreadPastTheBound_isToldAsHeld() =
        recordedBlocking {
            val seen = Seen()
            val config =
                TransportConfig.Default
                    .leaked()
                    .observe(
                        AllLayers.Info,
                        seen.observer,
                    ).withSlowStep(SlowStep.Over(20.milliseconds))
            QuicListener
                .bind(Quiche, 0, ALPN, platformTlsConfig(), options, LOOPBACK, config) {
                    val serving =
                        launch {
                            serve {
                                // Spinning on purpose: the stream's step holds its pool thread, as a slow handler would.
                                handleStreams {
                                    val begun = TimeSource.Monotonic.markNow()
                                    while (begun.elapsedNow() < 60.milliseconds) Unit
                                }
                            }
                        }
                    // The client leaves once the held step is told, not when the server's connection idles out.
                    val (accepted, held) =
                        QuicConnection
                            .connect(Quiche, LOOPBACK, port, ALPN, options) {
                                openStream().orFail().send.finishOrFail()
                                seen.firstOf<QuicAccepted>() to seen.firstOf<QuicStepHeld>()
                            }.orReturn { fail("not connected: $it") }
                    assertEquals(20.milliseconds, held.bound)
                    assertTrue(held.held >= 60.milliseconds, "held ${held.held}")
                    assertEquals(accepted.at, assertIs<Where.Stream>(held.at).link)
                    serving.cancel()
                }.orReturn { fail("not bound: $it") }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val ALPN = Alpn("test")
        val WAIT = 10.seconds
        val options = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped).withIdleTimeout(IdleTimeout.After(10.seconds))
    }
}
