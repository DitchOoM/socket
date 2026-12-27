@file:OptIn(ExperimentalSansIoApi::class, RecordsRealBytes::class)

package com.ditchoom.testkit.flight

import com.ditchoom.buffer.MiB
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.LiveBuffers
import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.sansio.testkit.startOn
import com.ditchoom.testshared.pathOf
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A session that takes every byte and says nothing: the smallest thing a recording can be made of. */
private class SinkProtocol : Protocol("sink/1") {
    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = SinkSession
}

private object SinkSession : ProtocolSession {
    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine =
        object : Machine {
            override fun onBytes(
                input: Inlet,
                mark: Mark,
                now: Nanos,
            ): Want {
                input.bytes.position(input.bytes.limit())
                return Want.More
            }

            override fun onFlush(
                out: Outlet,
                now: Nanos,
            ): Next = Next.Idle

            override fun onEnd(
                end: Failure,
                now: Nanos,
            ) = Unit
        }

    override fun verdict(end: Failure): Failure = end

    override fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op =
        object : Op() {
            override fun save(into: CallBuilder) = Unit

            override fun run(now: Nanos) = Unit

            override fun settled(outcome: OpResult) = Unit

            override fun ended(end: Failure) = Unit
        }
}

/** A failing test on virtual time writes its replay recording with the other evidence, and names the one line that plays it. */
class ReplayEvidenceTests {
    private val directory = Files.createTempDirectory("replay-evidence").toFile()
    private val settings = listOf("core.flight.dir", "core.flight.root", "core.flight.lane")
    private val before = settings.associateWith { System.getProperty(it) }
    private val memory = LiveBuffers()

    @BeforeTest
    fun into() {
        System.setProperty("core.flight.dir", directory.path)
        System.setProperty("core.flight.root", directory.path)
        System.setProperty("core.flight.lane", "a-job:a-module:jvmTest")
    }

    @AfterTest
    fun back() {
        for ((key, value) in before) if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        directory.deleteRecursively()
    }

    private fun ci(): Boolean = System.getenv("CI").orEmpty().let { it.isNotEmpty() && !it.equals("false", true) && it != "0" }

    private fun kitRun(replay: ReplayEvidence) {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock, memory)
        transport.replaying = Replaying.of(replay.recorder, clock, memory)
        val session = Session(SinkSession, Limits.Default, Reconnect.Never)
        session.startOn(transport)
        val link = transport.open()
        transport.advance(1_000)
        link.feed("hello")
        transport.advance(1_000)
        link.feed(" world")
    }

    @Test
    fun aFailedTestWritesItsRecording_theFailureNamesTheFileAndTheLine_andTheFilePlays() {
        val replay = ReplayEvidence(Recorder(1.MiB, WhenFull.Stop), SinkProtocol(), memory, RealBytesOnCi.Allow)
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedTest(replay) {
                    kitRun(replay)
                    error("planted")
                }
            }
        val recorded = assertIs<ReplayRecorded>(failure.cause)
        val saved = assertIs<ReplaySaved.Saved>(recorded.saved)
        assertTrue(
            saved.path.text.endsWith(
                "ReplayEvidenceTests/aFailedTestWritesItsRecording_theFailureNamesTheFileAndTheLine_andTheFilePlays.replay.recording",
            ),
            saved.path.text,
        )
        assertTrue(saved.path.text in failure.message.orEmpty() && saved.line in failure.message.orEmpty(), failure.message)
        assertTrue(
            saved.line.startsWith("replayTest(recordingFile(FilePath.of(\"${saved.path}\").getOrElse { error(\"\$it\") }), SinkProtocol("),
            saved.line,
        )

        // The line is a test: it plays the file the failure named.
        replayTest(recordingFile(pathOf(directory.path + "/" + saved.path)), SinkProtocol(), memory) { played ->
            assertEquals(ReplayResult.Same, played.result, "$played")
            assertEquals(played.inputs, played.delivered, "every recorded input was delivered")
        }
        memory.assertNoneLive()
    }

    @Test
    fun aPassingTestWritesNothing_andGivesTheRecorderBack() {
        val replay = ReplayEvidence(Recorder(1.MiB, WhenFull.Stop), SinkProtocol(), memory, RealBytesOnCi.Allow)
        recordedTest(replay) { kitRun(replay) }
        assertEquals(emptyList(), directory.walkTopDown().filter { it.isFile }.toList())
        assertEquals(0L, replay.recorder.used.inWholeBytes)
        memory.assertNoneLive()
    }

    @Test
    fun realBytesAreNotWrittenOnCiUnlessAllowed() {
        val replay = ReplayEvidence(Recorder(1.MiB, WhenFull.Stop), SinkProtocol(), memory)
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedTest(replay) {
                    kitRun(replay)
                    error("planted")
                }
            }
        val saved = assertIs<ReplayRecorded>(failure.cause).saved
        val files = directory.walkTopDown().filter { it.name.endsWith(".replay.recording") }.toList()
        if (ci()) {
            assertEquals(ReplaySaved.RealBytesOnCi, saved)
            assertEquals(emptyList(), files)
        } else {
            assertIs<ReplaySaved.Saved>(saved)
            assertEquals(1, files.size)
        }
        memory.assertNoneLive()
    }
}
