package com.ditchoom.sansio.testkit.orders

/** Where a walk stood before a step: a place other orders branch off. */
internal class Place(
    private val came: Came,
    /** Events that need not come here: everything after them was run, or waits to be, from where they came first. */
    val asleep: Map<String, Foot>,
    /** How often on the way here an event was made to wait that would have come first by itself. One that waits on counts no more. */
    val delays: Int,
    /** Events that others were let past, and that still have not come. */
    private val delayed: Set<String>,
) {
    var enabled: List<String> = emptyList()
    val run = LinkedHashMap<String, Foot>(FEW)
    val wanted = HashSet<String>(FEW)

    /** The places after this one that an order still to run may go through. */
    val next = HashMap<String, Place>(FEW)

    /** Whether no order that is still to run begins at this place or goes through it. */
    private fun isDone(): Boolean = next.isEmpty() && run.keys.containsAll(wanted)

    /** Forgets this place and those before it that nothing goes through any more: what was run there stays known. */
    fun forgetWhenDone() {
        var at = this
        while (at.isDone()) {
            val from = at.came
            if (from !is Came.From) return
            from.before.next
                .remove(from.by)
                .let { }
            at = from.before
        }
    }

    private fun passedBy(event: String): List<String> = enabled.subList(0, enabled.indexOf(event).coerceAtLeast(0))

    /** [delays] once [event] came here. */
    fun delaysWith(event: String): Int = delays + if (delayed.containsAll(passedBy(event))) 0 else 1

    /** [delayed] once [event] came here. */
    fun delayedWith(event: String): Set<String> = (delayed + passedBy(event)) - event

    fun way(): List<String> {
        val way = ArrayList<String>()
        var at = this
        while (true) {
            when (val from = at.came) {
                Came.First -> return way.asReversed()
                is Came.From -> {
                    way += from.by
                    at = from.before
                }
            }
        }
    }

    private companion object {
        /** Most places have one event run, and there are many places. */
        const val FEW = 2
    }

    /** How a walk gets to a place. */
    sealed interface Came {
        /** It begins there. */
        object First : Came

        /** From [before], when the event [by] ran. */
        class From(
            val before: Place,
            val by: String,
        ) : Came
    }
}

/** What is run next. */
private sealed interface NextOrder {
    object NoneLeft : NextOrder

    /** An order that is known and not run yet: [event] at [at]. */
    class Branch(
        val at: Place,
        val event: String,
    ) : NextOrder
}

/** What a search found of one stale copy: the first order that shows it. */
internal class FoundDiffering(
    val differs: Differs,
    val order: List<String>,
)

/**
 * Runs orders, each in a world made anew and led along its beginning by name: a machine cannot be copied half way, and what cannot be made
 * again from the same calls is itself a fault ([SAME_ORDER]).
 *
 * Which orders. The first is the one in which each event comes as soon as it can. After a run, two events of it that came one after the other
 * and depend on each other make one more order, in which the later one comes first (dynamic partial-order reduction); an event that some other
 * one made impossible is run before it. Events that do not depend on each other are left in the order they came in, and an order that would only
 * swap such events is cut where that shows (sleep sets). The orders in which the fewest events were made to wait are run first, however
 * long each waits, so what is left when the runs are used up is the least ordinary part.
 *
 * Two events depend on each other when one party was reached by both, when one makes the other impossible, or when a rule looks at a party
 * of each. What an event reached is what the world said of it and what the links saw while it ran.
 */
internal class Search(
    private val walker: Walker,
    private val effort: Effort,
) {
    private val first = Place(Place.Came.First, emptyMap(), 0, emptySet())
    private val waiting = ArrayList<ArrayDeque<NextOrder.Branch>>()

    var whole = 0
        private set
    var same = 0
        private set
    var tooLong = 0
        private set
    var sampled = 0
        private set
    var pairsChecked = 0
        private set
    var timeHeldBack = false
        private set
    val differing = LinkedHashMap<String, FoundDiffering>()

    /** Orders that are known to differ from all that ran, and were not run. More may branch off each of them. */
    val left: Int get() = waiting.sumOf { queue -> queue.count { it.event !in it.at.run } }

    private val runs: Int get() = whole + same + tooLong

    sealed interface Found {
        object Nothing : Found

        class Fault(
            val walk: Walk,
            val broken: Stopped.Broken,
            val from: Origin,
        ) : Found
    }

    /** How a failing order was come by. */
    enum class Origin { InTurn, Sampled }

    fun run(): Found {
        var found = faultOf(explore(first, Picks.NONE), Origin.InTurn)
        while (found is Found.Nothing && runs < effort.runs) {
            val next = nextOrder()
            if (next !is NextOrder.Branch) break
            found = faultOf(explore(next.at, next.event), Origin.InTurn)
        }
        if (found is Found.Fault) return found
        if (left == 0 && tooLong == 0) return Found.Nothing
        val random = Dice(effort.seed)
        repeat(effort.samples) {
            sampled++
            val walk = walker.walk(Sampling(random))
            note(walk)
            val drawn = faultOf(walk, Origin.Sampled)
            if (drawn is Found.Fault) return drawn
        }
        return Found.Nothing
    }

    private fun faultOf(
        walk: Walk,
        from: Origin,
    ): Found =
        when (val stopped = walk.stopped) {
            is Stopped.Broken -> Found.Fault(walk, stopped, from)
            else -> Found.Nothing
        }

    private fun note(walk: Walk) {
        if (walk.timers == Timers.HeldBack) timeHeldBack = true
        for (d in walk.differs) {
            val key = "${d.fact}: ${d.stale}"
            differing.getOrPut(key) { FoundDiffering(d, walk.steps.take(d.step + 1).map { it.name }) }
        }
    }

    private fun nextOrder(): NextOrder {
        for (queue in waiting) {
            while (queue.isNotEmpty()) {
                val branch = queue.removeFirst()
                if (branch.event !in branch.at.run) return branch
            }
        }
        return NextOrder.NoneLeft
    }

    private fun want(
        at: Place,
        event: String,
    ) {
        if (event in at.asleep || event in at.run || !at.wanted.add(event)) return
        val delays = at.delaysWith(event)
        while (waiting.size <= delays) waiting += ArrayDeque<NextOrder.Branch>()
        waiting[delays].addLast(NextOrder.Branch(at, event))
    }

    /** Runs to [from], then [event] ([Picks.NONE]: what comes first), then each event as soon as it can. */
    private fun explore(
        from: Place,
        event: String,
    ): Walk {
        val way = from.way()
        val places = ArrayList<Place>()
        var here = first
        val walk =
            walker.walk(
                object : Picks {
                    override fun pick(
                        at: Int,
                        enabled: List<Candidate>,
                    ): String {
                        val names = enabled.map { it.name }
                        if (here.enabled.isEmpty()) {
                            here.enabled = names
                        } else if (here.enabled != names) {
                            throw Broke(
                                SAME_ORDER,
                                "the same events in the same order led elsewhere: ${here.enabled} could come next, now $names",
                            )
                        }
                        places += here
                        if (at < way.size) return way[at]
                        if (at == way.size && event != Picks.NONE) return event
                        return names.firstOrNull { it !in here.asleep } ?: Picks.NONE
                    }

                    override fun ran(
                        at: Int,
                        step: Step,
                    ) {
                        val place = here
                        here =
                            place.next.getOrPut(step.name) {
                                val asleep = HashMap<String, Foot>(place.asleep.size + place.run.size)
                                for (known in listOf(place.asleep, place.run)) {
                                    for ((name, foot) in known) {
                                        if (name != step.name &&
                                            !depend(foot, name, step.foot, step.name, step.seenTogether)
                                        ) {
                                            asleep[name] = foot
                                        }
                                    }
                                }
                                Place(Place.Came.From(place, step.name), asleep, place.delaysWith(step.name), place.delayedWith(step.name))
                            }
                        place.run.getOrPut(step.name) { step.foot }
                    }
                },
            )
        when (walk.stopped) {
            Stopped.SameAsAnother -> same++
            Stopped.TooLong -> tooLong++
            else -> whole++
        }
        note(walk)
        if (walk.stopped !is Stopped.Broken) branchOff(walk, places)
        here.forgetWhenDone()
        return walk
    }

    /** Finds in [walk] what would have gone otherwise in another order, and asks for that order. */
    private fun branchOff(
        walk: Walk,
        places: List<Place>,
    ) {
        val steps = walk.steps
        // For each step, those that had to come before it: it depends on them, or on one that does.
        val behind = ArrayList<BooleanArray>(steps.size)
        for (j in steps.indices) {
            val late = steps[j]
            val mine = BooleanArray(steps.size)
            for (i in j - 1 downTo 0) {
                if (mine[i]) continue
                val early = steps[i]
                val made = late.since == i
                if (!made && !depend(early.foot, early.name, late.foot, late.name, late.seenTogether)) {
                    if (i == j - 1) checkOnce(steps, i)
                    continue
                }
                if (!made) reverse(steps, places[i], i, j, behind, mine)
                mine[i] = true
                for (k in 0 until i) if (behind[i][k]) mine[k] = true
            }
            behind += mine
            for (gone in late.foot.undid) want(places[j], gone)
        }
        // What an order left out at its cut may come at any place where it could.
        if (walk.stopped is Stopped.TooLong &&
            steps.isNotEmpty()
        ) {
            for (i in steps.indices) for (name in steps[i].enabled) want(places[i], name)
        }
    }

    /**
     * The steps [i] and [j] depend on each other and nothing between them orders them: what came between and did not need [i], then [j], can
     * come at [at] without it. One event that this may begin with is enough, and none when one of them runs from there anyway (source sets).
     */
    private fun reverse(
        steps: List<Step>,
        at: Place,
        i: Int,
        j: Int,
        behind: List<BooleanArray>,
        ofJ: BooleanArray,
    ) {
        val without = ((i + 1) until j).filter { !behind[it][i] }
        val begins =
            without.filter { k -> without.none { it < k && behind[k][it] } } + if (without.none { ofJ[it] }) listOf(j) else emptyList()
        val names = begins.map { steps[it].name }
        if (names.none { it in at.run || it in at.wanted || it in at.asleep }) want(at, names.first())
    }

    private val pairs = HashSet<Pair<String, String>>()

    /**
     * The steps [i] and the one after it were taken to be independent. The first time two events are, they are run the other way round too:
     * if that leads elsewhere, one of them reaches more than was said of it, and orders would be left out for it.
     */
    private fun checkOnce(
        steps: List<Step>,
        i: Int,
    ) {
        val a = steps[i]
        val b = steps[i + 1]
        if (b.name !in a.enabled || a.name == NOTHING_MORE || b.name == NOTHING_MORE) return
        val pair = if (a.name < b.name) a.name to b.name else b.name to a.name
        if (!pairs.add(pair)) return
        pairsChecked++
        val before = steps.take(i).map { it.name }
        val one = walker.walk(Led(before + a.name + b.name))
        val other = walker.walk(Led(before + b.name + a.name))
        if (one.stopped is Stopped.Whole && other.stopped is Stopped.Whole && one.look == other.look) return
        throw IllegalStateException(
            "\"${a.name}\" and \"${b.name}\" are said to reach different parties, and it matters which comes first. " +
                "Name everything each of them reaches, or nothing: then every order of them is run.\n" +
                "After $before, \"${a.name}\" first:\n${one.look}\n\"${b.name}\" first:\n${other.look}",
        )
    }

    /** Exactly these events, then a stop. */
    private class Led(
        private val names: List<String>,
    ) : Picks {
        override fun pick(
            at: Int,
            enabled: List<Candidate>,
        ): String =
            when {
                at == names.size -> Picks.STOP
                enabled.any { it.name == names[at] } -> names[at]
                else -> Picks.IMPOSSIBLE
            }
    }

    /** Any order: each is drawn with its own odds that an event comes out of its turn, from half of them to one in thirty-two. */
    private class Sampling(
        private val random: Dice,
    ) : Picks {
        private val odds = 2 shl (2 * random.below(3))

        override fun pick(
            at: Int,
            enabled: List<Candidate>,
        ): String = enabled[if (random.below(odds) == 0) random.below(enabled.size) else 0].name
    }

    companion object {
        const val SAME_ORDER = "the same order goes the same way"

        fun depend(
            one: Foot,
            oneName: String,
            other: Foot,
            otherName: String,
            together: List<Long>,
        ): Boolean {
            if (one.reached and other.reached != 0L) return true
            if (oneName in other.undid || otherName in one.undid) return true
            // What may never come does not come after nothing more did.
            if (one.certainty == EventKind.NothingMoreComes && other.certainty == EventKind.MayCome) return true
            if (other.certainty == EventKind.NothingMoreComes && one.certainty == EventKind.MayCome) return true
            return together.any { it and one.reached != 0L && it and other.reached != 0L }
        }
    }
}

/** Numbers drawn from a seed, the same on every platform (SplitMix64). */
internal class Dice(
    private var state: Long,
) {
    fun below(bound: Int): Int {
        state += -0x61c8864680b583ebL
        var z = state
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return ((z xor (z ushr 31)) ushr 1).rem(bound).toInt()
    }
}
