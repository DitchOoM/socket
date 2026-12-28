package com.ditchoom.sansio.testkit.orders

import com.ditchoom.sansio.ExperimentalSansIoApi

/**
 * Runs the events of a small [world] in every order that can matter, each in a world made anew by the block, and fails with the shortest order
 * that breaks a rule, as a test to paste ([theOrder]).
 *
 * ```
 * @Test fun aTicketIsPaidOnceWhateverComesFirst() {
 *     everyOrder {
 *         val desk = TicketDesk()
 *         val link = link("the desk", desk)
 *         val paid = awaits("the price", link)
 *         may("the app asks", link) { desk.ask { paid.answered(it) } }
 *         comes("the peer's ticket", link) { link.harness.feed("TICKET 12\n") }
 *         comes("the peer finishes", link) { link.harness.finish() }
 *     }
 * }
 * ```
 *
 * Not run are orders that only swap neighbours that cannot tell each other apart: they reach different [Party]s, neither makes the other
 * impossible, and no rule looks at both. What an event reaches is what it was said to reach and what the links saw it reach; one of which
 * nothing was said reaches everybody. The first time two events are taken to be independent, both orders are run and compared.
 *
 * With more orders than [effort] allows, those in which the fewest events were made to wait are run, however long each waits, then orders drawn from a seed; the answer and
 * a printed line say how many are left. Nothing is random or timed otherwise: the same test does the same on every machine.
 *
 * @throws OrderBroken when a rule does not hold in one of the orders.
 */
@ExperimentalSansIoApi
public fun everyOrder(
    effort: Effort = Effort.Default,
    world: World.() -> Unit,
): OrdersRun {
    val walker = Walker(world, effort.steps)
    val search = Search(walker, effort)
    val found = search.run()
    val run = OrdersRun(search, effort)
    if (found is Search.Found.Fault) throw brokenBy(found, walker, run)
    if (!run.isComplete) println(run)
    return run
}

/**
 * Runs one order of the [world] that [everyOrder] runs in all of them: [events] in this order, each as soon as it can come. What comes by
 * itself goes on where the next of them cannot come yet, and after the last; what may never come and is not named does not. This is the test
 * that a failure of [everyOrder] prints.
 *
 * @throws OrderBroken when a rule does not hold.
 * @throws IllegalArgumentException when one of the [events] can never come where it is named.
 */
@ExperimentalSansIoApi
public fun theOrder(
    vararg events: String,
    world: World.() -> Unit,
): Unit = followOrder(events.asList(), Walker(world, Effort.Default.steps))

/** How much [everyOrder] runs. */
@ExperimentalSansIoApi
public class Effort private constructor(
    /** The most orders run one after the other from the most ordinary on. */
    public val runs: Int,
    /** How many more are drawn from [seed] when [runs] were not enough. */
    public val samples: Int,
    /** What [samples] are drawn from. */
    public val seed: Long,
    /** The most events of one order. One that is longer is cut there, and counted as cut. */
    public val steps: Int,
) {
    /** This with [runs]. */
    public fun withRuns(runs: Int): Effort = Effort(runs, samples, seed, steps)

    /** This with [samples] drawn from [seed]. */
    public fun withSamples(
        samples: Int,
        seed: Long = this.seed,
    ): Effort = Effort(runs, samples, seed, steps)

    /** This with [steps]. */
    public fun withSteps(steps: Int): Effort = Effort(runs, samples, seed, steps)

    override fun toString(): String = "Effort(runs=$runs, samples=$samples, seed=$seed, steps=$steps)"

    public companion object {
        /** 2,000 orders, then 200 drawn from seed 1, of at most 400 events. */
        public val Default: Effort = Effort(2_000, 200, 1, 400)
    }
}

/** What [everyOrder] ran, and what it did not. */
@ExperimentalSansIoApi
public class OrdersRun internal constructor(
    search: Search,
    private val effort: Effort,
) {
    /** Orders run to their end, no two of them equal but for neighbours that cannot tell each other apart. */
    public val orders: Int = search.whole

    /** Orders left where they became equal to one that was run. */
    public val sameAsAnother: Int = search.same

    /** Orders known to differ from all that ran, and not run. More orders may branch off each. Zero is every order. */
    public val left: Int = search.left

    /** Orders cut at the most events an order may have ([Effort.steps]). */
    public val cut: Int = search.tooLong

    /** Orders drawn from the seed, beside [orders]. */
    public val sampled: Int = search.sampled

    /** Pairs of events that were taken to be independent, each compared both ways round. */
    public val independentPairs: Int = search.pairsChecked

    private val timeHeldBack = search.timeHeldBack

    /** Whether every order that can matter was run to its end: nothing [left], none [cut], and no timer was held back ([Time.WhenAllIsQuiet]). */
    public val isComplete: Boolean get() = left == 0 && cut == 0 && !timeHeldBack

    /** Each fact ([World.oneFact]) that parts of the code saw differently after some event, with who held the stale copy and the first order found. */
    public val disagreements: List<Disagreement> =
        search.differing.values.map { Disagreement(it.differs.fact, it.differs.stale, it.differs.views, it.order) }

    /** Fails with every one of [disagreements], unless there are none. */
    public fun assertOneView() {
        if (disagreements.isNotEmpty()) throw AssertionError(disagreements.joinToString("\n\n"))
    }

    /** Fails unless [isComplete]. */
    public fun assertComplete() {
        if (!isComplete) throw AssertionError("$this")
    }

    override fun toString(): String {
        val text = StringBuilder("$orders orders run")
        if (isComplete) return text.append(": every one that can matter ($sameAsAnother more were equal to one of them)").toString()
        text.append(", NOT every one: $left known ones are left")
        if (cut > 0) text.append(", $cut were cut after ${effort.steps} events")
        if (sampled > 0) text.append(", $sampled more were drawn from seed ${effort.seed}")
        if (timeHeldBack) text.append(", and no timer went off while something else could come (Time.WhenAllIsQuiet)")
        return text.toString()
    }
}

/** Parts of our own code that held different views of one [fact]. */
@ExperimentalSansIoApi
public class Disagreement internal constructor(
    /** The fact, as [World.oneFact] named it. */
    public val fact: String,
    /** Who had not learned what the others already said. */
    public val stale: List<String>,
    /** What each holder said. */
    public val views: List<Pair<String, String>>,
    /** The events that led there. */
    public val order: List<String>,
) {
    override fun toString(): String =
        "\"$fact\" is seen differently: ${views.joinToString {
            "${it.first} says ${it.second}"
        }}. Stale: ${stale.joinToString()}. After:\n" +
            order.withIndex().joinToString("\n") { "  ${it.index + 1}. ${it.value}" }
}

/** An order in which a rule did not hold. The message has the shortest such order found, what went on in it, and the test to paste. */
@ExperimentalSansIoApi
public class OrderBroken internal constructor(
    /** The rule. */
    public val rule: String,
    /** The events to name to [theOrder]: none of them can be left out. */
    public val order: List<String>,
    message: String,
    why: Throwable,
) : AssertionError(message, why)
