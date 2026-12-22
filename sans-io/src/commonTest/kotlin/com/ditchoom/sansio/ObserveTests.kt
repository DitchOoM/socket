package com.ditchoom.sansio

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What one `observe` call asks for: layers at levels. A trace point builds only what a route wants; what is built shows only what its disclosure shows. */
class ObserveTests {
    private val clock =
        object : Clock {
            var reads = 0

            override fun now(): Nanos = Nanos(7L * ++reads)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    private fun watch(
        selection: Selection,
        recorder: Recorder<*>,
        disclosure: Disclosure = Disclosure.Default,
    ): Watch.On =
        Watch.of(
            listOf(Observation.Kept(selection, recorder)),
            DrainStart { error("nothing is delivered live") },
            clock,
            disclosure,
        ) as Watch.On

    private class Words(
        val text: Secret,
        val shown: Foreign,
    ) : Fact(),
        ToyTraced {
        override val at: Where get() = Where.Delivery
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("password", text)
            out.put("peer said", shown)
        }
    }

    @Test
    fun offBuildsNothingAndReadsNoClock() {
        var built = 0
        Watch.Off.tell(ToyLayer, Level.Debug) {
            built++
            Tick(1)
        }
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        watch(Sessions.Debug, recorder).tell(ToyLayer, Level.Debug) {
            built++
            Tick(2)
        }
        assertEquals(0, built, "a layer nobody asked for builds nothing")
        assertEquals(0, clock.reads)
        assertTrue(recorder.recording().all.isEmpty())
    }

    @Test
    fun aDebugFactIsNotBuiltForARouteThatAsksForInfoAndAboveOnly() {
        var built = 0
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val on = watch(ToyLayer.Info, recorder)
        on.tell(ToyLayer, Level.Debug) {
            built++
            Tick(1)
        }
        assertEquals(0, built, "the level is checked before the fact is built")
        assertEquals(0, clock.reads, "and before a clock is read")
        on.tell(ToyLayer, Level.Info) {
            built++
            Noted(2, Level.Info)
        }
        assertEquals(1, built)
        assertEquals(1, recorder.recording().all.size)
    }

    @Test
    fun eachLevelIncludesTheOnesAfterIt() {
        val facts = listOf(Noted(1, Level.Debug), Noted(2, Level.Info), Noted(3, Level.Warning), Noted(4, Level.Problem))
        val taken = { selection: Selection -> facts.filter { selection.admits(it) }.map { it.n } }
        assertEquals(listOf(1, 2, 3, 4), taken(ToyLayer.Debug))
        assertEquals(listOf(2, 3, 4), taken(ToyLayer.Info))
        assertEquals(listOf(3, 4), taken(ToyLayer.Warning))
        assertEquals(listOf(4), taken(ToyLayer.Problem))
    }

    @Test
    fun aLayerBelowIsNeverIncludedUnlessNamed() {
        val session = SessionChanged(SessionState.Idle, Where.Session("session#1"))
        assertFalse(ToyLayer.Debug.admits(session), "Sessions is another layer")
        assertFalse(ToyLayer.Debug.wants(Sessions, Level.Problem))
        assertTrue((ToyLayer.Debug + Sessions.Info).admits(session))
        assertTrue((ToyLayer.Debug + Sessions.Info).admits(Tick(1)))
        assertFalse((ToyLayer.Warning + Sessions.Info).admits(Tick(1)), "each layer at its own level")
    }

    @Test
    fun aLayerNamedTwiceMeansTheMoreDetailedLevel() {
        for (selection in listOf(
            ToyLayer.Info + ToyLayer.Debug,
            ToyLayer.Debug + ToyLayer.Info,
            ToyLayer.Debug + ToyLayer.Debug + ToyLayer.Warning,
        )) {
            assertEquals(Level.Debug, selection.levelOf(ToyLayer, Level.Problem), "$selection")
            assertTrue(selection.admits(Tick(1)), "$selection")
            assertEquals("Toy.Debug", selection.toString(), "named once, as the more detailed")
        }
        assertEquals(Level.Warning, (ToyLayer.Problem + ToyLayer.Warning).levelOf(ToyLayer, Level.Problem))
    }

    @Test
    fun allLayersTakesEveryLayerAtItsLevel_andANamedLayerCanBeMoreDetailed() {
        val tick = Tick(1)
        val note = Noted(2, Level.Info)
        assertTrue(AllLayers.Info.admits(note))
        assertFalse(AllLayers.Info.admits(tick))
        assertTrue(AllLayers.Debug.admits(tick))
        assertTrue((AllLayers.Info + ToyLayer.Debug).admits(tick))
        assertFalse((AllLayers.Warning + ToyLayer.Debug).admits(Other(1)), "Other is Info, in no layer named: below AllLayers' level")
    }

    @Test
    fun onKeepsTheFactStampedByTheClock() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val on = watch(ToyLayer.Debug, recorder)
        on.tell(ToyLayer, Level.Debug) { Tick(1) }
        on.tell(ToyLayer, Level.Debug) { Tick(2) }
        assertEquals(listOf(Nanos(7), Nanos(14)), recorder.recording().all.map { it.at })
    }

    @Test
    fun aNotableFactIsKeptWhenItsLayerIsNamedAtItsLevel_andNotOtherwise() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val on = watch(Sessions.Info, recorder)
        on.offer(Numbered(1))
        assertTrue(recorder.recording().all.isEmpty(), "Numbered is no session fact")
        on.offer(SessionChanged(SessionState.Idle, Where.Session("session#1")))
        assertEquals(1, recorder.recording().all.size)
        on.tell(Sessions, Level.Debug) { BytesIn(Where.Session("session#1"), LinkNumber(1), 4.bytes, Mark.None) }
        assertEquals(1, recorder.recording().all.size, "a Debug fact is not wanted at Info")
    }

    @Test
    fun aFactWhoseLevelDependsOnItsContentIsFilteredByItsOwnLevelOnceBuilt() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val on = watch(Sessions.Warning, recorder)
        // the site passes the highest level the fact can have (Warning): the route filters by the built fact's own level
        on.tell(Sessions, Level.Warning) { SessionChanged(SessionState.Idle, Where.Session("session#1")) }
        assertTrue(recorder.recording().all.isEmpty())
        on.tell(Sessions, Level.Warning) { SessionChanged(SessionState.Waiting(1.seconds, End.WeFinished), Where.Session("session#1")) }
        assertEquals(1, recorder.recording().all.size)
    }

    @Test
    fun readingBackIsTyped_andAWhenOverTheLayerIsExhaustiveWithNoElse() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val on = watch(ProofLayer.Debug, recorder)
        on.tell(ProofLayer, Level.Debug) { ProofIn(1) }
        on.tell(ProofLayer, Level.Warning) { ProofLost(2) }
        on.offer(Other(9))
        val facts: List<Recorded<ProofEvent>> = recorder.recording().of(ProofLayer)
        val described =
            facts.map { r ->
                // no `else`, no cast: this stops compiling if ProofEvent gains a case nobody handles here
                when (val f = r.fact) {
                    is ProofIn -> "in ${f.n}"
                    is ProofLost -> "lost ${f.n}"
                }
            }
        assertEquals(listOf("in 1", "lost 2"), described)
    }

    @Test
    fun aHiddenSecretIsNeverInARecording_aShownOneIs() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        watch(
            ToyLayer.Debug,
            recorder,
            Disclosure.Default,
        ).tell(ToyLayer, Level.Debug) { Words(secret("hunter2"), Foreign("reason hunter2")) }
        val line =
            recorder
                .recording()
                .all
                .single()
                .toString()
        assertFalse(line.contains("hunter2"), line)
        assertTrue(line.contains("<secret>"), line)

        val everything = Recorder(1.MiB, WhenFull.Stop)
        watch(
            ToyLayer.Debug,
            everything,
            Disclosure.Everything,
        ).tell(ToyLayer, Level.Debug) { Words(secret("hunter2"), Foreign("reason hunter2")) }
        assertTrue(
            everything
                .recording()
                .all
                .single()
                .toString()
                .contains("hunter2"),
        )
    }

    @Test
    fun peerTextAndMessagesAreSizesOnly_underTheDefault() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        watch(ToyLayer.Debug, recorder).tell(ToyLayer, Level.Debug) { Words(secret("x"), Foreign("a host name example.org")) }
        val line =
            recorder
                .recording()
                .all
                .single()
                .toString()
        assertFalse(line.contains("example.org"), line)
        assertTrue(line.contains("<23 B>"), line)
    }

    @Test
    fun severalRoutesAddUp_eachWithItsOwnLayersAndLevels() {
        val everything = Recorder(1.MiB, WhenFull.Stop)
        val problems = Recorder(1.MiB, WhenFull.Stop)
        val on =
            Watch.of(
                listOf(Observation.Kept(AllLayers.Debug, everything), Observation.Kept(ToyLayer.Problem, problems)),
                DrainStart { error("nothing is delivered live") },
                clock,
            ) as Watch.On
        on.tell(ToyLayer, Level.Debug) { Tick(1) }
        on.tell(ToyLayer, Level.Problem) { Noted(2, Level.Problem) }
        assertEquals(2, everything.recording().all.size)
        assertEquals(listOf(2), problems.recording().of(ToyLayer).map { (it.fact as Noted).n })
    }

    @Test
    fun aFactMadeOnALaneCarriesItsPassNumber_andOneMadeElsewhereSaysSoByType() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val on = watch(ToyLayer.Debug, recorder)
        val passes = PassCounter()
        passes.began()
        passes.began()
        on.tell(ToyLayer, Level.Debug, passes) { Tick(1) }
        on.tell(ToyLayer, Level.Debug) { Tick(2) }
        val (onALane, elsewhere) = recorder.recording().all.map { it.fact.pass }
        assertEquals(Pass.On(PassNumber(2)), onALane)
        assertSame(Pass.Elsewhere, elsewhere)
        assertIs<Pass.On>(onALane)
    }

    @Test
    fun aSelectionPrintsItsLayersAtTheirLevels() {
        assertEquals("Toy.Debug + Sessions.Warning", (ToyLayer.Debug + Sessions.Warning).toString())
        assertEquals("AllLayers.Info", AllLayers.Info.toString())
    }
}

/** A layer of a sealed type, to prove a `when` over a recording is exhaustive. */
internal sealed interface ProofEvent : Observed

internal class ProofIn(
    val n: Int,
) : Fact(),
    ProofEvent {
    override val at: Where get() = Where.Delivery
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter): Unit = out.put("n", n)
}

internal class ProofLost(
    val n: Int,
) : Fact(),
    ProofEvent {
    override val at: Where get() = Where.Delivery
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter): Unit = out.put("n", n)
}

internal object ProofLayer : Layer<ProofEvent>("Proof", { it is ProofEvent })

/** A fact of the toy layer with a level of its own. */
internal class Noted(
    val n: Int,
    override val level: Level,
) : Fact(),
    ToyTraced {
    override val at: Where get() = Where.Delivery

    override fun write(out: FactWriter): Unit = out.put("n", n)
}
