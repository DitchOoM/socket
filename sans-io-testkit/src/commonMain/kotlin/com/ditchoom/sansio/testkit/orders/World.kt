package com.ditchoom.sansio.testkit.orders

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.LinkSeen
import com.ditchoom.sansio.testkit.LiveBuffers
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock

/**
 * One small world whose events [everyOrder] runs in every order: machines on scripted links, a clock, what the app, the peer and the system
 * may do, and what must hold. It is made anew for every order, by the block given to [everyOrder], so everything the block uses is made in it.
 *
 * What can come next, in a world:
 * - [comes]: something that comes in the end, whenever that is (an answer the peer owes);
 * - [may]: something that may come, once, or never (an app's call, a cancel, a report of the system, an end from either side);
 * - the bytes on their way between two [joined] links;
 * - a timer that is due, and time passing to the next one ([time]);
 * - whatever an [EventSource] has ready, as the turns of coroutines (`turns()` of `:io-testkit`).
 *
 * That nothing more comes of what may come is an event too, so a wait that only a [may] would answer is found.
 *
 * What must hold: [always] after every event, [inTheEnd] when nothing is left, one answer for each of [awaits], and, without being asked:
 * nothing of [memory] and no kept slice of a link is held in the end, every rule of [MachineHarness], and no answer names a side as the one
 * that ended it when that side ended nothing. [oneFact] asks that the parts of the code agree.
 *
 * Confined to the test's thread.
 */
@ExperimentalSansIoApi
public class World internal constructor() {
    /** The world's time: starts at zero and moves only as an event. */
    public val clock: VirtualClock = VirtualClock()

    /** Memory that has to be back in the end: give it where the code under test takes its buffers. */
    public val memory: LiveBuffers = LiveBuffers()

    /** When time passes. [Time.Anytime] unless set. */
    public var time: Time = Time.Anytime

    /** Timers after this are not waited for: a keep-alive has no last one. Two minutes unless set. */
    public var horizon: Nanos = Nanos(TWO_MINUTES)

    internal val links = ArrayList<WorldLink>()
    internal val scripted = ArrayList<Scripted>()
    internal val sources = ArrayList<EventSource>()
    internal val always = ArrayList<Rule>()
    internal val atTheEnd = ArrayList<Rule>()
    internal val closings = ArrayList<() -> Unit>()
    internal val waits = ArrayList<Awaited>()
    internal val facts = ArrayList<OneFact>()
    internal val wires = ArrayList<Wire>()
    internal val log = ArrayList<String>()
    private var parties = 0

    /** Which sides ended something that is no link's, so far. */
    private val ended = HashSet<Side>()

    /** The parties the event under way reached, as far as the world saw it. */
    internal var touched = 0L

    internal fun bit(): Long {
        check(parties < MOST_PARTIES) { "more than $MOST_PARTIES parties in one world" }
        return 1L shl parties++
    }

    /** [machine] on a scripted link of its own, named [name] in what a failure prints. It has [room] to write. */
    public fun link(
        name: String,
        machine: Machine,
        room: Int = Int.MAX_VALUE,
    ): WorldLink = link(name, MachineHarness(machine, clock, LINK_BOUND, LINK_BOUND).also { it.room(room) })

    /** [harness], a link that something else made on [clock] (a `VirtualTransport`), named [name]: its timers and its end are the world's from now. */
    public fun link(
        name: String,
        harness: MachineHarness,
    ): WorldLink = WorldLink(name, harness, this).also { links += it }

    /** Somebody events may reach who is no [link], named [name]. */
    public fun party(name: String): Party = Party.Named(name, bit())

    /** What [a] writes reaches [b], and the other way, in order: each run written by one event is one event, its arrival. An abrupt end arrives behind what was written. */
    public fun joined(
        a: WorldLink,
        b: WorldLink,
    ) {
        wires += Wire(a, b)
        wires += Wire(b, a)
    }

    /**
     * [what] may happen, once, as soon as [whenever] holds, or never. [on] names everything it reaches, reads or changes, [whenever] included;
     * with nobody named it is taken to reach everything, which hides no order and saves none. [ends] is the side that ends something with it.
     */
    public fun may(
        what: String,
        vararg on: Party,
        whenever: () -> Boolean = { true },
        ends: Ends = Ends.Nothing,
        act: () -> Unit,
    ) {
        scripted += Scripted(what, maskOf(on), Certainty.MayNeverCome, whenever, ends, act)
    }

    /** As [may], for what comes in the end, whenever that is. */
    public fun comes(
        what: String,
        vararg on: Party,
        whenever: () -> Boolean = { true },
        ends: Ends = Ends.Nothing,
        act: () -> Unit,
    ) {
        scripted += Scripted(what, maskOf(on), Certainty.ComesInTheEnd, whenever, ends, act)
    }

    /** Events that somebody else has ready ([EventSource]). */
    public fun events(from: EventSource) {
        sources += from
    }

    /** [holds] is true after every event. [on] names the parties it looks at together: their events are then run in every order; all, with nobody named. */
    public fun always(
        rule: String,
        vararg on: Party,
        holds: () -> Boolean,
    ) {
        always += Rule(rule, maskOf(on), holds)
    }

    /** What an app does last, once nothing else can happen: closing what it opened. What that leads to is run in every order too. */
    public fun lastly(act: () -> Unit) {
        closings += act
    }

    /** [holds] is true when nothing is left to happen, after [lastly]. */
    public fun inTheEnd(
        rule: String,
        holds: () -> Boolean,
    ) {
        atTheEnd += Rule(rule, EVERYTHING, holds)
    }

    /**
     * A wait of the app named [what], that must be answered exactly once, if it [began]. A side that ended anything in this world may be named
     * by its answer.
     */
    public fun awaits(
        what: String,
        began: () -> Boolean = { true },
    ): Awaited = Awaited(what, this, began) { links }.also { waits += it }

    /** As [awaits], of somebody at [at]: its answer may name a side only for what ended there. The world of two [joined] links has two peers. */
    public fun awaits(
        what: String,
        at: WorldLink,
        began: () -> Boolean = { true },
    ): Awaited = Awaited(what, this, began) { listOf(at) }.also { waits += it }

    /**
     * [what] is one fact that several parts of our own code hold: [holders] says how each reads it. Where two of them differ after an event,
     * one holds a stale copy, and [OrdersRun.disagreements] names it, also when all ends well. No fault while [onItsWay] holds: news that is
     * still travelling from outside the process, from the peer, the system or the network, has not reached everybody yet. News that only waits
     * for a turn of our own code is not on its way in that sense.
     */
    public fun oneFact(
        what: String,
        onItsWay: () -> Boolean = { false },
        holders: FactHolders.() -> Unit,
    ) {
        facts += OneFact(what, onItsWay, FactHolders().apply(holders).all)
    }

    /** A line for what a failure prints of this order. */
    public fun note(line: String) {
        log += line
    }

    internal fun nowEnded(sides: List<Side>) {
        if (sides.isEmpty()) return
        ended += sides
        touched = touched or ENDS
    }

    internal fun hasEnded(
        side: Side,
        at: List<WorldLink>,
    ): Boolean {
        touched = touched or ENDS
        return side in ended || at.any { side in it.ended }
    }

    private fun maskOf(on: Array<out Party>): Long = if (on.isEmpty()) EVERYTHING else on.fold(0L) { mask, party -> mask or party.mask }

    internal companion object {
        /** An event that may reach anybody. */
        const val EVERYTHING: Long = -1L

        /** Who ended something: read by every answer that names a side. */
        const val ENDS: Long = 1L shl 62
        private const val MOST_PARTIES = 62
        private const val LINK_BOUND = 64 * 1024
        private const val TWO_MINUTES = 120_000_000_000L
    }
}

/** Somebody the events of a [World] reach. */
@ExperimentalSansIoApi
public sealed class Party(
    /** Its name in what a failure prints. */
    public val name: String,
    internal val mask: Long,
) {
    internal class Named(
        name: String,
        mask: Long,
    ) : Party(name, mask)

    override fun toString(): String = name
}

/** A machine on its scripted [harness], in a [World]. */
@ExperimentalSansIoApi
public class WorldLink internal constructor(
    name: String,
    /** The link itself: bytes, room and ends for the machine. */
    public val harness: MachineHarness,
    private val world: World,
) : Party(name, world.bit()) {
    /** Which sides of this link ended something so far. */
    internal val ended = HashSet<Side>()

    init {
        harness.seen =
            object : LinkSeen {
                override fun turned() {
                    world.touched = world.touched or mask
                }

                override fun ended(end: Failure) {
                    when (end) {
                        is End.ByPeer -> nowEnded(Side.Peer)
                        is End.ByUs -> nowEnded(Side.Us)
                        else -> Unit
                    }
                }
            }
    }

    internal fun nowEnded(side: Side) {
        ended += side
        world.touched = world.touched or mask or World.ENDS
    }
}

/** A side of a connection. */
internal enum class Side { Us, Peer }

/** Which side an event of a [World] ends something for. A link of the world that ends says so by itself. */
@ExperimentalSansIoApi
public enum class Ends(
    internal val sides: List<Side>,
) {
    Nothing(emptyList()),

    /** Our side closes, cancels or resets. */
    OnOurSide(listOf(Side.Us)),

    /** The peer finishes, closes or resets. */
    OnThePeersSide(listOf(Side.Peer)),
}

/** When time passes in a [World]. */
@ExperimentalSansIoApi
public enum class Time {
    /** To the next timer whenever, also while bytes are on their way and turns wait: what a slow network or a busy machine shows. */
    Anytime,

    /** Only when nothing else that comes can happen: no timer before a delivery. The orders left out are counted as left out ([OrdersRun]). */
    WhenAllIsQuiet,
}

/** An app's wait, from [World.awaits]. Whoever waits says how it was answered; twice is a fault at once, and never is one in the end. */
@ExperimentalSansIoApi
public class Awaited internal constructor(
    /** What is waited for. */
    public val what: String,
    private val world: World,
    internal val began: () -> Boolean,
    private val at: () -> List<WorldLink>,
) {
    internal sealed interface Answer {
        object None : Answer

        class Is(
            val words: String,
        ) : Answer
    }

    internal var answer: Answer = Answer.None

    /** Whether it was answered. */
    public val isAnswered: Boolean get() = answer !== Answer.None

    /** Answered with [value]. */
    public fun answered(value: Any) {
        val before = answer
        if (before is Answer.Is) throw Broke(ANSWERED_TWICE, "\"$what\" was answered twice: ${before.words}, then $value")
        answer = Answer.Is("$value")
        world.note("\"$what\" is answered: $value")
    }

    /** Answered with a failure. One that names a side as who ended it is a fault when that side ended nothing so far. */
    public fun failed(why: Failure) {
        answered(why)
        val named =
            when (why) {
                is End.ByUs -> Side.Us
                is End.ByPeer -> Side.Peer
                is End.Threw -> throw Broke("nothing of ours throws", "\"$what\" ended with $why", why.cause)
                else -> return
            }
        if (!world.hasEnded(named, at())) {
            val who = if (named == Side.Us) "this side" else "the peer"
            throw Broke(WRONG_SIDE, "\"$what\" was told that $who ended it ($why), and $who had ended nothing")
        }
    }

    internal companion object {
        const val ANSWERED_TWICE = "every wait is answered once"
        const val WRONG_SIDE = "no end names the wrong side"
    }
}

/** Who holds a fact, and how each reads it: the block of [World.oneFact]. */
@ExperimentalSansIoApi
public class FactHolders internal constructor() {
    internal val all = ArrayList<Pair<String, () -> Any>>()

    /** [who] holds the fact and [reads] it so. */
    public fun holder(
        who: String,
        reads: () -> Any,
    ) {
        all += who to reads
    }
}

/** Somebody who has events ready for a [World]: a queue of work, a fake network. */
@ExperimentalSansIoApi
public fun interface EventSource {
    /** What can come next, the one that would come first by itself first. A name means the same event in every order that reaches it. */
    public fun ready(): List<ReadyEvent>
}

/** One event of an [EventSource]: [what] it is, whom it reaches ([on]; everybody when empty), and [act], which makes it happen. It comes in the end. */
@ExperimentalSansIoApi
public class ReadyEvent(
    /** Its name, unlike that of any other event that is ready with it. */
    public val what: String,
    /** Everybody it reaches. */
    public val on: List<Party>,
    /** Makes it happen. */
    public val act: () -> Unit,
) {
    /** An event that may reach everybody. */
    public constructor(what: String, act: () -> Unit) : this(what, emptyList(), act)
}

internal enum class Certainty { ComesInTheEnd, MayNeverCome }

internal class Rule(
    val words: String,
    val on: Long,
    val holds: () -> Boolean,
)

internal class Scripted(
    val what: String,
    val on: Long,
    val certainty: Certainty,
    val whenever: () -> Boolean,
    val ends: Ends,
    val act: () -> Unit,
) {
    var hasCome = false
}

internal class OneFact(
    val what: String,
    val onItsWay: () -> Boolean,
    val holders: List<Pair<String, () -> Any>>,
)

/** What one link writes, on its way to the other. */
internal class Wire(
    val from: WorldLink,
    val to: WorldLink,
) {
    sealed interface Crossing {
        class Run(
            val bytes: ReadBuffer,
            val mark: Mark,
        ) : Crossing

        object Reset : Crossing
    }

    val crossing = ArrayDeque<Crossing>()
    var arrived = 0
    private var over = false

    /** Takes what [from] wrote by the event that just ran. */
    fun take() {
        if (over) return
        val h = from.harness
        if (h.hasOutput) {
            val (bytes, mark) = h.takeRun()
            crossing.addLast(Crossing.Run(bytes, mark))
            if (mark == Mark.Finished) over = true
        }
        if (h.isEnded && !over) {
            over = true
            crossing.addLast(Crossing.Reset)
        }
    }

    fun arrive(world: World) {
        val next = crossing.removeFirst()
        arrived++
        // What arrives at a link that is gone meets nobody, and so does what comes behind the peer's own end.
        world.touched = world.touched or to.mask
        if (to.harness.isEnded) return
        when (next) {
            is Crossing.Run -> {
                if (next.mark == Mark.Finished) to.nowEnded(Side.Peer)
                to.harness.feed(next.bytes, next.mark)
            }
            Crossing.Reset -> to.harness.end(End.PeerReset(EndCode.None))
        }
    }
}

/** A rule that did not hold: [rule] is which, the message says where. */
internal class Broke : AssertionError {
    val rule: String

    constructor(rule: String, message: String) : super(message) {
        this.rule = rule
    }

    constructor(rule: String, message: String, cause: Throwable) : super(message, cause) {
        this.rule = rule
    }
}
