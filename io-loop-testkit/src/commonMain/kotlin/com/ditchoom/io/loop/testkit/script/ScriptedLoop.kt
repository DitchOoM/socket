@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.io.loop.testkit.script

/** What a connection of a [ScriptedLoop] does with what comes. */
enum class Conduct {
    /** Answers each message of [ScriptedLoop.MESSAGE] bytes with as many. */
    Answers,

    /** As [Answers], and a timer far away is set again at each message. */
    AnswersAndSetsATimer,

    /** Takes what comes and says nothing. */
    Takes,
}

/**
 * A production loop over a [ScriptedSystem], as [LoopScriptContract] drives it: connections of the protocol the loop serves, work from outside,
 * and timers. A loop that takes the place of another passes the same contract with its own numbers.
 */
interface ScriptedLoop {
    val system: ScriptedSystem

    /** A new connection that [conduct]s itself so, served by the loop when it first runs. */
    fun connection(conduct: Conduct): ScriptedSocket

    /** As from another thread: [work] runs on the loop. */
    fun post(work: () -> Unit)

    /** As from another thread: [fired] runs on the loop [nanos] from now. */
    fun after(
        nanos: Long,
        fired: () -> Unit,
    )

    /** Runs the loop until the script is over. */
    fun run()

    companion object {
        const val MESSAGE = 64L
    }
}

/** What [LoopScenarios.ROUNDS] of each operation cost a loop, and what others get while one waits. Held by [LoopScriptContract]. */
data class LoopNumbers(
    /** One message of 64 bytes and its answer. */
    val echo: Calls,
    /** The same, with a timer that is set again at each message. */
    val echoWithTimer: Calls,
    /** 32 messages that are there at once, and their answers. */
    val burst: Calls,
    /** A wake that finds nothing to read. */
    val spurious: Calls,
    /** Work handed to a loop that sleeps. */
    val post: Calls,
    /** The most others get from the moment a connection has news until it is read, beside one that sends without end. */
    val besideAFlood: Others,
    /** The same, beside one that sends without end and is answered. */
    val besideAnAnsweredFlood: Others,
    /** The same, where work that hands itself in again is there without end. */
    val besideEndlessWork: Others,
    /** What others get after a timer's time until it fires, beside one that sends without end. */
    val timerBesideAFlood: Others,
)

/** The scenarios, each on loops made anew by [make]. */
class LoopScenarios(
    private val make: () -> ScriptedLoop,
) {
    /** What [ROUNDS] of [act] cost in the steady state, after a few that warm the connection up. Each is over when the loop sleeps again. */
    private fun rounds(
        idle: Int = 0,
        conduct: Conduct = Conduct.Answers,
        act: ScriptedLoop.(ScriptedSocket) -> Unit,
    ): Calls {
        val loop = make()
        val busy = loop.connection(conduct)
        repeat(idle) { val _ = loop.connection(conduct) }
        val system = loop.system
        repeat(WARM_UP) { system.whenIdle { loop.act(busy) } }
        system.whenIdle {
            system.begin()
            loop.act(busy)
        }
        repeat(ROUNDS - 1) { system.whenIdle { loop.act(busy) } }
        // The wait that ends the last round is the one the loop is in when the script is over; no timer of the rounds comes after it.
        system.whenIdle { system.overAfter(0) }
        loop.run()
        return system.count()
    }

    fun echo(idle: Int = 0): Calls = rounds(idle) { it.arrive(ScriptedLoop.MESSAGE) }

    fun echoWithTimer(): Calls = rounds(conduct = Conduct.AnswersAndSetsATimer) { it.arrive(ScriptedLoop.MESSAGE) }

    fun burst(): Calls = rounds { it.arrive(ScriptedLoop.MESSAGE * BURST) }

    fun spurious(): Calls = rounds { it.wakeForNothing() }

    fun post(works: Int = 1): Calls = rounds { repeat(works) { post { } } }

    /** What a loop with [connections] and nothing to do asks of its system from its first sleep on. */
    fun idle(connections: Int): Calls {
        val loop = make()
        repeat(connections) { val _ = loop.connection(Conduct.Answers) }
        loop.system.whenIdle { loop.system.begin() }
        loop.run()
        return loop.system.count()
    }

    /** One connection among [quiet] has news as the [at]th call of the service of a flood is made, which [conduct]s itself so. */
    private fun newsBesideAFlood(
        quiet: Int,
        at: Int,
        conduct: Conduct,
        patience: Int,
    ): Waited {
        val loop = make()
        val flood = loop.connection(conduct)
        val others = List(quiet) { loop.connection(Conduct.Answers) }
        val system = loop.system
        system.whenIdle {
            system.begin()
            // A read of messages that are answered brings one batch of them.
            if (conduct == Conduct.Answers) flood.mostPerRead = ScriptedLoop.MESSAGE * BATCH
            flood.flood()
            system.afterCall(at) { others.last().arrive(ScriptedLoop.MESSAGE) }
            system.overAfter(at + patience)
        }
        loop.run()
        return system.waited(others.last()).single()
    }

    /**
     * The worst moment for the news is looked for with one quiet connection, at each of the [longestTurn] calls that one turn of the flood takes at
     * the most, and then tried among [quiet].
     */
    fun besideAFlood(
        quiet: Int,
        longestTurn: Int,
        conduct: Conduct = Conduct.Takes,
    ): Waited {
        val patience = longestTurn * TURNS_OF_PATIENCE
        val worst = (1..longestTurn).maxWith(compareBy { newsBesideAFlood(1, it, conduct, patience).others.bytes })
        return newsBesideAFlood(quiet, worst, conduct, patience)
    }

    fun besideEndlessWork(): Waited {
        val loop = make()
        val one = loop.connection(Conduct.Answers)
        val system = loop.system

        // Each work is noted as a call that moves a byte for somebody else: what is counted is how much of it runs. It ends at last, for a loop that
        // looks at nothing while there is work.
        var ran = 0

        fun again() {
            loop.post {
                system.called(SystemCall.Write, bytes = 1)
                if (++ran < WORK_FIRST * TURNS_OF_PATIENCE) again()
            }
        }
        system.whenIdle {
            system.begin()
            again()
            system.afterCall(WORK_FIRST) { one.arrive(ScriptedLoop.MESSAGE) }
            system.overAfter(WORK_FIRST * TURNS_OF_PATIENCE)
        }
        loop.run()
        // Served only once the work had ended is not served beside it.
        val waited = system.waited(one).single()
        val served = waited is Waited.Served && waited.others.writes < WORK_FIRST * (TURNS_OF_PATIENCE - 1)
        return if (served) waited else Waited.NeverServed(waited.others)
    }

    /** A timer whose time comes as the [at]th call is made beside a flood. */
    private fun timerBesideAFlood(
        at: Int,
        patience: Int,
    ): Waited {
        val loop = make()
        val flood = loop.connection(Conduct.Takes)
        val nobody = loop.connection(Conduct.Answers)
        val system = loop.system
        var fired = UNFIRED
        system.whenIdle {
            system.begin()
            flood.flood()
            system.afterCall(WARM_FLOOD) { loop.after(at * system.nanosACall) { fired = system.calls.size } }
            system.overAfter(patience)
        }
        loop.run()
        val due = WARM_FLOOD + at
        if (fired == UNFIRED) return Waited.NeverServed(system.othersBetween(nobody, due, system.calls.size))
        return Waited.Served(system.othersBetween(nobody, minOf(due, fired), fired))
    }

    fun timerBesideAFlood(longestTurn: Int): Waited =
        (1..longestTurn).map { timerBesideAFlood(it, longestTurn * TURNS_OF_PATIENCE) }.maxWith(compareBy { it.others.reads })

    /**
     * A message, work from outside and a timer, each at every place among the loop's calls after a first message woke it, every one of the three
     * against every place of the others: what was not served. A loop that loses news in some order says so here.
     */
    fun lostNews(): List<String> {
        val lost = ArrayList<String>()
        for (message in 1..PLACES) {
            for (work in 1..PLACES) {
                for (timer in 1..PLACES) {
                    val missed = missedWith(message, work, timer)
                    if (missed.isNotEmpty()) lost += "message at $message, work at $work, timer at $timer: $missed"
                }
            }
        }
        return lost
    }

    private fun missedWith(
        message: Int,
        work: Int,
        timer: Int,
    ): List<String> {
        val loop = make()
        val first = loop.connection(Conduct.Answers)
        val second = loop.connection(Conduct.Answers)
        val system = loop.system
        var worked = 0
        var fired = 0
        system.whenIdle {
            system.begin()
            system.afterCall(message) { second.arrive(ScriptedLoop.MESSAGE) }
            system.afterCall(work) { loop.post { worked++ } }
            system.afterCall(timer) { loop.after(system.nanosACall) { fired++ } }
            first.arrive(ScriptedLoop.MESSAGE)
        }
        loop.run()
        return buildList {
            if (first.written != ScriptedLoop.MESSAGE) add("the first message was answered with ${first.written} bytes")
            if (second.written != ScriptedLoop.MESSAGE) add("the message was answered with ${second.written} bytes")
            if (worked != 1) add("the work ran $worked times")
            if (fired != 1) add("the timer fired $fired times")
        }
    }

    companion object {
        const val BURST = 32
        private const val BATCH = 64

        /** So many of the longest turns go by before a socket that was not served is taken to starve. */
        private const val TURNS_OF_PATIENCE = 5
        const val ROUNDS = 10
        private const val WARM_UP = 3

        /** More calls than a loop makes for one message, so that the last places are in its sleep. */
        private const val PLACES = 6
        private const val WARM_FLOOD = 10
        private const val WORK_FIRST = 10
        private const val UNFIRED = -1
    }
}
