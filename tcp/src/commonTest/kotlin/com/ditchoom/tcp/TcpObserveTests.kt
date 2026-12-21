@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.BytesIn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Flushed
import com.ditchoom.sansio.Joined
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Pass
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionChanged
import com.ditchoom.sansio.Sessions
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.connect
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.Accepted
import com.ditchoom.transport.Buffers
import com.ditchoom.transport.BuffersEnded
import com.ditchoom.transport.ConnectFailed
import com.ditchoom.transport.Connected
import com.ditchoom.transport.Defect
import com.ditchoom.transport.DescriptorLimitLow
import com.ditchoom.transport.Ended
import com.ditchoom.transport.Goodbye
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LoopLate
import com.ditchoom.transport.PhaseEnded
import com.ditchoom.transport.PhaseStarted
import com.ditchoom.transport.SocketCloseAsked
import com.ditchoom.transport.SocketEvents
import com.ditchoom.transport.SocketLayerFact
import com.ditchoom.transport.SocketObserved
import com.ditchoom.transport.StepHeld
import com.ditchoom.transport.StillWaiting
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.sansio.Frames
import com.ditchoom.transport.sansio.body
import com.ditchoom.transport.sansio.finish
import com.ditchoom.transport.sansio.send
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** What a config's `observe` calls keep of a session over a real loopback socket, at which level, and what they never keep. */
class TcpObserveTests {
    private fun tcp() = networkCapabilities().transports.contains(TransportKind.TCP)

    private val secretBody = "PAYLOAD-MARKER-4471"

    private suspend fun CoroutineScope.roundTrip(
        net: FakeNetwork,
        config: TransportConfig,
    ) {
        val server = net.bindLoopback(0).orReturn { fail("not bound: $it") }
        try {
            val serving = launch { server.serve { echoUntilEnd() } }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed = async { session.runOn(net.transport(Dial(FAKE_SERVER, server.port), config)) }
            session.send(frames, body(secretBody))
            withTimeout(20.seconds) { frames.received.receive() }
            session.finish(frames)
            assertIs<End.PeerFinished>(withTimeout(10.seconds) { closed.await() }.last)
            serving.cancel()
        } finally {
            server.stopAccepting()
        }
    }

    @Test
    fun aDebugRecordingKeepsItsFactsInOrder_andNoneOfItsPayloadOrItsHost() =
        runTest {
            val net = FakeNetwork(this)
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            roundTrip(net, TransportConfig.Default.observe(Tcp.Debug + Sessions.Debug, recorder))
            val kept = recorder.recording().all
            val facts = kept.map { it.fact }
            assertTrue(facts.any { it is Joined }, "$kept")
            assertTrue(facts.any { it is Connected }, "$kept")
            assertTrue(facts.any { it is SessionChanged }, "$kept")
            assertTrue(facts.any { it is BytesIn }, "$kept")
            assertTrue(facts.any { it is Flushed }, "$kept")
            assertTrue(facts.any { it is HalfClosed }, "$kept")
            assertTrue(facts.any { it is Ended }, "$kept")
            val sent = facts.filterIsInstance<Sent>().sumOf { it.bytes.inWholeBytes }
            val received = facts.filterIsInstance<Received>().sumOf { it.bytes.inWholeBytes }
            assertTrue(sent >= 4 + secretBody.length, "the frame left: $sent B")
            assertEquals(sent, received, "the server echoed every byte")
            assertEquals(kept.map { it.seq }.sorted(), kept.map { it.seq }, "in the order recorded")
            val text = kept.joinToString("\n")
            for (hidden in listOf(
                secretBody,
                "localhost",
                FAKE_SERVER,
                "127.0.0.1",
                "::1",
            )) {
                assertFalse(text.contains(hidden), "$hidden is in:\n$text")
            }
        }

    @Test
    fun anInfoRecordingKeepsWhatHappenedAndNoChunk_andAWarningOneKeepsNoConnect() =
        runTest {
            val net = FakeNetwork(this)
            val info = Recorder(1.MiB, WhenFull.DropOldest)
            val warning = Recorder(1.MiB, WhenFull.DropOldest)
            roundTrip(net, TransportConfig.Default.observe(Tcp.Info, info).observe(Tcp.Warning, warning))
            val infoFacts = info.recording().of(Tcp).map { it.fact }
            assertTrue(infoFacts.any { it is Connected }, "$infoFacts")
            assertTrue(infoFacts.any { it is Ended }, "$infoFacts")
            assertTrue(infoFacts.none { it is Received || it is Sent || it is HalfClosed }, "a Debug fact is not Info: $infoFacts")
            assertTrue(warning.recording().all.none { it.fact.level < Level.Warning }, "${warning.recording().all}")
        }

    @Test
    fun aConnectionWithNoUnsentLimitSaysSoOnce_atInfo_andNeverRepeatsIt() =
        runTest {
            val net = FakeNetwork(this)
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            roundTrip(net, TransportConfig.Default.observe(Tcp.Info, recorder))
            val said =
                recorder
                    .recording()
                    .of(Tcp)
                    .map { it.fact }
                    .filterIsInstance<UnsentLimitUnavailable>()
            // A platform that holds the limit (a JVM with its natives) says nothing; one that cannot says why, once per connection
            // (the loopback echo makes two: the client's and the server's).
            assertTrue(said.size <= 2, "$said")
            assertEquals(said.map { it.at }.distinct().size, said.size, "once per connection: $said")
        }

    @Test
    fun anObserverAndARecorderTogether_theObserverIsToldOnlyWhatItAskedFor() =
        runTest {
            val net = FakeNetwork(this)
            val events = Channel<Observed>(Channel.UNLIMITED)
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            roundTrip(net, TransportConfig.Default.observe(Tcp.Debug, recorder).observe(Tcp.Info, Observer { events.trySend(it) }))
            val seen = ArrayList<Observed>()
            withTimeout(10.seconds) {
                while (seen.none { it is Ended }) seen += events.receive()
            }
            assertTrue(seen.any { it is Connected }, "$seen")
            assertTrue(seen.none { it.level == Level.Debug }, "$seen")
            assertTrue(recorder.recording().all.any { it.fact is Received }, "the recorder kept what the observer was never told")
            assertTrue(recorder.recording().all.any { it.fact is Connected }, "and what it was told")
        }

    @Test
    fun readingTheTcpLayerBackIsTypedAndEveryFactItHoldsIsNamed() =
        runTest {
            val net = FakeNetwork(this)
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            roundTrip(net, TransportConfig.Default.observe(Tcp.Debug, recorder))
            val kept: List<com.ditchoom.sansio.Recorded<SocketObserved>> = recorder.recording().of(Tcp)
            val words =
                kept.map { r ->
                    // Exhaustive twice over, with no else: SocketObserved is sealed (this module's own facts and the one slot for a
                    // layer's), and TcpFact is sealed (what :tcp owns). A fact the layer gains and this test does not name fails to compile.
                    when (val f = r.fact) {
                        is PhaseStarted, is PhaseEnded -> "phase"
                        is Connected -> "connected"
                        is ConnectFailed -> "connect failed"
                        is Accepted, is AcceptFailed, is HandshakeRefused -> "server"
                        is Ended -> "ended"
                        is Goodbye -> "goodbye"
                        is StillWaiting, is StepHeld, is LoopLate, is Defect, is DescriptorLimitLow, is SocketCloseAsked -> "report"
                        // the Tcp layer's one slot holds TcpFact and nothing else
                        is SocketLayerFact ->
                            when (val own = f as TcpFact) {
                                is Received -> "received ${own.bytes.inWholeBytes}"
                                is Sent -> "sent ${own.bytes.inWholeBytes}"
                                is HalfClosed -> "half closed"
                                is LoopHandoff -> "handoff"
                                is UnsentLimitMoved, is UnsentLimitUnavailable, is UnsentWait -> "unsent"
                            }
                    }
                }
            assertTrue("connected" in words && "ended" in words && words.any { it.startsWith("received") }, "$words")
        }

    @Test
    fun aClientConnectionTellsWhatItsMemoryCameToRightAfterItsEnd_underTheNameOfItsOtherFacts() =
        runTest {
            val net = FakeNetwork(this)
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            roundTrip(net, TransportConfig.Default.observe(Tcp.Info + Buffers.Info, recorder))
            val kept = recorder.recording().all.map { it.fact }
            val ended = kept.indexOfFirst { it is Ended }
            val buffers = kept.indexOfFirst { it is BuffersEnded }
            assertTrue(ended >= 0 && buffers == ended + 1, "the memory summary follows the end: $kept")
            assertEquals(kept[ended].at, kept[buffers].at)
            // How much the connection took through its factory depends on the platform (Apple and Node hand over memory of their own); the summary is told on all.
        }

    @Test
    fun anAcceptedConnectionTellsWhatItsMemoryCameToUnderTheNameOfItsAccept() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val events = Channel<Observed>(Channel.UNLIMITED)
            val config = TransportConfig.Default.observe(Tcp.Info + Buffers.Info, Observer { events.trySend(it) })
            val server =
                TcpListener
                    .bind(
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                        config,
                    ).orReturn { fail("not bound: $it") }
            try {
                val serving = launch { server.serve { echoUntilEnd() } }
                val frames = Frames()
                val session = Session(frames, Limits.Default, Reconnect.Never)
                val closed =
                    async(
                        Dispatchers.Default,
                    ) { session.runOn(TcpConnection.transport(Dial("localhost", server.port), TransportConfig.Default)) }
                session.send(frames, body(secretBody))
                withTimeout(20.seconds) { frames.received.receive() }
                session.finish(frames)
                withTimeout(10.seconds) { closed.await() }
                val seen = ArrayList<Observed>()
                withTimeout(20.seconds) {
                    while (seen.none { it is BuffersEnded }) seen += events.receive()
                }
                val accepted = seen.filterIsInstance<Accepted>().single()
                val buffers = seen.filterIsInstance<BuffersEnded>().single()
                assertEquals(accepted.at, buffers.at)
                assertTrue(seen.indexOfFirst { it is Ended } < seen.indexOfFirst { it is BuffersEnded }, "$seen")
                serving.cancel()
            } finally {
                server.stopAccepting()
            }
        }

    @Test
    fun aCloseTheAppAsksIsToldBeforeTheEnd_gracefulWaitingForNothingOrImmediateOnAbort() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            for (abort in listOf(false, true)) {
                val recorder = Recorder(1.MiB, WhenFull.DropOldest)
                val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
                try {
                    val serving = launch { server.serve { echoUntilEnd() } }
                    val socket =
                        TcpConnection
                            .connect(Dial("localhost", server.port), TransportConfig.Default.observe(Tcp.Info, recorder))
                            .orReturn { fail("not connected: $it") }
                    if (abort) socket.abort() else socket.close()
                    val kept = recorder.recording().of(Tcp).map { it.fact }
                    val asked = kept.filterIsInstance<SocketCloseAsked>().single()
                    assertEquals(CloseAsker.App, asked.by)
                    assertEquals(if (abort) CloseWaits.Immediate else CloseWaits.Nothing, asked.waits)
                    assertTrue(kept.indexOf(asked) > kept.indexOfFirst { it is Connected }, "$kept")
                    assertEquals(kept.first().at, asked.at)
                    serving.cancel()
                } finally {
                    server.stopAccepting()
                }
            }
        }

    @Test
    fun theFactsOfOnePassOfTheSessionLaneShareItsNumber_andTheSocketsSayElsewhere() =
        runTest {
            val net = FakeNetwork(this)
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            roundTrip(net, TransportConfig.Default.observe(Sessions.Debug + Tcp.Debug, recorder))
            val kept = recorder.recording().all.map { it.fact }
            val lane = kept.filter { it is BytesIn || it is Flushed || it is SessionChanged }
            assertTrue(lane.isNotEmpty() && lane.all { it.pass is Pass.On }, "$lane")
            val passes = lane.filter { it is BytesIn || it is Flushed }.map { (it.pass as Pass.On).number }
            assertEquals(passes.sorted(), passes, "a pass number never goes back")
            assertTrue(kept.filterIsInstance<Received>().all { it.pass === Pass.Elsewhere }, "a socket read says elsewhere by type")
        }

    @Test
    fun aRecorderStampsOnTheConfigsClocks_inEitherOrder() {
        for (order in 0..1) {
            val virtual = VirtualClock()
            val clocks = Clocks(virtual, kotlin.time.Clock.System)
            val recorder = Recorder(1.MiB, WhenFull.Stop)
            val config =
                if (order == 0) {
                    TransportConfig.Default.withClocks(clocks).observe(Tcp.Debug, recorder)
                } else {
                    TransportConfig.Default.observe(Tcp.Debug, recorder).withClocks(clocks)
                }
            virtual.advance(5_000_000_000L)
            val on = config.watch as Watch.On
            on.offer(SocketEvents.defect(IllegalStateException("x"), Where.Pool("test")))
            assertEquals(
                5.seconds.inWholeNanoseconds,
                recorder
                    .recording()
                    .all
                    .single()
                    .at.raw,
                "order $order",
            )
        }
    }

    @Test
    fun theDisclosureOfTheConfigIsTheRecordersDisclosure() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val production = TransportConfig.Default.observe(Tcp.Debug, recorder)
        assertSame(production.disclosure, (production.watch as Watch.On).disclosure)
        @OptIn(com.ditchoom.sansio.ShowsSecrets::class)
        val everything = production.withSecretsShown()
        assertSame(com.ditchoom.sansio.Disclosure.Everything, (everything.watch as Watch.On).disclosure)
    }

    @Test
    fun withNothingObservingNoWatchIsOn_andANoneObserverChangesNothing() {
        val config = TransportConfig.Default
        assertSame(Watch.Off, config.watch)
        assertSame(config, config.observe(AllLayers.Info, Observer.None))
    }

    @Test
    fun severalCallsAddUp() {
        val a = Recorder(1.MiB, WhenFull.Stop)
        val b = Recorder(1.MiB, WhenFull.Stop)
        val config =
            TransportConfig.Default
                .observe(Tcp.Debug, a)
                .observe(Sessions.Info, b)
                .observe(AllLayers.Problem, Observer { })
        assertEquals(3, config.observing.size)
        assertTrue(config.watch is Watch.On)
    }
}
