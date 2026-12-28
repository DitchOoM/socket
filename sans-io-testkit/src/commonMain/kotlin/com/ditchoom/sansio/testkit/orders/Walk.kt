package com.ditchoom.sansio.testkit.orders

import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.ContractViolation
import com.ditchoom.sansio.testkit.MachineHarness

/** What makes an event's order against another's matter, found while it ran: the parties it reached, and the events it made impossible. */
internal class Foot(
    val reached: Long,
    val certainty: EventKind,
    val undid: Set<String>,
)

internal enum class EventKind { Comes, MayCome, NothingMoreComes }

/** One event that can come next. */
internal class Candidate(
    val name: String,
    val kind: EventKind,
    val on: Long,
    val act: () -> Unit,
)

/** What one event of a walk was, and what stood beside it. */
internal class Step(
    val name: String,
    /** What could have come instead, itself included, the one that comes first by itself first. */
    val enabled: List<String>,
    val foot: Foot,
    /** The step after which it could come, -1 for one that could from the start. */
    val since: Int,
    /** What the rules look at together ([World.always]). */
    val seenTogether: List<Long>,
)

/** After [step] of an order the holders of [fact] said different things: [stale] are those who had not changed what they say. */
internal class Differs(
    val fact: String,
    val stale: List<String>,
    val views: List<Pair<String, String>>,
    val step: Int,
)

internal sealed interface Stopped {
    /** Nothing is left to happen, and everything held. */
    object Whole : Stopped

    class Broken(
        val rule: String,
        val why: Throwable,
    ) : Stopped

    /** What could still come was run after an equal beginning. */
    object SameAsAnother : Stopped

    /** There was more to come after the most steps an order may have. */
    object TooLong : Stopped

    /** A step that was asked for by name could not come. */
    object NotPossible : Stopped
}

/** One order as it ran. */
internal class Walk(
    val steps: List<Step>,
    val stopped: Stopped,
    val differs: List<Differs>,
    val log: List<Pair<Int, String>>,
    /** What could be told of the world after the last step: what two orders of independent events must agree in. */
    val look: String,
    val timers: Timers,
)

/** Which timers an order had. */
internal enum class Timers {
    /** Every one that could go off was among the events that could come. */
    AmongTheEvents,

    /** One at least was held back while something else could come ([Time.WhenAllIsQuiet]). */
    HeldBack,
}

/** Says which event comes at each step of a walk. */
internal fun interface Picks {
    /** The name of the one of [enabled] that comes as step number [at], [NONE] to leave the rest as run elsewhere, or [IMPOSSIBLE]. */
    fun pick(
        at: Int,
        enabled: List<Candidate>,
    ): String

    /** Told what the picked event turned out to reach. */
    fun ran(
        at: Int,
        step: Step,
    ) = Unit

    companion object {
        const val NONE = "\u0000none"
        const val IMPOSSIBLE = "\u0000impossible"
        const val STOP = "\u0000stop"
    }
}

/** The last thing that may happen: whatever may still come never does. */
internal const val NOTHING_MORE = "nothing more of what may come"
internal const val THE_CLOSING = "everything is closed"

/** The most events a world that is given up is let have: more than any small world has, and an end for one that never stops. */
private const val MOST_LEFT = 2_000

/** Makes a world and runs one order in it. */
internal class Walker(
    private val make: World.() -> Unit,
    private val mostSteps: Int,
) {
    fun walk(picks: Picks): Walk {
        val world = World()
        val steps = ArrayList<Step>()
        val differs = ArrayList<Differs>()
        val log = ArrayList<Pair<Int, String>>()
        val since = HashMap<String, Int>()
        val run = Running(world)

        fun over(stopped: Stopped): Walk {
            while (log.size < world.log.size) log += (steps.size - 1) to world.log[log.size]
            return Walk(steps, stopped, differs, log, run.look(), run.timers).also { run.windDown() }
        }
        try {
            world.make()
            run.settle()
            run.assertAlways()
            run.look(differs, -1)
        } catch (e: Throwable) {
            return over(broken(e))
        }
        while (true) {
            val enabled = run.enabled()
            if (enabled.isEmpty()) {
                return try {
                    run.assertTheEnd()
                    over(Stopped.Whole)
                } catch (e: Throwable) {
                    over(broken(e))
                }
            }
            val names = enabled.map { it.name }
            since.keys.retainAll(names.toSet())
            for (name in names) since.getOrPut(name) { steps.size - 1 }
            val next =
                try {
                    picks.pick(steps.size, enabled)
                } catch (e: Broke) {
                    return over(broken(e))
                }
            when (val picked = next) {
                Picks.NONE -> return over(Stopped.SameAsAnother)
                Picks.IMPOSSIBLE -> return over(Stopped.NotPossible)
                Picks.STOP -> return over(Stopped.Whole)
                else -> {
                    if (steps.size == mostSteps) return over(Stopped.TooLong)
                    val event = enabled.first { it.name == picked }
                    world.touched = 0
                    while (log.size < world.log.size) log += (steps.size - 1) to world.log[log.size]
                    val ran =
                        runCatching {
                            event.act()
                            run.settle()
                            run.assertAlways()
                        }
                    val after = if (ran.isSuccess) run.enabled().mapTo(HashSet()) { it.name } else HashSet(names)
                    val foot =
                        Foot(
                            reached = event.on or world.touched,
                            certainty = event.kind,
                            undid = names.filterTo(HashSet()) { it != picked && it !in after },
                        )
                    val step = Step(picked, names, foot, since.getValue(picked), run.together)
                    since.remove(picked)
                    steps += step
                    picks.ran(steps.size - 1, step)
                    while (log.size < world.log.size) log += (steps.size - 1) to world.log[log.size]
                    ran.onFailure { return over(broken(it)) }
                    run.look(differs, steps.size - 1)
                }
            }
        }
    }

    private fun broken(e: Throwable): Stopped.Broken =
        when (e) {
            is Broke -> Stopped.Broken(e.rule, e)
            is ContractViolation -> Stopped.Broken("sans-io rule ${e.rule}", e)
            else -> Stopped.Broken("${e::class.simpleName}", e)
        }
}

/** One world while an order runs in it. */
private class Running(
    private val world: World,
) {
    private var nothingMore = false
    private var closed = false
    var timers = Timers.AmongTheEvents
        private set

    /**
     * Lets what is left come as it does, for an order that stops before its end: the world is given up, and what it holds of memory that others
     * share (a kept slice, a buffer of a pool) has to go back all the same. Nothing is asked of it any more.
     */
    fun windDown() {
        repeat(MOST_LEFT) {
            runCatching {
                val left = enabled()
                if (left.isEmpty()) return
                if (left.first().name == THE_CLOSING) {
                    closed = true
                    for (act in world.closings) act()
                } else {
                    left.first().act()
                }
                settle()
            }
        }
    }

    /** Whom the rules look at together. One fact that several hold may be looked at anywhere, so every event is then looked at with every other. */
    val together: List<Long> get() = world.always.map { it.on } + if (world.facts.isEmpty()) emptyList() else listOf(World.EVERYTHING)

    private val viewsBefore = HashMap<OneFact, List<Pair<String, String>>>()

    fun enabled(): List<Candidate> {
        val all = ArrayList<Candidate>()
        for (source in world.sources) {
            for (event in source.ready()) {
                val on = if (event.on.isEmpty()) World.EVERYTHING else event.on.fold(0L) { mask, party -> mask or party.mask }
                all.add(event.what, EventKind.Comes, on, event.act)
            }
        }
        for (wire in world.wires) {
            if (wire.crossing.isEmpty()) continue
            val what =
                when (wire.crossing.first()) {
                    is Wire.Crossing.Run -> "${wire.to.name} gets what ${wire.from.name} wrote (${wire.arrived + 1})"
                    Wire.Crossing.Reset -> "${wire.to.name} learns that ${wire.from.name} is gone"
                }
            all.add(what, EventKind.Comes, wire.to.mask) { wire.arrive(world) }
        }
        for (index in dueTimers()) {
            val at = world.clock.timersKept()[index]
            all.add("the timer of ${millis(at.raw)} goes off", EventKind.Comes, World.EVERYTHING) { world.clock.fire(index) }
        }
        val now = world.clock.now().raw
        for (link in world.links) {
            val at = link.harness.wakesAt
            if (at <= now) all.add("${link.name} is woken as it asked for", EventKind.Comes, link.mask) { link.harness.wakeIfDue() }
        }
        for (event in world.scripted) {
            if (event.hasCome || (nothingMore && event.certainty == Certainty.MayNeverCome) || !event.whenever()) continue
            val kind =
                when (event.certainty) {
                    Certainty.ComesInTheEnd -> EventKind.Comes
                    Certainty.MayNeverCome -> EventKind.MayCome
                }
            all.add(event.what, kind, event.on) {
                event.hasCome = true
                world.nowEnded(event.ends.sides)
                event.act()
            }
        }
        val next = nextTimer(now)
        if (next <= world.horizon.raw) {
            if (world.time == Time.Anytime || all.none { it.kind == EventKind.Comes }) {
                all.add("time passes to ${millis(next)}", EventKind.Comes, World.EVERYTHING) { world.clock.moveTo(Nanos(next)) }
            } else {
                timers = Timers.HeldBack
            }
        }
        // Also when all of it came: that this one comes last is what tells the search that it could have come earlier.
        if (!nothingMore &&
            world.scripted.any { it.certainty == Certainty.MayNeverCome }
        ) {
            all.add(NOTHING_MORE, EventKind.NothingMoreComes, 0) {
                nothingMore =
                    true
            }
        }
        if (all.isEmpty() && !closed && world.closings.isNotEmpty()) {
            all.add(THE_CLOSING, EventKind.Comes, World.EVERYTHING) {
                closed = true
                assertAnswered()
                world.nowEnded(listOf(Side.Us))
                for (act in world.closings) act()
            }
        }
        return all
    }

    private fun ArrayList<Candidate>.add(
        what: String,
        kind: EventKind,
        on: Long,
        act: () -> Unit,
    ) {
        var name = what
        var twin = 2
        while (any { it.name == name }) name = "$what (${twin++})"
        add(Candidate(name, kind, on, act))
    }

    private fun dueTimers(): List<Int> {
        val now = world.clock.now().raw
        return world.clock
            .timersKept()
            .withIndex()
            .filter { it.value.raw <= now }
            .map { it.index }
    }

    private fun nextTimer(now: Long): Long {
        var next = MachineHarness.NEVER
        for (timer in world.clock.timersKept()) if (timer.raw in (now + 1)..<next) next = timer.raw
        for (link in world.links) if (link.harness.wakesAt in (now + 1)..<next) next = link.harness.wakesAt
        return next
    }

    /** What the event wrote sets out. */
    fun settle() {
        for (wire in world.wires) wire.take()
    }

    fun assertAlways() {
        for (rule in world.always) if (!rule.holds()) throw Broke(rule.words, "after this it no longer holds that ${rule.words}")
    }

    private fun assertAnswered() {
        for (wait in world.waits) {
            if (!wait.isAnswered &&
                wait.began()
            ) {
                throw Broke("every wait is answered", "nothing is left that comes by itself, and \"${wait.what}\" still waits")
            }
        }
    }

    fun assertTheEnd() {
        assertAnswered()
        for (link in world.links) link.harness.assertNothingKept()
        val held = world.memory.live
        if (held != 0) throw Broke("no memory is kept", "$held of ${world.memory.allocations} buffers were never given back")
        for (rule in world.atTheEnd) if (!rule.holds()) throw Broke(rule.words, "in the end it does not hold that ${rule.words}")
    }

    fun look(
        into: MutableList<Differs>,
        step: Int,
    ) {
        for (fact in world.facts) {
            val views = fact.holders.map { (who, reads) -> who to "${reads()}" }
            val before = viewsBefore.put(fact, views)
            if (views == before || views.distinctBy { it.second }.size == 1 || fact.onItsWay()) continue
            val unchanged = views.filter { before != null && it in before }.map { it.first }
            into += Differs(fact.what, unchanged.ifEmpty { views.map { it.first } }, views, step)
        }
    }

    fun look(): String =
        world.links.joinToString("\n") { "${it.name}: ${it.harness.look()}" } + "\ncan come: " + enabled().map { it.name }.sorted()

    private fun millis(nanos: Long): String = if (nanos % MILLI == 0L) "${nanos / MILLI} ms" else "$nanos ns"

    private companion object {
        const val MILLI = 1_000_000L
    }
}
