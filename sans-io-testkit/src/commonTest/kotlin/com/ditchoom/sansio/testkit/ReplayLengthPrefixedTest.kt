@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Handed
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.replaycheck.ReplayRig
import com.ditchoom.sansio.replaycheck.replayCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The completeness check over the test kit's reference machine, [LengthPrefixedMachine] (frames in, acks out, an idle
 * timer), run by the kit's own pump ([VirtualTransport] and [MachineHarness]): what the recording kept is enough for a
 * fresh machine, fed in memory, to answer the same, byte for byte.
 */
class ReplayLengthPrefixedTest {
    private class Fresh {
        val log = EventLog()
        val session =
            Session(
                object : MachineFactory {
                    override fun machine(
                        session: Session,
                        link: LinkAttempt,
                    ): Machine = LengthPrefixedMachine(MAX_BODY, IDLE, LoggedEvents(log))

                    override fun verdict(end: Failure): Failure = end
                },
                Limits.Default,
                Reconnect.Never,
            )
        val rig = ReplayRig(session, { _, _ -> error("this protocol has no calls") }) { log.transcript() }
    }

    private fun run(script: (VirtualTransport, MachineHarness) -> Unit): Pair<Recorder<*>, String> {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock)
        val recorder = Recorder(2.MiB, WhenFull.Stop)
        transport.replaying = Replaying.of(recorder, clock, BufferFactory.managed())
        val mine = Fresh()
        val run = mine.session.startOn(transport)
        val link = transport.open()
        script(transport, link)
        if (!run.isOver) {
            if (!link.isEnded) link.end(End.PeerFinished)
        }
        assertTrue(run.isOver)
        return recorder to mine.log.transcript()
    }

    private fun assertSame(
        recorder: Recorder<*>,
        digest: String,
    ) {
        val report = replayCheck(recorder.recording().all, digest, Fresh().rig)
        assertTrue(report.same, "$report")
        assertEquals(Handed.Whole, recorder.recording().handed)
        report.replayed.release()
        recorder.release()
    }

    @Test
    fun framesInPiecesAcksAndAnIdleAbortReplayTheSame() {
        val (recorder, digest) =
            run { transport, link ->
                link.feed("\u0000\u0005he")
                link.feed("llo\u0000\u0003ab")
                link.feed("c")
                transport.advance(5_000)
                link.feed("\u0000\u0002xy")
                transport.advance(IDLE + 1)
            }
        assertTrue(digest.contains("message(68656c6c6f)") && digest.contains("message(616263)"), digest)
        assertSame(recorder, digest)
    }

    @Test
    fun aFrameCutByTheEndAndAHeaderTooLargeReplayTheSame() {
        for (
        script in
        listOf<(VirtualTransport, MachineHarness) -> Unit>(
            { _, link ->
                link.feed("\u0000\u0009abc")
                link.finish()
            },
            { _, link -> link.feed("翿\u0001") },
            { _, link ->
                link.feed("\u0000\u0001z")
                link.finish()
            },
        )
        ) {
            val (recorder, digest) = run(script)
            assertSame(recorder, digest)
        }
    }

    // Four tests, each every fourth cut (a browser run gives a test 2 s).
    @Test
    fun theSameInputsCutAtEveryOffsetReplayTheSame0() = inputsCutAtEveryFourthOffset(0)

    @Test
    fun theSameInputsCutAtEveryOffsetReplayTheSame1() = inputsCutAtEveryFourthOffset(1)

    @Test
    fun theSameInputsCutAtEveryOffsetReplayTheSame2() = inputsCutAtEveryFourthOffset(2)

    @Test
    fun theSameInputsCutAtEveryOffsetReplayTheSame3() = inputsCutAtEveryFourthOffset(3)

    private fun inputsCutAtEveryFourthOffset(remainder: Int) {
        val wire = "\u0000\u0003abc\u0000\u0002de\u0000\u0004fghi"
        for (cut in (1 until wire.length).filter { it % 4 == remainder }) {
            val (recorder, digest) =
                run { transport, link ->
                    link.feed(wire.substring(0, cut))
                    link.feed(wire.substring(cut))
                    transport.advance(IDLE + 1)
                }
            assertSame(recorder, digest)
        }
    }

    @Test
    fun theLinkEndingInEveryWayReplaysTheSame() {
        for (end in listOf<Failure>(End.PeerFinished, End.Lost(com.ditchoom.outcome.LossKind.NetworkGone))) {
            val (recorder, digest) =
                run { _, link ->
                    link.feed("\u0000\u0002ok")
                    link.end(end)
                }
            assertSame(recorder, digest)
        }
    }

    private companion object {
        const val MAX_BODY = 64
        const val IDLE = 10_000L
    }
}
