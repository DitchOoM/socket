package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.webtransport.run
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.trace.TraceEvent
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The public-endpoint tests' verdicts, on attempts whose behaviour is known, without the network. */
class PublicEndpointAttemptTests {
    @Test
    fun aFinishedExchangeIsDoneWithItsValue() =
        recordedTest {
            val outcome =
                PublicEndpointAttempt.run("e", 5.seconds, dispatcher = onTestTime()) {
                    enter("request")
                    200
                }
            assertIs<PublicEndpointAttempt.Outcome.Done<Int>>(outcome)
            assertEquals(200, outcome.value)
        }

    @Test
    fun aFailedPhaseIsUnreachableAndNamesThePhase() =
        recordedTest {
            val outcome =
                PublicEndpointAttempt.run("e", 5.seconds, dispatcher = onTestTime()) {
                    enter("handshake")
                    throw IllegalStateException("no route")
                }
            assertIs<PublicEndpointAttempt.Outcome.Unreachable>(outcome)
            assertTrue("phase 'handshake'" in outcome.report && "no route" in outcome.report, outcome.report)
        }

    @Test
    fun aStallThatHonoursCancellationIsUnreachableAndNamesThePhase() =
        recordedTest {
            val outcome =
                PublicEndpointAttempt.run("e", 100.milliseconds, cancelGrace = 5.seconds, dispatcher = onTestTime()) {
                    enter("response body")
                    awaitCancellation()
                }
            assertIs<PublicEndpointAttempt.Outcome.Unreachable>(outcome)
            assertTrue("stalled in phase 'response body'" in outcome.report, outcome.report)
        }

    @Test
    fun anAttemptWhosePoolIsBusyStillNamesThePhaseItStalledIn() =
        recordedTest {
            val outcome =
                PublicEndpointAttempt.run("e", 100.milliseconds, cancelGrace = 5.seconds, dispatcher = LateDispatcher(testScheduler)) {
                    enter("response body")
                    awaitCancellation()
                }
            assertIs<PublicEndpointAttempt.Outcome.Unreachable>(outcome)
            assertTrue("stalled in phase 'response body'" in outcome.report, outcome.report)
        }

    /** A pool that runs every task 300 ms (of the test's virtual time) after it is dispatched, as a loaded runner's pool does. */
    private class LateDispatcher(
        private val scheduler: TestCoroutineScheduler,
    ) : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            CoroutineScope(StandardTestDispatcher(scheduler)).launch {
                delay(300.milliseconds)
                block.run()
            }
        }
    }

    /** The test's own virtual clock as the attempt's pool: its budget and the attempt's waits then pass in no real time. */
    private fun TestScope.onTestTime(): CoroutineDispatcher = StandardTestDispatcher(testScheduler)

    @Test
    fun aStallThatIgnoresCancellationIsCalledOut() =
        recordedTest {
            val outcome =
                PublicEndpointAttempt.run("e", 100.milliseconds, cancelGrace = 200.milliseconds, dispatcher = onTestTime()) {
                    enter("dns")
                    // A wait cancellation cannot reach, like a lookup blocked in the system resolver.
                    withContext(NonCancellable) { delay(2.seconds) }
                }
            assertIs<PublicEndpointAttempt.Outcome.IgnoredCancellation>(outcome)
            assertTrue("stalled in phase 'dns'" in outcome.report, outcome.report)
        }

    /**
     * The one `handshake` phase is split by what the library reports: nothing recorded, datagrams that
     * went unanswered, datagrams that were answered, QUIC established, the chain accepted. Each is what a
     * stalled attempt's report must name, so the next stall says which wait it was.
     */
    @Test
    fun aStalledHandshakeNamesTheWaitItWasIn() =
        recordedTest {
            suspend fun stalledAfter(events: List<TraceEvent>): String {
                val outcome =
                    PublicEndpointAttempt.run("e", 200.milliseconds, cancelGrace = 5.seconds, dispatcher = onTestTime()) {
                        enter("handshake")
                        val sink =
                            assertIs<Tracing.Captured>(
                                observing(QuicClientOptions.Default).trace,
                            ).capture.captureFor().sink
                        events.forEach { sink.emit(it) }
                        awaitCancellation()
                    }
                return assertIs<PublicEndpointAttempt.Outcome.Unreachable>(outcome).report
            }
            val out = TraceEvent.DgramOut(1.milliseconds, 1200.bytes, null, "")
            val inbound = TraceEvent.DgramIn(2.milliseconds, 1200.bytes, null, "")
            val established = TraceEvent.State(3.milliseconds, "com.ditchoom.quic.quiche.core.edge.ConnectionPhase.Established", null)

            assertTrue("no datagram recorded" in stalledAfter(emptyList()))
            assertTrue("2 datagram(s) sent and none received" in stalledAfter(listOf(out, out)))
            assertTrue("1 datagram(s) sent and 1 received" in stalledAfter(listOf(out, inbound)))
            assertTrue("platform trust evaluation" in stalledAfter(listOf(out, inbound, established)))
        }

    @Test
    fun aConsultedVerifierMeansTheChainWasAccepted() =
        recordedTest {
            val outcome =
                PublicEndpointAttempt.run("e", 200.milliseconds, cancelGrace = 5.seconds, dispatcher = onTestTime()) {
                    enter("handshake")
                    val verifier: ServerCertVerifier =
                        assertIs<CertificateCheck.Required>(observing(QuicClientOptions.Default).certificateCheck).verifiers.single()
                    verifier.verify(PeerCertificateChain("e", emptyList(), kotlin.time.Instant.fromEpochSeconds(0)))
                    awaitCancellation()
                }
            val report = assertIs<PublicEndpointAttempt.Outcome.Unreachable>(outcome).report
            assertTrue("HTTP/3 bootstrap" in report, report)
        }
}
