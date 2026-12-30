@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Builds the session's machine for each link, and says how the session ended a link, in the protocol's codes. Both
 * run on the lane and are pure: no I/O, no user code.
 *
 * A protocol author or a test kit on top of this library implements this interface (a protocol's machines), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public interface MachineFactory {
    /** The protocol machine for [link], built from the protocol's own session state when the link first reaches it. */
    public fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine

    /**
     * How the session ended the link that ended with [end] (what the protocol machine got in `onEnd`, or the link's own
     * end when the link never reached it). `End.Lost`, `End.Overrun` and every failure to make a link pass through as they
     * are; the machine's own record (a DISCONNECT reason, a close code, a violation) decides the rest.
     */
    public fun verdict(end: Failure): Failure

    /** What the windows of the session's flows bring that nobody has read, for the transport that holds it. Read once for each link. */
    @InternalSansIoApi
    public val unread: Unread get() = Unread.Unsaid

    /** Where the session's operations are kept beyond the process: told the end of every pass of the lane. Read once, when it runs. */
    public val store: SessionStore get() = SessionStore.None

    /**
     * What the session runs on: [to], or [to] with what the protocol does around a link (one that says a last word on a link the
     * session has left). [Session.runOn] asks it, once, so a live session and the replay of its recording run the same: a protocol
     * wraps its transport here and nowhere else.
     */
    public fun transport(to: Transport): Transport = to
}

/** The answer to [Session.submit]. An open set. */
@ExperimentalSansIoApi
@JvmInline
public value class Submit private constructor(
    public val raw: Int,
) {
    override fun toString(): String = if (this == Queued) "Submit.Queued" else "Submit.Gone"

    public companion object {
        /** Queued for the lane, which was woken. */
        public val Queued: Submit = Submit(0)

        /** Nothing queued: the place was already submitted, abandoned, or ended with the session. */
        public val Gone: Submit = Submit(1)
    }
}

/** The machine settled [seq], whose operation never ran: a place is settled only after its `run`. */
@ExperimentalSansIoApi
public class PlaceNotRun(
    public val seq: Seq,
) : IllegalStateException()

/** A pump called the session's machine with no link open: [Driven.opened] comes first, `onEnd` once, last. */
@ExperimentalSansIoApi
public class LinkNotOpen : IllegalStateException()

/** [Session.runOn] was called while it was already running. A session runs on one transport at a time. */
@ExperimentalSansIoApi
public class SessionAlreadyRunning : IllegalStateException()

/**
 * The pure core of one protocol session: its machine stack, inbox, in-flight table, limits and reconnect plan. No I/O.
 *
 * Callers (any thread, never blocked) [reserve] a place for an [Op], [submit] it and maybe [abandon] it; the lane runs
 * it, and the machine [settle]s it. Whoever runs the session calls [runOn]: dial, pump, wait out the reconnect plan,
 * dial again, until the plan gives up or [close] was called.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public class Session internal constructor(
    private val machines: MachineFactory,
    /** The federal limits; [Limits.maxInFlightOps] bounds the places. */
    public val limits: Limits,
    private val reconnect: Reconnect,
    watch: Watch,
    private val states: SessionStateSink,
    pause: Interleave,
    private val source: RandomSource = SystemRandomSource,
    passing: OfflinePasses = OfflinePasses.AsNeeded,
) {
    public constructor(
        machines: MachineFactory,
        limits: Limits,
        reconnect: Reconnect,
    ) : this(machines, limits, reconnect, Watch.Off, SessionStateSink.None, Interleave.None)

    /**
     * As the other constructor, and [observer] sees every lifecycle change as [SessionChanged], delivered by a job
     * [drains] starts (never on the lane). `sans-io-call`'s `Session(…, observer)` passes the coroutine runtime's.
     */
    public constructor(
        machines: MachineFactory,
        limits: Limits,
        reconnect: Reconnect,
        observer: Observer,
        drains: DrainStart,
    ) : this(machines, limits, reconnect, Watch.of(observer, drains), SessionStateSink.None, Interleave.None)

    /**
     * As the observing constructor, and [states] is told each state at the transition itself, on the lane, before the
     * observer is offered it: what `states` holds is never behind the session. `sans-io-call`'s `SessionStates`.
     */
    public constructor(
        machines: MachineFactory,
        limits: Limits,
        reconnect: Reconnect,
        observer: Observer,
        drains: DrainStart,
        states: SessionStateSink,
    ) : this(machines, limits, reconnect, Watch.of(observer, drains), states, Interleave.None)

    /**
     * As the constructor with [states], keeping its inputs in [replaying] from this moment: the calls made before [runOn] are kept too, so
     * none is lost. [Replaying.Off] keeps nothing.
     */
    public constructor(
        machines: MachineFactory,
        limits: Limits,
        reconnect: Reconnect,
        observer: Observer,
        drains: DrainStart,
        states: SessionStateSink,
        replaying: Replaying,
    ) : this(machines, limits, reconnect, Watch.of(observer, drains), states, Interleave.None) {
        if (replaying is Replaying.On) replay = Keeping(replaying, named(replaying))
    }

    /**
     * A session of [session] that keeps its inputs in [replaying] from this moment: the calls made before [runOn] are kept
     * too, so none is lost. [Replaying.Off] keeps nothing.
     */
    public constructor(session: ProtocolSession, replaying: Replaying) :
        this(session, session.limits, session.reconnect, Watch.Off, SessionStateSink.None, Interleave.None) {
        if (replaying is Replaying.On) replay = Keeping(replaying, named(replaying))
    }

    /**
     * A session of [session] that keeps its inputs in [replaying] and draws its random values from [random], not the platform's: a
     * replay gives the machine the values the recording holds. Nothing else should: a machine that draws its keys and masks from
     * a source its caller chose is not secure. Its offline passes run where the recording has one ([replayOfflinePass]), never by themselves.
     */
    @ReplaysRandomness
    public constructor(session: ProtocolSession, replaying: Replaying, random: RandomSource) :
        this(
            session,
            session.limits,
            session.reconnect,
            Watch.Off,
            SessionStateSink.None,
            Interleave.None,
            random,
            OfflinePasses.AsRecorded,
        ) {
        if (replaying is Replaying.On) replay = Keeping(replaying, named(replaying))
    }

    /** Where this session's facts go; made as the transport it runs on says ([Transport.disclosure]). */
    @Volatile
    private var watching: Watch = watch

    /** Where the facts of the transport's config go ([Transport.watch]): what `observe` asked for, [Watch.Off] until [runOn]. */
    @Volatile
    private var observing: Watch = Watch.Off

    /** The passes of this session's lane: its facts carry the number of the pass that made them. */
    internal val passes = PassCounter()

    /** The transfers that moved in the lane's pass now running: their callbacks are told when the pass ends ([topFlush], [topEnd]). */
    private val transfers = TransferBoard()

    /**
     * A meter for one transfer (an upload, a download) of a call on this session. The lane that moves the bytes writes it; its
     * [TransferMeter.progress] is what the app reads and sets a callback on, which this session calls at the end of a pass.
     */
    @InternalSansIoApi
    public fun transfer(): TransferMeter = transfers.meter()

    /** What keeps this session's replay inputs: [ReplayLane.Off] until [runOn] finds its transport replays. */
    @Volatile
    private var replay: ReplayLane = ReplayLane.Off

    /** The number this session's events name it by. */
    internal val serial = SessionNumbers.fetchAndIncrement()

    /**
     * What this session's facts name it by. Until it keeps its inputs in a recording it is `session#` and the process-wide [serial]; once
     * it does, it is the number that recording gave it (`session#1` for the first), so the same app run records the same file whatever
     * sessions ran before it.
     */
    @Volatile
    private var naming: Naming = Naming.ByProcess(Where.Session("session#$serial"))

    internal val at: Where.Session get() = naming.at

    /** The name of this session in [kept]'s recorder: given once for each recorder, and the same one when asked again. */
    private fun named(kept: Replaying.On): Where.Session {
        val now = naming
        if (now is Naming.InRecorder && now.recorder === kept.recorder) return now.at
        val next = Naming.InRecorder(kept.recorder, Where.Session("session#${kept.recorder.nextSession()}"))
        naming = next
        return next.at
    }

    internal val table: InFlightTable = InFlightTable(limits.maxInFlightOps, pause, ::ahead, limits.maxQueuedSendBytes.inWholeBytes)

    private val life = AtomicReference<Life>(Life.Running)
    private val runs = AtomicInt(0)

    @Volatile
    private var wakeNow: LaneWake = Quiet

    /** The lane while no link is up. */
    private val offline = OfflineLane(table, passing) { now, taking -> offlinePass(now, taking) }

    /** What the transport tells this session while it waits to dial again. */
    private val redial = Redial()

    /** Runs the pump's next turn on the current link; between links an offline pass ([Op.offline]). */
    public val laneWake: LaneWake = SessionWake(this, LaneWake { wakeNow.wake() })

    /** The wake the pump of the current link opened this session with, whatever more that one can do; the session's own while there is none. */
    @InternalSansIoApi
    public val pumpWake: LaneWake get() = wakeNow

    /**
     * The random values a machine of this session needs: the platform's secure source. When the session keeps its replay inputs
     * each value drawn is kept ([RandomUsed]); in a replay the values are the recorded ones. Any thread.
     */
    public val random: RandomSource =
        object : RandomSource {
            override fun nextInt(): Int = replay.nextInt(source)

            override fun fill(buffer: WriteBuffer) = replay.fill(source, buffer)
        }

    /** Whether this session keeps its replay inputs, so the content a call uploads is to be kept ([uploadCopy], [uploadSent], [uploadEnded]). */
    public val recordsUploads: Boolean get() = replay !== ReplayLane.Off

    /**
     * A copy of the bytes of [piece] for [uploadSent], made before the connection is offered the piece, which it may close at
     * once. Give it to [uploadSent] when the connection took the piece, and to [uploadDropped] when it did not. Only while
     * [recordsUploads].
     */
    public fun uploadCopy(piece: ByteSegments): ByteSegments = replay.uploadCopy(piece)

    /** The connection took the piece of the content that the call at [seq] uploads, which [copy] copies; the recording owns [copy] now. */
    public fun uploadSent(
        seq: Seq,
        copy: ByteSegments,
    ): Unit = replay.uploadSent(seq.raw, copy)

    /** The connection did not take the piece [copy] copies: it is given back. */
    public fun uploadDropped(copy: ByteSegments): Unit = replay.uploadDropped(copy)

    /** The connection was offered step [step] (counted from zero, pieces and the end in order) of the content that the call at [seq] uploads and had no room for it: [size] is the piece's length, or -1 for the end of the content. */
    public fun uploadRefused(
        seq: Seq,
        step: Int,
        size: Int,
    ): Unit = replay.uploadRefused(seq.raw, step, size)

    /** The connection took the end of the content that the call at [seq] uploads, with [trailers] after it. */
    public fun uploadEnded(
        seq: Seq,
        trailers: Fields,
    ): Unit = replay.uploadEnded(seq.raw, trailers)

    private var moves: LinkMoves = LinkMoves.Unwatched

    /** [moves] hears what every link of this session moves, on its lane. Before the session runs. */
    @InternalSansIoApi
    public fun watchMoves(moves: LinkMoves) {
        this.moves = moves
    }

    internal fun movesNow(): LinkMoves = moves

    internal val unreadOfWindows: Unread get() = machines.unread

    /** The rings made for this session ([OrderedRing]), in the order they were made: the replay settles them by their number. */
    private val rings = AtomicReference<List<OrderedRing>>(emptyList())

    /** [ring] was made with this session's [laneWake]: the number its settles are recorded under. Any thread. */
    internal fun ringMade(ring: OrderedRing): Int {
        while (true) {
            val seen = rings.load()
            if (rings.compareAndSet(seen, seen + ring)) return seen.size
        }
    }

    internal fun ringSettled(
        number: Int,
        seq: Seq,
        how: Settlement,
    ) {
        val lane = replay
        if (lane !== ReplayLane.Off) lane.handled(number, seq.raw, how)
    }

    /**
     * What a replay does where the recording says the app gave a message back: settles place [seq] of the ring numbered [ring] as
     * [how]. [Settle.Superseded] when the session made no such ring.
     */
    public fun settleRing(
        ring: Int,
        seq: Seq,
        how: Settlement,
    ): Settle = rings.load().getOrNull(ring)?.settle(seq, how) ?: Settle.Superseded

    /** Whether this session has a ring numbered [ring] that gave out place [seq], held or not: a settle that came late is no mistake. */
    @InternalSansIoApi
    public fun hasPlaced(
        ring: Int,
        seq: Seq,
    ): Boolean = rings.load().let { ring in it.indices && it[ring].hasPlaced(seq) }

    internal val top: Machine = Top(this)

    /** The session as a pump drives it. */
    public val driven: Driven = Stack(this, emptyList())

    // ── lane state ──────────────────────────────────────────────────────────────────────────────────────────────────
    private var phase: Phase = Phase.Down
    private var attempt: LinkAttempt = LinkAttempt.First
    private var carriers: List<Machine> = emptyList()
    private var closeAt = Long.MAX_VALUE

    /** When the lane first saw the close ask, and the ask its [closeAt] was computed from (a stricter one replaces it). */
    private var closeBegan = 0L
    private var closeSeen: Life = Life.Running

    /** [life] as the turn under way found it when it began ([turnBegan]). */
    private var lifeAtTurn: Life = Life.Running
    private var liveSince = 0L
    private var turn: LinkTurn = LinkTurn.None

    /** How many links this session has opened. */
    private var links = 0

    /** The link opened last: the one the session's machine is on. */
    internal val link: LinkNumber get() = if (links == 0) throw LinkNotOpen() else LinkNumber(links)
    private var store: SessionStore = SessionStore.None
    private var misuse: Misused = Misused { }

    /** Tells the state sink, then the observer when one watches, that the session is now [state]. Lane only. */
    private fun changed(state: SessionState) {
        states.entered(state)
        watching.tell(Sessions, Level.Warning, passes) { SessionChanged(state, at) }
        observing.tell(Sessions, Level.Warning, passes) { SessionChanged(state, at) }
    }

    // ── callers, any thread ─────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Takes an in-flight place for [op]: [reserved] with its number; [full] at [Limits.maxInFlightOps] places, or when
     * its bytes would pass [Limits.maxQueuedSendBytes] with those that wait for a link; [ended]
     * once the session has ended for good. Nothing is sent. A thin shim over [reservePlace].
     */
    public inline fun <R> reserve(
        op: Op,
        full: () -> R,
        ended: (Failure) -> R,
        reserved: (Seq) -> R,
    ): R {
        val place = reservePlace(op)
        return if (place >= 0) {
            reserved(Seq(place))
        } else if (isFull(place)) {
            full()
        } else {
            ended(endedWith())
        }
    }

    @PublishedApi
    internal fun reservePlace(op: Op): Long {
        val lane = replay
        return if (lane === ReplayLane.Off) table.reserve(op) else told(lane, op) { table.reserve(op) }
    }

    /** The place that [reserve] takes for [op], and what [op] asks, told to [lane]. */
    private inline fun told(
        lane: ReplayLane,
        op: Op,
        reserve: () -> Long,
    ): Long {
        val call = lane.describe(op)
        val place = reserve()
        if (place < 0) {
            call.release()
            return place
        }
        lane.reserved(place)
        lane.submitted(place, call)
        return place
    }

    @PublishedApi
    internal fun isFull(place: Long): Boolean = place == InFlightTable.FULL

    @PublishedApi
    internal fun endedWith(): Failure =
        when (val l = life.load()) {
            is Life.Ended -> l.end
            else -> End.WeFinished
        }

    /** How many slots the places are numbered in: at least [Limits.maxInFlightOps], under twice it. */
    public val slots: Int get() = table.size

    /**
     * [seq]'s slot: a number in `0 until `[slots] that no other held place has, fixed while the place is held, the
     * protocol's own name for it (an MQTT packet identifier is the slot plus one). Known at [reserve], before anything
     * is stored or sent. Any thread.
     */
    public fun slot(seq: Seq): Int = table.slotOf(seq.raw)

    /** Queues the reserved place for the lane and wakes it. */
    public fun submit(seq: Seq): Submit = table.submit(seq.raw, laneWake)

    /**
     * The caller stopped waiting. A place not yet submitted is freed now; a submitted one stays until the protocol
     * settles it, and the op is not called again ([Op.settled] and [Op.ended] are skipped; `run` may still be running or
     * to come, so an abandoned op goes back to no pool; a milestone being told as the caller leaves may finish its one
     * call). [Settle.AlreadySettled] means the op was or is being called.
     */
    public fun abandon(seq: Seq): Settle {
        val lane = replay
        if (lane !== ReplayLane.Off) lane.leaving(seq.raw)
        val settle = table.abandon(seq.raw)
        if (lane !== ReplayLane.Off) lane.abandoned(seq.raw, settle)
        return settle
    }

    /**
     * Gives up [seq]'s operation while it is still queued: no link has run it. [QueuedCancel.Cancelled] is a promise: it never reaches
     * a link, and its memory is given back ([Op.released]) before this returns, or by the lane a moment later when the lane is asking it
     * right now. None of [Op.settled], [Op.ended] and [Op.stored] is told after it; [Op.cancelled] is, on the lane, which then frees the place.
     *
     * [QueuedCancel.LaneWasFaster] changes nothing. An operation its caller abandoned can still be cancelled. One compare-and-set
     * decides it against the lane; any thread.
     */
    public fun cancelQueued(seq: Seq): QueuedCancel {
        val lane = replay
        if (lane !== ReplayLane.Off) lane.leaving(seq.raw)
        val cancel = table.cancelQueued(seq.raw, laneWake)
        if (lane !== ReplayLane.Off) lane.queuedCancelled(seq.raw, cancel)
        return cancel
    }

    /**
     * The store settled the append at [place]: its operation is told ([Op.stored]) in the lane's next pass, offline or on a link.
     * [Settle.AlreadySettled] when it was settled before; [Settle.Superseded], and nothing happens, when the operation's place is
     * no longer held or it began another append since. Any thread, also inside the append itself.
     */
    public fun stored(
        place: StorePlace,
        how: Settlement,
    ): Settle = table.stored(place, how, laneWake)

    /**
     * Asks the session to end: no reconnect after the current link. The protocol first submits its own orderly close
     * (DISCONNECT, a close frame); if the link is still up [within] after the lane first sees this, the session aborts
     * it with [code]. While no link has reached the protocol there is nobody to say goodbye to: the dial is abandoned
     * ([Driven.whenAbandoned]), a carrier's unfinished handshake aborted, and the session ends with `End.WeFinished` at once. A session waiting to reconnect ends at once, when its transport's [Transport.idle] heeds the [Redial] (the default one sleeps to the retry time; cancel [runOn] to end it at once).
     */
    public fun close(
        within: Duration,
        code: EndCode,
    ) {
        val lane = replay
        if (lane !== ReplayLane.Off) lane.closeAsked(within, code)
        while (true) {
            val l = life.load()
            when (l) {
                is Life.Ended -> return
                // A close already asked: a stricter one (a shorter limit) overtakes it, a looser or equal one changes nothing.
                is Life.Closing -> if (within >= l.within) return
                is Life.Running -> Unit
            }
            if (life.compareAndSet(l, Life.Closing(within, code))) {
                abandonDial()
                // With no link there is no goodbye to run, and the session asks what is queued one last time as it ends: no pass is needed.
                val lane = wakeNow
                if (lane !== offline) lane.wake()
                redial.ring()
                return
            }
        }
    }

    /**
     * API REVIEW: dials now if this session waits to dial again: the user signed in on the network's login page, or pressed "try again".
     * Does nothing while a link is up and nothing on a session that is over. Asked while a dial is under way, it counts if that dial
     * fails. It is paced as a hint of the network is ([Reconnect.withHintPace]; at most every 15 s to a server that was not trusted), spends no
     * budget, and is kept while the network says that there is none. Never waits; any thread.
     */
    public fun dialNow(): Unit = redial.ask()

    /** The dial under way, as a close finds it. */
    private sealed interface Dialled {
        /** None, or its link has reached the protocol machine, which says goodbye. */
        object NotPending : Dialled

        /** Nothing has reached the machine yet: [abandon] ends the dial. */
        class Pending(
            val abandon: LaneWake,
        ) : Dialled

        /** A close came first. */
        object Abandoned : Dialled
    }

    private val dialled = AtomicReference<Dialled>(Dialled.NotPending)

    /** A close was asked: a dial that is pending is not waited for. Any thread. */
    private fun abandonDial() {
        while (true) {
            val now = dialled.load()
            if (now !is Dialled.Pending) return
            if (dialled.compareAndSet(now, Dialled.Abandoned)) return now.abandon.wake()
        }
    }

    /** What ends the dial under way, from whoever makes it; told at once when the dial is abandoned already. */
    internal fun whenAbandoned(abandon: LaneWake) {
        while (true) {
            when (val now = dialled.load()) {
                is Dialled.Pending -> if (dialled.compareAndSet(now, Dialled.Pending(abandon))) return
                Dialled.Abandoned -> return abandon.wake()
                Dialled.NotPending -> return
            }
        }
    }

    /** Whether a close came before the link of the dial under way reached the machine. */
    internal fun isAbandoned(): Boolean = dialled.load() === Dialled.Abandoned

    // ── the machine, on the lane ────────────────────────────────────────────────────────────────────────────────────

    /**
     * Frees [seq]'s place: [Op.released], then [Op.settled] with [outcome] unless the caller abandoned it. For an operation that ran, or
     * by the operation itself while it is asked [Op.offline]; there [Settle.AlreadySettled] means that its caller cancelled it meanwhile.
     */
    public fun settle(
        seq: Seq,
        outcome: OpResult,
    ): Settle = table.settle(seq.raw, outcome)

    /**
     * As [settle], by an operation that ran and asked nothing of the machine (its client changed its mind since it was submitted): a recording
     * says so, and a replay asks nothing either. Lane only, from the operation's own `run`.
     */
    @InternalSansIoApi
    public fun giveBack(seq: Seq): Settle {
        table.takes.passedOver(seq.raw)
        return table.settle(seq.raw, OpResult(0))
    }

    /**
     * The protocol's client is about to do [event] to its machine by itself, about [number]: nothing else a recording has explains it. Kept as a
     * [LayerEvent] of this session, which a replay gives back to [ProtocolSession.told]. Lane only, in the turn that does it.
     */
    @InternalSansIoApi
    public fun tell(
        event: String,
        number: Long,
    ) {
        val lane = replay
        if (lane !== ReplayLane.Off) lane.told(event, number)
    }

    /**
     * What a replay does where the recording gave out place [seq]: takes that very place for [op], in whatever order the recording has the
     * callers that took theirs at once.
     */
    @InternalSansIoApi
    public fun replayReserve(
        seq: Seq,
        op: Op,
    ): ReplayedPlace =
        when (told(replay, op) { table.reserveAs(seq.raw, op) }) {
            InFlightTable.ENDED -> ReplayedPlace.Ended
            InFlightTable.FULL -> ReplayedPlace.Taken
            else -> ReplayedPlace.Given
        }

    /**
     * The operation at [seq] is about to hand its store a record: the place the store settles when the record is as durable as it
     * promises ([stored]). Lane only, inside [Op.offline] or [Op.stored], or any time after the operation ran. An operation waits for
     * one append at a time: the one before is superseded.
     *
     * @throws PlaceNotRun anywhere else.
     */
    public fun storing(seq: Seq): StorePlace = table.storing(seq.raw)

    /**
     * [seq]'s place reached [milestone], short of settling (MQTT QoS 2's PUBREC): [Op.reached] runs unless the caller
     * abandoned it, and the place stays held until [settle]. [Settle.Settled] while the place is held;
     * [Settle.AlreadySettled] once it was freed; [Settle.Superseded] for a number that is not this place's.
     *
     * @throws PlaceNotRun when the place's operation has not run.
     */
    public fun reach(
        seq: Seq,
        milestone: OpResult,
    ): Settle = table.reach(seq.raw, milestone)

    /** The first layer of the link's stack that is a [T]: the protocol machine, then each carrier down to the link. */
    public inline fun <reified T : Any, R> capability(
        found: (T) -> R,
        absent: () -> R,
    ): R {
        for (i in 0 until layerCount()) {
            val layer = layer(i)
            if (layer is T) return found(layer)
        }
        return absent()
    }

    @PublishedApi
    internal fun layerCount(): Int = carriers.size + if (phase is Phase.Up) 1 else 0

    @PublishedApi
    internal fun layer(index: Int): Any =
        when (val p = phase) {
            is Phase.Up -> if (index == 0) p.machine else carriers[index - 1]
            else -> carriers[index]
        }

    // ── whoever runs it ─────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Runs this session on [transport] until it ends: dial, pump, ask the reconnect plan, sleep on the transport's clock,
     * dial again. Answers how it ended. Cancelling it ends the session gracefully (a last offline pass, then every held place's op gets
     * [Op.ended] with `End.WeFinished`, as after [close]; see [Op]). Offline passes run on the dispatcher this is called on. Anything else thrown on the lane (a bug in a machine, a carrier or the pump) is rethrown here,
     * and every held place's op and the machine get `End.Threw` holding it.
     *
     * @throws SessionAlreadyRunning when called while running.
     */
    public suspend fun runOn(transport: Transport): SessionClosed {
        if (!runs.compareAndSet(0, 1)) throw SessionAlreadyRunning()
        return run(transport)
    }

    /** What the session runs on, of the transport it was [given], with everything it takes from it. */
    private fun begin(
        given: Transport,
        context: CoroutineContext,
    ): Transport {
        val recorded = isRecorded() || given.replay() is Replaying.On
        val transport = machines.transport(if (recorded) GivenTransport(given) else given)
        val held = watching
        if (held is Watch.On) watching = held.disclosing(transport.disclosure(held.disclosure))
        observing = transport.watch()
        replay =
            when (val kept = transport.replay()) {
                is Replaying.Off -> replay
                is Replaying.On -> Keeping(kept, named(kept))
            }
        store = machines.store
        misuse = Misused(transport::misused)
        offline.begin(transport.clock, context, store, LaneWake { redial.ring() })
        return transport
    }

    /** The one frame a running session keeps above its [loop]: [runOn] calls this last, so it has none. */
    private suspend fun run(given: Transport): SessionClosed {
        try {
            val transport = begin(given, coroutineContext)
            try {
                return loop(transport)
            } catch (e: Throwable) {
                endedBy(e, transport.clock)
                throw e
            } finally {
                offline.finish()
            }
        } finally {
            runs.store(0)
        }
    }

    /** Cancellation or a bug, [e]: the session is over either way, and no caller may wait forever. */
    private suspend fun endedBy(
        e: Throwable,
        clock: Clock,
    ) {
        // A bug never reads as a clean end: every waiter gets End.Threw holding it, and the runner gets it thrown.
        val end = if (e is CancellationException) End.WeFinished else End.Threw(e)
        try {
            offline.await()
        } catch (again: Throwable) {
            if (again !== e) e.addSuppressed(again) // a pass threw while the session was being cancelled
        }
        try {
            val _ = closeLink(end, clock.now())
        } catch (again: Throwable) {
            e.addSuppressed(again) // the machine's onEnd threw too: the waiters are still owed their end
        }
        try {
            val _ = finish(end, clock)
        } catch (again: Throwable) {
            e.addSuppressed(again)
            val _ = finish(End.Threw(again), clock) // the last pass threw: the waiters are still owed their end
        }
    }

    private suspend fun loop(transport: Transport): SessionClosed {
        val clock = transport.clock
        val dials = LongArray(reconnect.dials)
        var dialed = 0L
        var number = 1
        var inRow = 0
        var slowInRow = 0
        var kind: Dial = Dial.Planned
        var lastHinted = Long.MIN_VALUE / 2
        wakeNow = offline
        offline.open()
        while (true) {
            // Before the look at the session's life: a close that comes after the look finds the dial, one that came before is seen here.
            dialled.store(Dialled.Pending(Quiet))
            when (val l = life.load()) {
                is Life.Ended -> return SessionClosed(l.end)
                is Life.Closing -> return finish(End.WeFinished, clock)
                Life.Running -> Unit
            }
            changed(SessionState.Connecting(number))
            redial.spent()
            when (kind) {
                Dial.Planned -> {
                    dials[(dialed % dials.size).toInt()] = clock.now().raw
                    dialed++
                }
                // A hinted dial is bounded by its pace, an offline one by its own: neither spends the budget.
                Dial.Afresh -> {
                    lastHinted = clock.now().raw
                    inRow = 0
                    slowInRow = 0
                }
                Dial.Sooner -> lastHinted = clock.now().raw
                Dial.Offline -> Unit
            }
            phase = Phase.Down
            val dial = transport.link(driven)
            turn = dial
            val linkEnd =
                try {
                    transport.run(driven)
                } catch (e: Throwable) {
                    turn = LinkTurn.None
                    dial.over(if (e is CancellationException) End.WeFinished else End.Threw(e))
                    throw e
                }
            turn = LinkTurn.None
            val abandoned = dialled.exchange(Dialled.NotPending) === Dialled.Abandoned
            dial.over(linkEnd)
            wakeNow = offline
            offline.await()
            val now = clock.now()
            replay.let { if (it !== ReplayLane.Off) it.dialAnswered(linkEnd, now) }
            val lived = phase is Phase.Up || phase is Phase.Over
            val seen = closeLink(linkEnd, now)
            val end = machines.verdict(seen)
            if (life.load() is Life.Closing) return finish(if (abandoned && !lived) End.WeFinished else end, clock)
            inRow = if (lived && now.raw - liveSince >= reconnect.stableAfter.inWholeNanoseconds) 1 else inRow + 1
            // A link that lived makes this end the first in a row, of its kind too.
            slowInRow = if (!end.isDialedSlowly) 0 else minOf(slowInRow + 1, inRow)
            val decision = reconnect.decide(end, if (end.isDialedSlowly) slowInRow else inRow, now)
            replay.let { if (it !== ReplayLane.Off) it.redialDecided(decision) }
            val at = decision.fold({ -1L }) { it.raw }
            if (at < 0) return finish(end, clock)
            val retryAt = maxOf(at, now.raw)
            if (dialed >= dials.size && retryAt - dials[(dialed % dials.size).toInt()] < reconnect.per.inWholeNanoseconds) {
                return finish(BudgetSpent(end, reconnect.dials, reconnect.per), clock)
            }
            offline.open()
            // An ask while the link was up asked for nothing; one that came during a dial that failed is served now, and so is one made as the wait is told.
            if (lived) {
                val _ = redial.takeAsk()
            }
            changed(SessionState.Waiting((retryAt - now.raw).nanoseconds, end))
            kind = awaitDial(transport, clock, retryAt, lastHinted, end)
            number++
            attempt = LinkAttempt.After(number, end)
        }
    }

    /**
     * Waits for the next dial after [last], planned at [retryAt]: the plan's time, or sooner on a hint or when the app asks (paced from
     * [lastHinted]), or later while [Redial.offline] (the offline pace). Answers which of them it was. Returns early,
     * as the plan's, when the session is closing: the loop's top ends it.
     */
    private suspend fun awaitDial(
        transport: Transport,
        clock: Clock,
        retryAt: Long,
        lastHinted: Long,
        last: Failure,
    ): Dial {
        var kind: Dial = Dial.Planned
        var due = retryAt
        var asked = false

        fun sooner(
            hint: Redial.Heard.Hint,
            now: Long,
        ) {
            val slowed = hint === Redial.Heard.DialNow && last.needsAnotherNetwork
            if (slowed && kind === Dial.Afresh) return
            val paced = lastHinted + reconnect.paceOf(hint, last).inWholeNanoseconds.coerceAtMost(Long.MAX_VALUE / 4)
            // The slower pace is never slower than the plan.
            due = maxOf(now, if (slowed) minOf(due, paced) else paced)
            kind = if (slowed) Dial.Sooner else Dial.Afresh
        }
        while (true) {
            // Forgets the ring first and looks at everything it may have been for after: what comes later rings again.
            redial.rest()
            if (life.load() !is Life.Running) return kind
            offline.rethrow()
            val t = clock.now().raw
            when (val heard = redial.listen()) {
                is Redial.Heard.Hint -> {
                    redial.take(heard)
                    sooner(heard, t)
                }
                Redial.Heard.Offline ->
                    if (kind != Dial.Offline && !asked) {
                        kind = Dial.Offline
                        due = maxOf(retryAt, t + reconnect.offlineEvery.inWholeNanoseconds.coerceAtMost(Long.MAX_VALUE / 4))
                    }
                Redial.Heard.Nothing -> Unit
            }
            if (redial.takeAsk()) {
                asked = true
                sooner(Redial.Heard.DialNow, t)
            }
            if (t >= due) return kind
            transport.idle(Nanos(due), redial)
        }
    }

    /** Why a dial happens now: as planned and counted, for a hint or the app, or because the offline pace came round. */
    private sealed interface Dial {
        object Planned : Dial

        /** For a hint or the app's ask; the ends in a row are counted afresh. */
        object Afresh : Dial

        /** For a hint or the app's ask, to a server that was not trusted, on the same network: the count goes on. */
        object Sooner : Dial

        object Offline : Dial
    }

    /** Ends the protocol machine if the pump did not, and answers the end it saw (or the link's, if never reached). */
    private fun closeLink(
        linkEnd: Failure,
        now: Nanos,
    ): Failure {
        val p = phase
        phase = Phase.Down
        carriers = emptyList()
        closeAt = Long.MAX_VALUE
        closeSeen = Life.Running
        return when (p) {
            is Phase.Up -> {
                p.machine.onEnd(linkEnd, now)
                linkEnd
            }
            is Phase.Over -> p.end
            is Phase.Missed -> p.end
            is Phase.Opened, Phase.Down -> linkEnd
        }
    }

    private suspend fun finish(
        end: Failure,
        clock: Clock,
    ): SessionClosed {
        offline.await()
        // What was submitted and not asked yet gets its chance to be kept, in the commit after the sweep.
        if (end !is End.Threw && life.load() !is Life.Ended) table.offline(clock.now(), table.ready())
        while (true) {
            val l = life.load()
            if (l is Life.Ended) return SessionClosed(l.end)
            if (life.compareAndSet(l, Life.Ended(end))) break
        }
        val now = clock.now()
        table.sweep(end, now)
        changed(SessionState.Closed(end))
        val _ = store.endOfPass(now)
        return SessionClosed(end)
    }

    // ── while there is no link, on the lane ─────────────────────────────────────────────────────────────────────────

    /** One offline pass at [now], over at most [taking] new operations; answers when the store wants the next. */
    private fun offlinePass(
        now: Nanos,
        taking: Int,
    ): Due {
        val ready = minOf(taking, table.ready())
        val lane = replay
        if (lane === ReplayLane.Off) {
            table.offline(now, ready)
            return commit(now)
        }
        val takes = keptTakes(lane)
        val before = table.settledEver
        try {
            table.offline(now, ready)
        } finally {
            lane.offlineBegan(now, ready, takes.taken())
        }
        val due = commit(now)
        lane.offlineEnded((table.settledEver - before).toInt())
        return due
    }

    /**
     * What a replay does where the recording has an offline pass: runs it at [now] over the [taking] oldest operations not asked yet.
     * False when the session has a link, or is over. Only for a session made with a [RandomSource]: any other runs its own passes.
     */
    @InternalSansIoApi
    public fun replayOfflinePass(
        now: Nanos,
        taking: Int,
    ): Boolean = offline.replay(now, taking)

    /** The group commit of a pass, offline or on a link; answers when the store wants the lane again. */
    private fun commit(now: Nanos): Due {
        if (store === SessionStore.None) return Due.Never
        return ahead(store.endOfPass(now), now)
    }

    /** [due] when it is after [now]; else a mistake, told, and a time that is: nothing queued is lost by it, and the lane does not spin. */
    private fun ahead(
        due: Due,
        now: Nanos,
    ): Due {
        if (due.raw > now.raw) return due
        val time = Nanos(due.raw)
        watching.tell(Sessions, Level.Warning, passes) { DueMissed(at, time, now) }
        observing.tell(Sessions, Level.Warning, passes) { DueMissed(at, time, now) }
        misuse.misused(DueNotAhead(time, now))
        return Due.at(Nanos(now.raw + DueNotAhead.OVERDUE_AGAIN.inWholeNanoseconds))
    }

    // ── the pump's side, on the lane ────────────────────────────────────────────────────────────────────────────────

    /** The one place a link is opened and gets its number; answers what keeps its inputs. A session opens one link at a time. */
    internal fun linkOpened(
        link: LinkInfo,
        wake: LaneWake,
        layers: List<Machine>,
        /** Whether the recording is made at the link: not when a transport's carriers are between ([RecordedAbove]). */
        recordedHere: Boolean,
        now: Nanos,
    ): LinkLane {
        links++
        val lane = if (recordedHere) laneFor(this.link, link.rung, now) else LinkLane.Off
        offline.takeNow()
        wakeNow = wake
        carriers = layers
        phase = Phase.Opened(link.rung, if (recordedHere) replay else ReplayLane.Off)
        turn.up()
        return lane
    }

    /** What keeps the inputs of [link], from [now] on. */
    internal fun laneFor(
        link: LinkNumber,
        rung: RungName,
        now: Nanos,
    ): LinkLane = replay.opened(link, rung, now)

    /** Whether this session keeps its inputs, so that a link under a transport's carriers needs a [RecordedAbove]. */
    internal fun isRecorded(): Boolean = replay !== ReplayLane.Off

    internal suspend fun awaitOffline() = offline.await()

    internal fun turnNow(): LinkTurn = turn

    internal fun reachedTop(): Boolean = phase is Phase.Up || phase is Phase.Over

    /**
     * A turn of the link begins: the one place that looks whether the app asked for the end. A close that comes after it is the next turn's,
     * so whatever this turn does of a close is what its recording says of it.
     */
    internal fun turnBegan() {
        lifeAtTurn = life.load()
    }

    /** Whether the turn under way found the session closing before its link reached the protocol machine: the link is to be aborted ([abandonLink]). */
    internal fun abandonsLink(): Boolean = phase is Phase.Opened && lifeAtTurn is Life.Closing

    /** What a turn that [abandonsLink] answers: nobody is there to say goodbye to. */
    internal fun abandonLink(): Next {
        val p = phase
        val l = lifeAtTurn
        if (p is Phase.Opened && l is Life.Closing && closeSeen !== l) {
            closeSeen = l
            p.lane.closeSeen(link, l.within, l.code)
        }
        // Whoever closes may not have come this far yet: the dial is given up whichever of the two is first.
        abandonDial()
        return Next.abort(EndCode.None)
    }

    private fun machine(now: Nanos): Machine =
        when (val p = phase) {
            is Phase.Up -> p.machine
            is Phase.Opened -> {
                val m = machines.machine(this, attempt)
                phase = Phase.Up(m)
                dialled.store(Dialled.NotPending)
                liveSince = now.raw
                changed(SessionState.Live(p.rung))
                m
            }
            else -> throw LinkNotOpen()
        }

    internal fun topBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        observing.tell(
            Sessions,
            Level.Debug,
            passes,
        ) { BytesIn(at, link, input.bytes.remaining().bytes, mark) }
        return machine(now).onBytes(input, mark, now)
    }

    internal fun topFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        val m = machine(now)
        val lane = replay
        if (lane === ReplayLane.Off) table.drain(now) else drainKept(lane, now)
        val l = lifeAtTurn
        if (l is Life.Closing) {
            if (closeSeen !== l) {
                val first = closeSeen === Life.Running
                if (first) closeBegan = now.raw
                closeSeen = l
                closeAt = closeBegan + l.within.inWholeNanoseconds.coerceAtMost(Long.MAX_VALUE - 1 - closeBegan)
                if (lane !== ReplayLane.Off) lane.closeSeen(link, l.within, l.code)
                if (first) changed(SessionState.Closing(l.within))
            }
            if (now.raw >= closeAt) return Next.abort(l.code)
        }
        val next = m.onFlush(out, now)
        transfers.endPass()
        observing.tell(Sessions, Level.Debug, passes) { Flushed(at, link, next) }
        val wakeBy = minOf(closeAt, commit(now).raw)
        if (wakeBy == Long.MAX_VALUE) return next
        // A re-offer is always followed by another flush, which comes back here for the deadline.
        return next.fold({ Next.wakeAt(Nanos(wakeBy)) }, { Next.wakeAt(Nanos(minOf(it.raw, wakeBy))) }, { next }, { next })
    }

    /** What this table tells of the operations it meets while the session is recorded in [lane]. */
    private fun keptTakes(lane: ReplayLane): TakesKept {
        val now = table.takes
        if (now is TakesKept && now.lane === lane) return now
        return TakesKept(lane).also { table.takes = it }
    }

    /** A turn takes what was submitted, and [lane] is told what that was. */
    private fun drainKept(
        lane: ReplayLane,
        now: Nanos,
    ) {
        val takes = keptTakes(lane)
        val before = table.takenEver
        table.drain(now)
        val places = takes.taken()
        if (table.takenEver != before || places.size > 0) lane.callsTaken(link, (table.takenEver - before).toInt(), places)
    }

    internal fun topEnd(
        end: Failure,
        now: Nanos,
    ) {
        when (val p = phase) {
            is Phase.Up -> {
                phase = Phase.Over(end)
                p.machine.onEnd(end, now)
                transfers.endPass()
                val _ = commit(now)
                // The transport may go on to another link in the same dial: a close gives that one up, whichever of the two comes first.
                dialled.store(Dialled.Pending(Quiet))
                if (life.load() is Life.Closing) abandonDial()
            }
            is Phase.Opened -> {
                phase = Phase.Missed(end)
                // A chain of transports goes on to its next rung: until that is up there is no link again.
                wakeNow = offline
                offline.open()
            }
            else -> throw LinkNotOpen()
        }
    }

    private sealed interface Life {
        object Running : Life

        class Closing(
            val within: Duration,
            val code: EndCode,
        ) : Life

        class Ended(
            val end: Failure,
        ) : Life
    }

    private sealed interface Phase {
        /** No link, or one being dialled. */
        object Down : Phase

        /** A link is up; the protocol machine is not reached yet (a carrier's handshake). What the session does to it is told to [lane], when it is recorded already. */
        class Opened(
            val rung: RungName,
            val lane: ReplayLane,
        ) : Phase

        class Up(
            val machine: Machine,
        ) : Phase

        /** The protocol machine was ended with [end]. */
        class Over(
            val end: Failure,
        ) : Phase

        /** The link ended with [end] before it reached the protocol machine. */
        class Missed(
            val end: Failure,
        ) : Phase
    }

    private object Quiet : LaneWake {
        override fun wake() = Unit
    }
}

/** The session's own machine at the top of every link's stack: builds the protocol machine and runs the inbox. */
private class Top(
    private val session: Session,
) : Machine {
    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = session.topBytes(input, mark, now)

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = session.topFlush(out, now)

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = session.topEnd(end, now)
}

/**
 * Where a recording is made when the transport a protocol was given has carriers of its own (a WebSocket): above them, and not at the link.
 * At the link a WebSocket has masked the protocol's bytes with a mask that stands in the same frame, or compressed them, so a secret the
 * protocol names could be read back; and its handshake has credentials nobody named. Here the protocol's own marks hold, and the protocol
 * alone plays the recording. What the carriers said on the link is not in it.
 *
 * The link opens in the recording when the protocol first hears of it, as it does for the protocol; one that ends before (a handshake that
 * was refused) opens and ends there at once.
 */
private class RecordedAbove(
    private val session: Session,
    private val above: Machine,
) : Machine {
    private sealed interface Heard {
        object Nothing : Heard

        class Up(
            val link: LinkNumber,
            val rung: RungName,
        ) : Heard

        class Of(
            val lane: LinkLane,
        ) : Heard
    }

    private var heard: Heard = Heard.Nothing

    fun opened(
        link: LinkNumber,
        rung: RungName,
    ) {
        heard = Heard.Up(link, rung)
    }

    private fun lane(now: Nanos): LinkLane =
        when (val at = heard) {
            Heard.Nothing -> LinkLane.Off
            is Heard.Of -> at.lane
            is Heard.Up -> session.laneFor(at.link, at.rung, now).also { heard = Heard.Of(it) }
        }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = lane(now).bytes(above, input, mark, now)

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = lane(now).flush(above, out, now)

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        lane(now).ended(end, now)
        above.onEnd(end, now)
    }
}

/** The transport a protocol is given, when its session is recorded: what is under it is not the protocol's. */
private class GivenTransport(
    private val to: Transport,
) : Transport by to {
    override suspend fun run(session: Driven): Failure = to.run(session.handedOn())
}

/** A [Driven]: the session with [below] carriers under its machine, the last one nearest the link. */
private class Stack(
    private val session: Session,
    private val below: List<Carrier>,
    /** How many of [below] are the protocol's own: the recording is made under these. */
    private val own: Int = 0,
) : Driven() {
    private var bottom: Machine = session.top

    /** Keeps the inputs of the link this opened last, when that is done at the link. */
    private var lane: LinkLane = LinkLane.Off

    override suspend fun awaitOpen() = session.awaitOffline()

    override fun opened(
        link: LinkInfo,
        wake: LaneWake,
        now: Nanos,
    ) {
        val layers = ArrayList<Machine>(below.size)
        if (own == below.size || !session.isRecorded()) {
            bottom = carried(session.top, 0, below.size, wake, layers)
            lane = session.linkOpened(link, wake, layers, recordedHere = true, now)
            return
        }
        val recorded = RecordedAbove(session, carried(session.top, 0, own, wake, layers))
        bottom = carried(recorded, own, below.size, wake, layers)
        lane = session.linkOpened(link, wake, layers, recordedHere = false, now)
        recorded.opened(session.link, link.rung)
    }

    /** [above] under the carriers from [from] until [to]. Top-down: each wraps the stack built so far, so the last is nearest the link. */
    private fun carried(
        above: Machine,
        from: Int,
        to: Int,
        wake: LaneWake,
        layers: ArrayList<Machine>,
    ): Machine {
        var m = above
        for (i in from until to) {
            m = below[i].carry(m, wake)
            layers.add(m)
        }
        return m
    }

    override val at: Where.Session get() = session.at

    override val unread: Unread get() = session.unreadOfWindows

    override fun passBegan() = session.passes.began()

    override val moves: LinkMoves get() = session.movesNow()

    override val turn: LinkTurn get() = session.turnNow()

    override fun under(carrier: Carrier): Driven = Stack(session, below + carrier, own)

    override fun handedOn(): Driven = Stack(session, below, below.size)

    override fun attempt(): Driven = Stack(session, below, own)

    override fun reachedTop(): Boolean = session.reachedTop()

    override fun whenAbandoned(abandon: LaneWake) = session.whenAbandoned(abandon)

    override fun isAbandoned(): Boolean = session.isAbandoned()

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val lane = lane
        return if (lane === LinkLane.Off) bottom.onBytes(input, mark, now) else lane.bytes(bottom, input, mark, now)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        val lane = lane
        session.turnBegan()
        if (session.abandonsLink() && bottom !is AbandonedLink) bottom = AbandonedLink(session, bottom)
        return if (lane === LinkLane.Off) bottom.onFlush(out, now) else lane.flush(bottom, out, now)
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        lane.ended(end, now)
        bottom.onEnd(end, now)
    }
}

/** A link whose session closed before anything reached its machine ([below] is a carrier still at its handshake): it is aborted. */
private class AbandonedLink(
    private val session: Session,
    private val below: Machine,
) : Machine {
    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        input.bytes.position(input.bytes.limit())
        return Want.stop(EndCode.None)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = session.abandonLink()

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = below.onEnd(end, now)
}

/** What became of asking a replayed session for a place the recording gave out ([Session.replayReserve]). */
@InternalSansIoApi
@ExperimentalSansIoApi
public sealed interface ReplayedPlace {
    public object Given : ReplayedPlace {
        override fun toString(): String = "Given"
    }

    /** Another operation has it, or as many as the session holds are out. */
    public object Taken : ReplayedPlace {
        override fun toString(): String = "Taken"
    }

    /** The session is over. */
    public object Ended : ReplayedPlace {
        override fun toString(): String = "Ended"
    }
}

/** How a session is named: by the process-wide number, or by the number of the recording that keeps it. */
private sealed interface Naming {
    val at: Where.Session

    class ByProcess(
        override val at: Where.Session,
    ) : Naming

    class InRecorder(
        val recorder: Recorder<*>,
        override val at: Where.Session,
    ) : Naming
}

/** Who is told of a protocol's mistake: the transport the session runs on. */
private fun interface Misused {
    fun misused(mistake: DueNotAhead)
}

/** Numbers sessions for their events, process-wide. */
private val SessionNumbers = AtomicLong(1L)

/** A [Session]'s [LaneWake]: a ring made with it ([OrderedRing]) belongs to the session, so what settles it is kept in its recording. */
internal class SessionWake(
    val session: Session,
    private val to: LaneWake,
) : LaneWake by to
