package com.ditchoom.socket.quic.replay

import com.ditchoom.socket.quic.MigrationSimEnv
import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.QuichePairByHand
import com.ditchoom.socket.testkit.flight.recordedTest
import com.ditchoom.socket.trace.TraceEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The kept CI recordings of a core client echoing over a lossy link to a core server (`replay-recordings/` under
 * jvmTest's resources), each replayed twice ([replayRecording]) on this platform's quiche: both ends follow their
 * recordings whole, each running quiche's timeout once at each firing it recorded and never otherwise, and the two
 * replays are one. They were recorded before the core recorded its driver's actions, so each converts by
 * [RecordingToRun]'s rules for such recordings.
 */
abstract class KeptRecordingReplayTestSuite {
    internal abstract fun simEnv(): MigrationSimEnv

    /** The text of the kept recording file [name]. */
    internal abstract fun keptRecording(name: String): String

    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    private fun followedWholeTwice(name: String) =
        recordedTest {
            wrapTestBody {
                val run =
                    keptRecordingRun(
                        name,
                        TraceEvent.parseAll(keptRecording("$name.client.trace")),
                        TraceEvent.parseAll(keptRecording("$name.server.trace")),
                    )
                val first = replayRecording(simEnv(), run)
                val second = replayRecording(simEnv(), run)
                assertEquals(RunCourse.FollowedRecording, first.course, first.describe())
                assertEquals(QuichePairByHand.Ending.ClosedLocally, first.client.ending, first.describe())
                assertEquals(
                    KEPT_PAYLOAD,
                    first.server.read
                        .single()
                        .bytes,
                    first.describe(),
                )
                assertEquals(
                    KEPT_PAYLOAD,
                    first.client.read
                        .single()
                        .bytes,
                    first.describe(),
                )
                for ((end, recorded) in listOf(first.client to run.client, first.server to run.server)) {
                    assertEquals(
                        recorded.actions.count { it is EndAction.TimerRan },
                        end.timers,
                        "${end.role} timeouts\n${first.describe()}",
                    )
                }
                assertEquals(first.describe(), second.describe(), "the same run replays the same way")
            }
        }

    /** A CI recording (Windows JDK 21 JNI) whose client ran its handshake probe's timer, then read HANDSHAKE_DONE in that turn. */
    @Test
    fun handshakeProbeOverdueAtConfirmation() = followedWholeTwice("handshake-probe-overdue-at-confirmation")

    /** A CI recording (macOS JDK 21 FFM) whose client resent its lost payload on the late acknowledgement it read, running no timer. */
    @Test
    fun lossFoundOnALateAck() = followedWholeTwice("loss-found-on-a-late-ack")

    /** A CI recording whose client ran no timer: it read the server's Handshake answer late, then a late acknowledgement. */
    @Test
    fun noTimerRunHandshakeThenLateAck() = followedWholeTwice("no-timer-run-handshake-then-late-ack")

    /** A CI recording whose client ran no timer through its handshake. */
    @Test
    fun noTimerRunHandshake() = followedWholeTwice("no-timer-run-handshake")

    /** A CI recording whose client ran no timer after its handshake. */
    @Test
    fun noTimerRunOneRtt() = followedWholeTwice("no-timer-run-one-rtt")

    /** A CI recording (macOS JDK 25 FFM) whose client's probe left 14.8 ms after its timer ran. */
    @Test
    fun probeWrittenLate() = followedWholeTwice("probe-written-late")

    /** A CI recording whose client read a datagram and answered it in one turn, both stamped with one clock reading. */
    @Test
    fun sameTurnAnswer() = followedWholeTwice("same-turn-answer")

    /** A CI recording (macOS JDK 21 FFM) of a slow client whose payload was lost and resent when its timeout ran. */
    @Test
    fun slowClientLossyRetransmit() = followedWholeTwice("slow-client-lossy-retransmit")

    /** A CI recording (macOS JDK 21 FFM) whose client's timer ran 2.0 ms before a replay's quiche fell due. */
    @Test
    fun timerFiredBeforeReplayDue() = followedWholeTwice("timer-fired-before-replay-due")

    /** A CI recording (Windows JDK 21 JNI) whose client ran its timeout, read a datagram, then wrote, in one turn. */
    @Test
    fun timerThenReadInOneTurn() = followedWholeTwice("timer-then-read-in-one-turn")

    /**
     * A CI recording (macOS JDK 21 FFM) whose client's write was taken in its handshake probe's turn. The recorded client
     * sent one probe on its first PTO, the write beside it; ours sends two (RFC 9002 §6.2.4), the second where the
     * recording has the write, and the two replays still agree.
     */
    @Test
    fun writeWithHandshakeProbe() =
        recordedTest {
            wrapTestBody {
                val name = "write-with-handshake-probe"
                val run =
                    keptRecordingRun(
                        name,
                        TraceEvent.parseAll(keptRecording("$name.client.trace")),
                        TraceEvent.parseAll(keptRecording("$name.server.trace")),
                    )
                val first = replayRecording(simEnv(), run)
                val left = assertIs<RunCourse.LeftRecording>(first.course, first.describe()).divergence
                val probe = assertIs<RunDivergence.DatagramDiffers>(left, first.describe())
                assertEquals(QuicRole.Client to 2, probe.role to probe.ordinal, first.describe())
                assertEquals(listOf(PacketKind.Handshake), probe.replayed, "the first PTO's second probe\n${first.describe()}")
                assertEquals(first.describe(), replayRecording(simEnv(), run).describe(), "the same run replays the same way")
            }
        }
}

/** What each application of a kept recording read and wrote: one echo of this many bytes. */
internal const val KEPT_PAYLOAD = 600

/**
 * The run a kept recording, made before the core recorded its driver's actions, holds: each application's one write of
 * [KEPT_PAYLOAD] bytes on the first stream stands right before the first datagram after the handshake's that could carry
 * it (a 1-RTT packet, at least 500 bytes long), as the recording client's and its echoing server's did.
 */
internal fun keptRecordingRun(
    name: String,
    client: List<TraceEvent>,
    server: List<TraceEvent>,
): RecordedRun {
    assertTrue(client.none { it is TraceEvent.Pass }, "$name was recorded before the driver's actions were")
    val app =
        UnrecordedApp.Wrote(
            stream = 0,
            bytes = KEPT_PAYLOAD,
            end = StreamEnd.Open,
            carriedFrom = KEPT_DATA,
        )
    val transport = TransportSetup(idleTimeout = KEPT_IDLE)
    return assertIs<RecordingToRun.Converted.Run>(
        RecordingToRun.convert(name, KEPT_ALPN, client, server, transport, transport, clientApp = app, serverApp = app),
    ).run
}

private const val KEPT_DATA = 500
private const val KEPT_ALPN = "test"
private val KEPT_IDLE = 10.seconds
