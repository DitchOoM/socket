package com.ditchoom.io.loop.testkit.script

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import kotlin.jvm.JvmInline

/** One call a loop makes of its system. */
enum class SystemCall {
    /** A wait that may sleep: no end, or one in the future. */
    Wait,

    /** A wait that may not sleep. */
    Look,

    /** A change of what the poller watches, a socket's first watch and its last included. */
    Watch,
    Read,
    Write,

    /** Another thread, or the loop itself, ends the wait. */
    Wake,
}

/** A call as it was made: [bytes] is what it moved, [socket] whose it was ([NOBODY]'s for a wait or a wake), [at] the virtual time after it. */
class Called(
    val call: SystemCall,
    val socket: Int,
    val bytes: Long,
    val at: Nanos,
) {
    override fun toString(): String = "$call($socket, $bytes)@${at.value}"

    companion object {
        const val NOBODY = -1
    }
}

/** How often each call was made: what an operation costs. [emptyReads] are among [reads], [fullWrites] (that moved nothing) among [writes]. */
data class Calls(
    val waits: Int = 0,
    val looks: Int = 0,
    val watches: Int = 0,
    val reads: Int = 0,
    val emptyReads: Int = 0,
    val writes: Int = 0,
    val fullWrites: Int = 0,
    val wakes: Int = 0,
) {
    val all: Int get() = waits + looks + watches + reads + writes + wakes

    override fun toString(): String =
        "Calls(waits = $waits, looks = $looks, watches = $watches, reads = $reads, emptyReads = $emptyReads, writes = $writes, " +
            "fullWrites = $fullWrites, wakes = $wakes)"

    companion object {
        fun of(made: List<Called>): Calls {
            fun count(call: SystemCall) = made.count { it.call == call }
            return Calls(
                waits = count(SystemCall.Wait),
                looks = count(SystemCall.Look),
                watches = count(SystemCall.Watch),
                reads = count(SystemCall.Read),
                emptyReads = made.count { it.call == SystemCall.Read && it.bytes == 0L },
                writes = count(SystemCall.Write),
                fullWrites = made.count { it.call == SystemCall.Write && it.bytes == 0L },
                wakes = count(SystemCall.Wake),
            )
        }
    }
}

/** What the others got while one socket had something to be read and was not read yet. */
data class Others(
    val reads: Int,
    val writes: Int,
    val bytes: Long,
    /** Waits and looks the loop began meanwhile: how many turns went by. */
    val turns: Int,
)

/** How long a socket that had news waited for its turn, in what others got. */
sealed interface Waited {
    val others: Others

    @JvmInline
    value class Served(
        override val others: Others,
    ) : Waited

    /** The script was over and it was not served yet. */
    @JvmInline
    value class NeverServed(
        override val others: Others,
    ) : Waited
}

/** Thrown out of a wait when the script has nothing more for the loop: how a loop with no thread of its own is ended. */
class ScriptOver : RuntimeException("the script is over")

/** Where the script's own steps run, in place of the loop's thread: a loop that asks "is this my thread" must hear no. */
fun interface Elsewhere {
    /** Runs [step] to its end before it returns. */
    fun run(step: () -> Unit)
}

/** What code outside the loop wants to do, one step at a time: the callers a loop woke. */
interface OutsideWork {
    val hasSteps: Boolean

    fun runOne()
}

private object NoOutsideWork : OutsideWork {
    override val hasSteps: Boolean get() = false

    override fun runOne() = Unit
}

/**
 * An operating system that is a script. It holds the sockets, says which are ready, how much a call moves and what fails, and notes every call
 * a loop makes, with the time, which is a number that each call moves on by [nanosACall]. No socket, no sleep, no chance.
 *
 * The test says what happens: [whenIdle] steps run one at a time, each when the loop would sleep and nothing else is ready; [afterCall] acts at one
 * exact place in the loop's work, which is how a test puts news at the worst moment. With no step left the wait's own deadline comes; with no
 * deadline either the script is over, and the wait throws [ScriptOver].
 *
 * One thread at a time: the loop's, or [elsewhere] while the loop's stands in a wait.
 */
class ScriptedSystem(
    val nanosACall: Long = 1_000L,
) {
    var now: Nanos = Nanos(0L)
        private set

    /** Where steps and [outside] work run. */
    var elsewhere: Elsewhere = Elsewhere { it() }

    /** Callers of the loop: their steps run at every wait, as many as [pace] says, and all of them before the loop sleeps. */
    var outside: OutsideWork = NoOutsideWork
    var pace: Pace = Pace.LoopIsFaster

    /** Who gets further while both the loop and its callers have work: two threads do anything between the two. */
    enum class Pace {
        /** One step of the callers, and the loop looks again: every one of them may find it asleep. */
        LoopIsFaster,

        /** The callers go on until each of them waits for the loop. */
        CallersAreFaster,
    }

    private val made = ArrayList<Called>()
    private val sockets = ArrayList<ScriptedSocket>()
    private val idle = ArrayDeque<() -> Unit>()
    private val planned = ArrayList<Planned>()
    private val waits = ArrayList<Asked>()
    private var from = 0
    private var overAt = MOST_CALLS
    private var woken = Woken.No
    private var stage = Stage.Running
    private var news = 0

    private enum class Woken { No, Yes }

    private enum class Stage { Running, Over }

    private class Planned(
        val at: Int,
        val act: () -> Unit,
    )

    private class Asked(
        val socket: Int,
        val from: Int,
        var to: Int = UNSERVED,
    )

    /** Every call since [begin]. */
    val calls: List<Called> get() = made.subList(from, made.size)

    fun count(): Calls = Calls.of(calls)

    /** What came before, making the loop and its sockets, is not counted. */
    fun begin() {
        from = made.size
    }

    fun socket(): ScriptedSocket = ScriptedSocket(this, sockets.size).also { sockets += it }

    /** [step] runs once, when every step before it has run and the loop has nothing to do again. */
    fun whenIdle(step: () -> Unit) {
        idle += step
    }

    /** [act] runs as the [n]th call from [begin] has been made, or when the loop sleeps for good before that. Said after [begin]. */
    fun afterCall(
        n: Int,
        act: () -> Unit,
    ) {
        planned += Planned(from + n, act)
    }

    /** The first wait after [calls] more calls ends the script: for a loop that would never be idle. */
    fun overAfter(calls: Int) {
        overAt = made.size + calls
    }

    /** Time goes by with no call made. */
    fun pass(nanos: Long) {
        now = Nanos(now.value + nanos)
    }

    /** What the others got while [socket] waited, for each time it had news. */
    fun waited(socket: ScriptedSocket): List<Waited> =
        waits.filter { it.socket == socket.id }.map {
            val end = if (it.to == UNSERVED) made.size else it.to
            val others = othersOf(socket.id, made.subList(it.from, end))
            if (it.to == UNSERVED) Waited.NeverServed(others) else Waited.Served(others)
        }

    /** What sockets other than [socket] got in the calls from the [first]th to before the [last]th since [begin]. */
    fun othersBetween(
        socket: ScriptedSocket,
        first: Int,
        last: Int,
    ): Others = othersOf(socket.id, calls.subList(first, last))

    private fun othersOf(
        socket: Int,
        between: List<Called>,
    ): Others {
        val theirs = between.filter { it.socket != socket && it.bytes > 0 }
        return Others(
            reads = theirs.count { it.call == SystemCall.Read },
            writes = theirs.count { it.call == SystemCall.Write },
            bytes = theirs.sumOf { it.bytes },
            turns = between.count { it.call == SystemCall.Wait || it.call == SystemCall.Look },
        )
    }

    // ------------------------------------------------------------------------------------------- what the sockets and pollers tell

    internal fun asked(socket: ScriptedSocket) {
        waits += Asked(socket.id, made.size)
    }

    internal fun served(socket: ScriptedSocket) {
        for (i in waits.indices.reversed()) {
            if (waits[i].socket != socket.id) continue
            if (waits[i].to == UNSERVED) waits[i].to = made.size
            return
        }
    }

    /** The next place in the order of news, for a poller that reports what came first, first. */
    internal fun stamp(): Int = ++news

    /** Notes one call. */
    fun called(
        call: SystemCall,
        socket: Int = Called.NOBODY,
        bytes: Long = 0L,
    ) {
        // What a loop does as it ends is not what an operation costs.
        if (stage == Stage.Over) return
        now = Nanos(now.value + nanosACall)
        made += Called(call, socket, bytes, now)
        var i = 0
        while (i < planned.size) {
            if (planned[i].at == made.size) planned.removeAt(i).act() else i++
        }
    }

    /** Any thread's wake. */
    fun wake() {
        woken = Woken.Yes
        called(SystemCall.Wake)
    }

    /** How a wait ended. */
    enum class Ended { Ready, Woken, Deadline }

    /**
     * One wait of a poller, until [until], from now: [ready] answers whether something it watches is ready, and is asked again after
     * everything that happened meanwhile.
     */
    fun wait(
        until: NextDue,
        ready: () -> Boolean,
    ): Ended {
        if (made.size >= overAt) over()
        val end = until.fold(none = { FOREVER }, due = { it })
        called(if (end > now.value) SystemCall.Wait else SystemCall.Look)
        if (outside.hasSteps) elsewhere.run(::outsideSteps)
        while (true) {
            val wasWoken = woken
            woken = Woken.No
            if (ready()) return Ended.Ready
            if (wasWoken == Woken.Yes) return Ended.Woken
            if (end <= now.value) return Ended.Deadline
            if (made.size >= overAt) over()
            when {
                outside.hasSteps -> elsewhere.run(::outsideSteps)
                idle.isNotEmpty() -> elsewhere.run(idle.removeFirst())
                planned.isNotEmpty() -> elsewhere.run(planned.removeAt(planned.indices.minBy { planned[it].at }).act)
                end != FOREVER -> now = Nanos(end)
                else -> over()
            }
        }
    }

    private fun outsideSteps() {
        outside.runOne()
        if (pace == Pace.CallersAreFaster) while (outside.hasSteps && made.size < overAt) outside.runOne()
    }

    private fun over(): Nothing {
        stage = Stage.Over
        throw ScriptOver()
    }

    private companion object {
        const val UNSERVED = -1
        const val FOREVER = Long.MAX_VALUE

        /** A loop that never sleeps where the script says nothing about it ends as well. */
        const val MOST_CALLS = 1_000_000
    }
}
