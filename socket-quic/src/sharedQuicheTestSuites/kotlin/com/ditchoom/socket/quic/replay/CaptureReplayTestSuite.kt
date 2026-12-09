package com.ditchoom.socket.quic.replay

import com.ditchoom.socket.quic.MigrationSimEnv
import com.ditchoom.socket.quic.replay.fixtures.interopQuicGoHandshakeLossPeerGaveUp
import com.ditchoom.socket.quic.replay.fixtures.interopS2nQuicHandshakeCorruptionStrandedRequest
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Captured connections replayed against a fresh quiche pair ([replayCapture]). Each schedule under
 * `fixtures/` is `CaptureToSchedule`'s output for one capture.
 */
abstract class CaptureReplayTestSuite {
    internal abstract fun simEnv(): MigrationSimEnv

    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    /**
     * A client's request reaches the server with the first Handshake probe the network lets through.
     *
     * The capture: the client's Finished and its request are sent together and the Finished is lost. The
     * server discards the request, which it cannot read before the Finished. The client's next probe of
     * the Finished gets through 3.1 s later, the server completes its handshake, and the request is not
     * sent again until two further timeouts have passed and lost theirs: the connection idles out.
     *
     * RFC 9002 §6.2.4 has a probe carry the data in flight in the other packet number spaces as well,
     * and §6.2.1 restarts the timeout backoff when the Handshake keys are discarded.
     *
     * The captured client sent one probe on its first PTO; ours sends two, so the replay leaves the
     * capture there ([OUR_FIRST_PTO]) and the request now arrives at about 1.05 s, not 4.16 s.
     */
    @Test
    fun aRequestStrandedBehindALostFinishedArrivesWithTheProbeThatGetsThrough() =
        recordedTest {
            wrapTestBody {
                val schedule = interopS2nQuicHandshakeCorruptionStrandedRequest
                val report = replayCapture(simEnv(), schedule, Beyond.HealthyPath(oneWay = 15.milliseconds, runFor = 10.seconds))
                assertTrue(report.followedCaptureUntil(OUR_FIRST_PTO), report.describe())
                assertIs<Moment.At>(report.established, report.describe())
                assertTrue(
                    report.peerReadToTheEndBy(stream = 0, at = FINISHED_PROBE_ARRIVED + 50.milliseconds),
                    "the server must read the request when the probe of the Finished reaches it, at $FINISHED_PROBE_ARRIVED\n" +
                        report.describe(),
                )
            }
        }

    /**
     * The capture of a handshake quic-go abandoned after its five seconds, which our client now leaves at its first PTO.
     *
     * The capture: the network lost the client's first Initial and every answer to its second but one,
     * then both probes of its next timeout. Its third timeout's probes got through, 6 s after quic-go
     * first heard from it, to a server that had dropped the connection, and the client idled out.
     *
     * The captured client sent one probe on its first PTO; ours sends two (RFC 9002 §6.2.4), so the capture holds
     * nothing beyond that to replay. The backoff it showed is `PtoProbeTestSuite.anUnansweredConnectSendsTwoProbesAPtoAndBacksOff`.
     *
     * The one answer that arrived was quic-go's retransmitted ServerHello, which carried no
     * acknowledgement. quiche bundles one, so the modelled peer cannot stand in for it and the replay
     * loses that datagram instead: nothing the client sends before its first PTO differs for it.
     */
    @Test
    fun aHandshakeQuicGoAbandonedIsFollowedToOurFirstPto() =
        recordedTest {
            wrapTestBody {
                val capture = interopQuicGoHandshakeLossPeerGaveUp.withPeerDatagramLost(RETRANSMITTED_SERVER_HELLO)
                val whole = replayCapture(simEnv(), capture)
                assertTrue(whole.followedCaptureUntil(OUR_FIRST_PTO), whole.describe())
                assertEquals(2, whole.sent.count { it.at == OUR_FIRST_PTO }, "two probes on the first PTO\n${whole.describe()}")
            }
        }

    private companion object {
        /** Where a capture of a client that sent one probe on its first PTO and our client part: ours sends two. */
        val OUR_FIRST_PTO = 999.milliseconds

        /** In [interopS2nQuicHandshakeCorruptionStrandedRequest]: the client's probe of its Finished, which the network delivered. */
        val FINISHED_PROBE_ARRIVED = 4_159_743.microseconds

        /** In [interopQuicGoHandshakeLossPeerGaveUp]: the peer's second datagram. */
        const val RETRANSMITTED_SERVER_HELLO = 1
    }
}
