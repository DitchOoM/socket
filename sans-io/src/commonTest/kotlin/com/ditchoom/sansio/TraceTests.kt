package com.ditchoom.sansio

import com.ditchoom.buffer.MiB
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A trace point builds its fact only when its layer is traced; what is built shows only what its disclosure shows. */
class TraceTests {
    private val clock =
        object : Clock {
            var reads = 0

            override fun now(): Nanos = Nanos(7L * ++reads)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    private class Words(
        val text: Secret,
        val shown: Foreign,
    ) : TraceFact(),
        ToyTraced {
        override val at: Where get() = Where.Delivery

        override fun write(out: FactWriter) {
            out.put("password", text)
            out.put("peer said", shown)
        }
    }

    @Test
    fun offBuildsNothingAndReadsNoClock() {
        var built = 0
        Trace.Off.tell(ToyLayer) {
            built++
            Tick(1)
        }
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val other = Trace.of(Sessions.Everything, recorder, clock)
        other.tell(ToyLayer) {
            built++
            Tick(2)
        }
        assertEquals(0, built, "a layer not traced builds nothing")
        assertEquals(0, clock.reads)
        assertTrue(recorder.recording().all.isEmpty())
    }

    @Test
    fun onKeepsTheFactStampedByTheClock() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val trace = Trace.of(ToyLayer, recorder, clock)
        trace.tell(ToyLayer) { Tick(1) }
        trace.tell(ToyLayer) { Tick(2) }
        assertEquals(listOf(Nanos(7), Nanos(14)), recorder.recording().all.map { it.at })
    }

    @Test
    fun aNotableFactIsKeptWhenItsLayerIsNamed_andNotOtherwise() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val lane =
            ObserverLane(Observer.None, DrainStart { error("nothing to deliver") }, trace = Trace.of(Sessions.Everything, recorder, clock))
        lane.offer(Numbered(1))
        assertTrue(recorder.recording().all.isEmpty(), "Numbered is no session fact")
        lane.offer(SessionChanged(SessionState.Idle, Where.Session("session#1")))
        assertEquals(1, recorder.recording().all.size)
    }

    @Test
    fun aHiddenSecretIsNeverInARecording_aShownOneIs() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val production = Trace.of(ToyLayer, recorder, clock, Disclosure.Default)
        production.tell(ToyLayer) { Words(secret("hunter2"), Foreign("reason hunter2")) }
        val line =
            recorder
                .recording()
                .all
                .single()
                .toString()
        assertFalse(line.contains("hunter2"), line)
        assertTrue(line.contains("<secret>"), line)

        val everything = Recorder(1.MiB, WhenFull.Stop)
        Trace.of(ToyLayer, everything, clock, Disclosure.Everything).tell(ToyLayer) { Words(secret("hunter2"), Foreign("reason hunter2")) }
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
        Trace.of(ToyLayer, recorder, clock).tell(ToyLayer) { Words(secret("x"), Foreign("a host name example.org")) }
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
    fun layersAddUp() {
        val a = ToyLayer
        val b = Sessions.Everything
        assertTrue((a + b).includes(a))
        assertTrue((a + b).includes(b))
        assertFalse(a.includes(b))
        assertTrue((a + b).covers(Tick(1)))
        assertTrue(((a + b) + a).includes(b))
    }

    @Test
    fun aSessionFactIsAlsoTracedByItsLayer() {
        assertTrue(Sessions.Everything.covers(SessionChanged(SessionState.Idle, Where.Session("session#1"))))
        assertFalse(Sessions.Everything.covers(Tick(1)))
    }
}
