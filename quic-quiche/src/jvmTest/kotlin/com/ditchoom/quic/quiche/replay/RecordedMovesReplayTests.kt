package com.ditchoom.quic.quiche.replay

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.PacketNumber
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.edge.CoreConnection
import com.ditchoom.quic.quiche.core.edge.EdgeEnd
import com.ditchoom.quic.quiche.core.edge.End
import com.ditchoom.quic.quiche.core.edge.TestCertificate
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.acceptStream
import com.ditchoom.quic.quiche.core.edge.coreCertPath
import com.ditchoom.quic.quiche.core.edge.coreTlsConfig
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.edge.writeFullyFreeing
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.jvmSimSkips
import com.ditchoom.quic.read
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A recorded connection that moved, lost a PATH_CHALLENGE, had a request sent again after it was read, and skipped packet
 * numbers plays back to its last step, each datagram as long as it was. quiche skips where the recording says, which only the
 * simulation library can be told.
 */
class RecordedMovesReplayTests {
    @Test
    fun aRecordedConnectionPlaysToItsLastStep() =
        recordedBlocking {
            for ((seed, recorded) in lossy.withIndex()) {
                for ((end, events) in listOf("client" to recorded.first, "server" to recorded.second)) {
                    assertTrue(events.calls(DriverCall.NumberSkipped) > 0, "$seed: the $end skips a packet number")
                    assertTrue(events.dryPasses() > 0, "$seed: the $end has a pass that found quiche dry")
                }
                assertTrue(recorded.first.calls(DriverCall.PathProbed) >= MOVES, "$seed: the client moves")

                val report = replay(recorded.first, recorded.second)
                assertEquals(RunCourse.FollowedRecording, report.course, "$seed: ${report.describe()}")
                assertEquals(emptyList(), report.otherLengths(), "seed $seed")
                assertEquals(emptyList(), report.otherTimes(), "seed $seed: both ends' quiche read the recorded clock")
            }
        }

    /** The same recording without its skips has acknowledgements of other lengths. */
    @Test
    fun withoutItsSkipsARecordingHasOtherLengths() =
        recordedBlocking {
            val cut = { events: List<TraceEvent> -> events.filterNot { it.isCall(DriverCall.NumberSkipped) } }
            assertNotEquals(emptyList(), replay(cut(quiet.first), cut(quiet.second)).otherLengths())
        }

    /** quiche forgets a lost PATH_CHALLENGE in a pass that writes nothing: without those passes some of the recordings are left. */
    @Test
    fun withoutItsDryPassesARecordingIsAnotherCourse() =
        recordedBlocking {
            val cut = { events: List<TraceEvent> -> events.filterNot { it is TraceEvent.Pass && it.isDry() } }
            val courses = lossy.map { replay(cut(it.first), cut(it.second)).course }
            assertTrue(courses.any { it is RunCourse.LeftRecording }, "$courses")
        }

    /** A recording from before dry passes and skips were recorded: the passes are placed by rule, which holds on a link that keeps its order. */
    @Test
    fun aRecordingOfTheFirstKindIsFollowedByRule() =
        recordedBlocking {
            val first = { events: List<TraceEvent> ->
                events.filterNot {
                    (it is TraceEvent.Pass && it.isDry()) || it.isCall(DriverCall.Edition) || it.isCall(DriverCall.NumberSkipped)
                }
            }
            val run = run(first(quiet.first), first(quiet.second))
            assertEquals(DryPasses.PlacedByRule, run.client.dryPasses)
            assertEquals(DryPasses.Recorded, run(quiet.first, quiet.second).client.dryPasses)
            val report = replayRecording(environment(), run)
            assertEquals(RunCourse.FollowedRecording, report.course, report.describe())
        }

    /** The skips read back from the lengths alone are the recorded ones; one that could be before several datagrams says so. */
    @Test
    fun skipsAreReadBackFromTheLengths() =
        recordedBlocking {
            val told = run(quiet.first, quiet.second)
            val untold = told.skipping(emptySet(), emptySet())
            val back = readBackSkips(::environment, untold)
            for ((end, places) in listOf(told.client to back.client, told.server to back.server)) {
                val skipped =
                    end.actions
                        .filterIsInstance<EndAction.Wrote>()
                        .filter { it.number == PacketNumber.Skipped }
                        .map { it.ordinal }
                for (place in places) {
                    val among =
                        when (place) {
                            is SkipPlace.Known -> listOf(place.before)
                            is SkipPlace.OneOf -> place.candidates
                        }
                    assertTrue(among.any { it in skipped }, "${end.role}: $place is none of $skipped; read back $places")
                }
                assertTrue(places.isNotEmpty(), "${end.role} skipped before $skipped")
            }
            assertEquals(LengthsAgree.Throughout, back.agree)
            assertEquals(RunCourse.FollowedRecording, back.report.course)
        }

    /** The datagrams of other lengths than recorded. */
    private fun RunReplayReport.otherLengths() =
        listOf(client, server).flatMap { end ->
            end.wrote
                .filter {
                    it.length != it.recordedLength
                }.map { "${end.role} #${it.ordinal}: ${it.length}, recorded ${it.recordedLength}" }
        }

    /** The timers that were not due when the recording ran them, and the datagrams quiche's pacer held otherwise than recorded. */
    private fun RunReplayReport.otherTimes() =
        listOf(client, server).flatMap { end ->
            end.slips.map { "${end.role}: timer recorded at ${it.recorded}, due at ${it.ranAt}" } +
                end.wrote
                    .filter { it.recordedHold != PacerHold.Of(it.hold) }
                    .map { "${end.role} #${it.ordinal}: held ${it.hold}, recorded ${it.recordedHold}" }
        }

    private fun List<TraceEvent>.calls(call: DriverCall) = count { it.isCall(call) }

    private fun TraceEvent.isCall(call: DriverCall) = this is TraceEvent.DriverCall && this.call == call.name

    private fun TraceEvent.Pass.isDry() = toString().endsWith("PASS 0 All")

    private fun List<TraceEvent>.dryPasses() = count { it is TraceEvent.Pass && it.isDry() }

    /** Through the text a file holds. */
    private suspend fun replay(
        client: List<TraceEvent>,
        server: List<TraceEvent>,
    ): RunReplayReport = replayRecording(environment(), run(client, server))

    private fun run(
        client: List<TraceEvent>,
        server: List<TraceEvent>,
    ): RecordedRun {
        val text = { events: List<TraceEvent> -> TraceEvent.parseAll(events.joinToString("\n")) }
        return assertIs<RecordingToRun.Converted.Run>(
            RecordingToRun.convert("moves", ALPN, text(client), text(server), SETUP, SETUP),
        ).run
    }

    /** quiche with the certificate the virtual server has: the size of its flight is part of the course. */
    private fun environment(): MigrationSimEnv {
        val base = jvmMigrationSimEnv(jvmSimSkips())
        return MigrationSimEnv(
            base.api,
            coreCertPath(TestCertificate.Rsa2048.chain),
            coreCertPath(TestCertificate.Rsa2048.key),
            base.codec,
            base.draws,
            base.skips,
        )
    }

    private companion object {
        const val ALPN = "test"
        const val MOVES = 4
        const val SMALL = 600
        const val MESSAGE = 24
        const val ROUNDS = 60

        val ONE_WAY = 20.milliseconds

        val SETUP = TransportSetup(activeMigration = ActiveMigration.Allowed)
        val ANY = PeerKey.v4(0, 0L)

        const val SEEDS = 12
        const val LOSS = 0.05
        const val MESSAGES = 8

        /** A client's and a server's recording of a connection on a link that keeps its order. */
        val quiet: Pair<List<TraceEvent>, List<TraceEvent>> by lazy {
            recordOf(seed = 1) { pair ->
                repeat(ROUNDS) { transfer(pair) }
                repeat(MOVES) {
                    pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())
                    pair.lose(End.Client, 2)
                    transfer(pair)
                    pair.runFor(3.seconds)
                    repeat(ROUNDS) { transfer(pair) }
                }
            }
        }

        /** Recordings of connections that moved while their link delayed, reordered and lost datagrams, each of another seed. */
        val lossy: List<Pair<List<TraceEvent>, List<TraceEvent>>> by lazy {
            (1L..SEEDS).map(::recordLossy)
        }

        fun recordLossy(seed: Long): Pair<List<TraceEvent>, List<TraceEvent>> =
            recordOf(seed) { pair ->
                val line = pair.client.connection.openStream()
                repeat(MESSAGES) { message(pair, line) }
                pair.link.both {
                    delay(Duration.ZERO, ONE_WAY * 2)
                    drop(LOSS)
                }
                repeat(MOVES) {
                    pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())
                    repeat(MESSAGES) {
                        message(pair, line)
                        pair.runFor(ONE_WAY)
                    }
                    pair.runFor(1.seconds)
                }
                pair.link.both { }
                pair.runFor(1.seconds)
                // Each request arrives and is read to its end, and what says so is lost, so it comes again.
                repeat(ROUNDS) {
                    pair.lose(End.Server, if (it % 4 == 0) 2 else 0)
                    transfer(pair)
                }
                launch { (line as OwnedHalfCloseable).finishWriting() }
                pair.runFor(3.seconds)
            }

        fun recordOf(
            seed: Long,
            scenario: suspend CoroutineScope.(VirtualPair) -> Unit,
        ): Pair<List<TraceEvent>, List<TraceEvent>> {
            val client = CopyOnWriteArrayList<TraceEvent>()
            val server = CopyOnWriteArrayList<TraceEvent>()
            val into = { events: MutableList<TraceEvent> ->
                Tracing.Captured(QuicTraceCapture.perConnection { TraceSink { events += it } })
            }
            val plain = SETUP.toOptions(ALPN)
            VirtualPair.with(
                plain.withTrace(into(client)),
                serverOptions = { plain.withTrace(into(server)).forServer() },
                network = { oneWay = ONE_WAY },
                linkSeed = seed,
                tls = coreTlsConfig(TestCertificate.Rsa2048),
            ) { pair ->
                val accepted = pair.accept()
                launch { runCatching { while (true) echoOne(accepted) } }
                scenario(pair)
                pair.client.connection.closeNow(QuicError.NoError)
                pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
                pair.runFor(1.seconds)
            }
            val whole = { events: List<TraceEvent> -> events.any { it is TraceEvent.State && it.name.endsWith(".Closed") } }
            val limit = System.nanoTime() + 10.seconds.inWholeNanoseconds
            while (!(whole(client) && whole(server)) && System.nanoTime() < limit) Thread.onSpinWait()
            return client.toList() to server.toList()
        }

        /** Writes a request on a new stream and waits, on the pair's time, until its echo ended. */
        suspend fun CoroutineScope.transfer(pair: VirtualPair) {
            var back = 0
            var done = false
            launch {
                val stream = pair.client.connection.openStream()
                stream.writeFullyFreeing(filled(SMALL), 30.seconds)
                (stream as OwnedHalfCloseable).finishWriting()
                while (true) {
                    when (val read = stream.read(30.seconds).bufferOrNull()) {
                        is ReadBuffer -> {
                            back += read.remaining()
                            read.freeIfNeeded()
                        }
                        else -> break
                    }
                }
                done = true
            }
            pair.runUntil(within = 60.seconds) { done }
            assertEquals(SMALL, back)
        }

        /** Writes [MESSAGE] bytes on [stream] and waits, on the pair's time, until their echo is back. The stream stays open. */
        suspend fun CoroutineScope.message(
            pair: VirtualPair,
            stream: QuicByteStream,
        ) {
            var back = 0
            launch {
                stream.writeFullyFreeing(filled(MESSAGE), 30.seconds)
                while (back < MESSAGE) {
                    val read = stream.read(30.seconds).bufferOrNull() ?: break
                    back += read.remaining()
                    read.freeIfNeeded()
                }
            }
            pair.runUntil(within = 60.seconds) { back == MESSAGE }
        }

        suspend fun CoroutineScope.echoOne(server: CoreConnection) {
            val stream = server.acceptStream()
            launch {
                while (true) {
                    when (val read = stream.read(30.seconds).bufferOrNull()) {
                        is ReadBuffer -> stream.writeFullyFreeing(read, 30.seconds)
                        else -> break
                    }
                }
                (stream as OwnedHalfCloseable).finishWriting()
            }
        }

        fun filled(bytes: Int): PlatformBuffer =
            BufferPool.io.allocate(bytes.bytes).apply {
                repeat(bytes) { writeByte('x'.code.toByte()) }
                resetForRead()
            }
    }
}
