package com.ditchoom.sansio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** An event a test offers, by its number. */
internal class Numbered(
    val n: Int,
) : Fact() {
    override val level: Level get() = Level.Info
    override val at: Where get() = Where.Delivery

    override fun write(out: FactWriter): Unit = out.put("n", n)

    override fun equals(other: Any?): Boolean = other is Numbered && other.n == n

    override fun hashCode(): Int = n
}

/**
 * [ObserverLane] with a drain the test runs by hand: every interleaving here is forced, never waited for. The drain the
 * lane asks for is only recorded ([Starts.asked]); the test decides when it runs.
 */
class ObserverLaneTests {
    private class Starts : DrainStart {
        var asked = 0

        override fun start(lane: ObserverLane) {
            asked++
        }
    }

    @Test
    fun eventsArriveInOfferOrder_andOneDrainIsAskedForWhileNoneRuns() {
        val seen = mutableListOf<Observed>()
        val starts = Starts()
        val lane = ObserverLane(Observer { seen += it }, starts)
        lane.offer(Numbered(1))
        lane.offer(Numbered(2))
        lane.offer(Numbered(3))
        assertEquals(1, starts.asked, "a drain already asked for is not asked for again")
        lane.drain()
        assertEquals(listOf<Observed>(Numbered(1), Numbered(2), Numbered(3)), seen)
        lane.offer(Numbered(4))
        assertEquals(2, starts.asked, "the drain let go: the next offer asks again")
    }

    @Test
    fun aFullLaneDropsTheNewest_countsThem_andDeliversTheCountFirst() {
        val seen = mutableListOf<Observed>()
        val lane = ObserverLane(Observer { seen += it }, Starts(), capacity = 4)
        // The drain never runs while these are offered: an observer that is stuck. Every offer returns at once.
        for (n in 1..10) lane.offer(Numbered(n))
        lane.drain()
        assertEquals(listOf<Observed>(Dropped(6), Numbered(1), Numbered(2), Numbered(3), Numbered(4)), seen)
    }

    @Test
    fun offersMadeWhileTheObserverRuns_queueBehindIt_andNeverRunItTwice() {
        val seen = mutableListOf<Observed>()
        val starts = Starts()
        lateinit var lane: ObserverLane
        var inside = 0
        lane =
            ObserverLane(
                Observer {
                    inside++
                    check(inside == 1) { "the observer ran concurrently with itself" }
                    seen += it
                    // A producer offering while the observer runs: the forced interleaving of a slow observer.
                    if (it == Numbered(1)) for (n in 2..9) lane.offer(Numbered(n))
                    inside--
                },
                starts,
                capacity = 4,
            )
        lane.offer(Numbered(1))
        lane.drain()
        assertEquals(1, starts.asked, "offers during a drain start no second one")
        assertEquals(listOf<Observed>(Numbered(1), Dropped(4), Numbered(2), Numbered(3), Numbered(4), Numbered(5)), seen)
    }

    @Test
    fun anObserverThrow_leavesTheDrainAsItIs_andTheLaneDeliversTheRestOnANewDrain() {
        val seen = mutableListOf<Observed>()
        val starts = Starts()
        val boom = IllegalStateException("observer bug")
        val lane =
            ObserverLane(
                Observer {
                    if (it == Numbered(2)) throw boom
                    seen += it
                },
                starts,
            )
        for (n in 1..3) lane.offer(Numbered(n))
        assertSame(boom, assertFailsWith<IllegalStateException> { lane.drain() })
        assertEquals(2, starts.asked, "what is still queued gets a drain of its own")
        lane.drain()
        assertEquals(listOf<Observed>(Numbered(1), Numbered(3)), seen)
    }

    @Test
    fun aLaneThatSeesNothingMakesNothing() {
        val starts = Starts()
        val lane = ObserverLane(Observer { }, starts)
        lane.drain()
        assertEquals(0, starts.asked)
    }

    @Test
    fun noneIsTheIdentityOfPlus_andItsWatchIsOff() {
        val a = Observer { }
        assertSame(a, a + Observer.None)
        assertSame(a, Observer.None + a)
        assertSame(Watch.Off, Watch.of(Observer.None, DrainStart { }))
    }

    @Test
    fun plusTellsBoth_inOrder() {
        val seen = mutableListOf<String>()
        val both = Observer { seen += "a${(it as Numbered).n}" } + Observer { seen += "b${(it as Numbered).n}" }
        both.seen(Numbered(1))
        assertEquals(listOf("a1", "b1"), seen)
    }

    @Test
    fun anOffWatchBuildsNothing() {
        var built = 0
        Watch.Off.tell {
            built++
            Numbered(1)
        }
        assertEquals(0, built)
    }
}
