@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.address.InternalAddressApi::class,
)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.GaugeTicket
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.LinkLoss
import com.ditchoom.io.LoopTells
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.StuckLoop
import com.ditchoom.io.asTimeSource
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.LeaseTable
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/**
 * The [ChunkedReads] of a socket: what a [TransportException] means for the link, and what the link counts for its observer.
 */
@InternalSocketApi
open class SocketReads(
    source: ChunkReads,
    leases: LeaseTable = Leases,
    unreadBound: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    clock: Clock = MonotonicClock,
    private val memory: BufferFactory = BufferPool.io,
) : ChunkedReads(source, leases, unreadBound, clock, memory),
    LateLoopSink {
    private val marks = clock.asTimeSource()

    /** The clock this link's waits and its loop callbacks are measured on. */
    val receiveClock: Clock = clock

    /** The memory this link's receive buffers and replies come from: the injected factory, never a global. */
    val receiveMemory: BufferFactory get() = memory

    /** What this link counts for its observer: [LinkTally.Off] unless one watches. Set once, before the link is handed out. */
    internal var tally: LinkTally = LinkTally.Off
        private set

    /**
     * How long a frame handler may hold the connection's thread before it is reported as [StepHeld]: the config's [SlowStep],
     * in nanoseconds; never ([Long.MAX_VALUE]) unless an observer watches. Set with the tally, before the link is handed out.
     */
    var heldBoundNanos: Long = Long.MAX_VALUE
        private set

    /**
     * Counts this link's bytes from now on, and tells its end to [watch] as about [at], on [layer], when it closes. When the link's memory is a
     * [BufferSeat], it is named [at] too, and what it still holds out is told right after the end.
     */
    fun observe(
        watch: Watch,
        at: Where.Link,
        layer: Layer<SocketObserved>,
        slowStep: SlowStep = SlowStep.Allowed,
    ) {
        if (watch !is Watch.On) return
        heldBoundNanos =
            when (slowStep) {
                is SlowStep.Over -> slowStep.bound.inWholeNanoseconds
                SlowStep.Allowed -> Long.MAX_VALUE
            }
        BufferSeat.name(memory, at)
        tally = LinkTally.On(LinkEnd(marks).also { it.arm(watch, at) }, memory, watch, at, layer)
        attached()
        hearOfTheLoop()
    }

    private var servedOn: LoopTells = LoopTells.NoLoop

    /** The loop that serves this link from now on tells its observer, when one watches, that it is stuck. Before the link is handed out. */
    fun servedBy(loop: LoopTells) {
        servedOn = loop
        hearOfTheLoop()
    }

    private fun hearOfTheLoop() {
        val counted = tally
        if (counted !is LinkTally.On || servedOn === LoopTells.NoLoop || !counted.watch.wants(counted.layer, Level.Problem)) return
        counted.loop.exchange(servedOn.tell(this)).stopped()
        // It may have ended meanwhile, and the end has dropped the ticket before this one.
        if (ended.load() != null) counted.loop.load().stopped()
    }

    override fun stuck(report: StuckLoop) {
        val counted = tally
        if (counted is LinkTally.On) counted.end.tell { at -> StuckInTcp(report, at) }
    }

    @Volatile
    private var sendsEnd: LinkLoss = LinkLoss.NotSeen

    override fun sendsFoundTheEnd(end: End) {
        if (sendsEnd == LinkLoss.NotSeen) sendsEnd = LinkLoss.Seen(end)
    }

    override val endFoundBySends: LinkLoss get() = sendsEnd

    /** Whether an observer watches this connection, so the owner of its queue takes a kernel snapshot only then. */
    val watched: Boolean get() = tally is LinkTally.On

    /** [unsent] bytes were in the kernel's queue: kept for the connection's peak when watched. */
    fun unsentSeen(unsent: Long) {
        val counted = tally
        if (counted is LinkTally.On) counted.noteUnsent(unsent)
    }

    /** [by] asked the link to close, and it waits for [waits]: told once to the observer, when one watches. */
    fun closeAsked(
        by: CloseAsker,
        waits: CloseWaits,
    ) {
        val counted = tally
        if (counted is LinkTally.On && counted.asked.compareAndSet(expectedValue = false, newValue = true)) {
            counted.watch.tell(counted.layer, Level.Info) { SocketCloseAsked(counted.at, by, waits) }
        }
    }

    /** Our end said goodbye as [outcome] says: told to the observer, one check when nobody watches. */
    fun goodbye(outcome: GoodbyeOutcome) {
        val counted = tally
        if (counted is LinkTally.On) counted.end.tell { at -> Goodbye(outcome, counted.bytesOut.load().bytes, at) }
    }

    /**
     * A loop callback (see `receiveFrames`) held its thread for [held], over the [bound] it is allowed: told to the observer as
     * [StepHeld] at [StepSite.LoopCallback], nothing when none watches.
     */
    fun loopCallbackHeld(
        held: kotlin.time.Duration,
        bound: kotlin.time.Duration,
    ) {
        val counted = tally
        if (counted is LinkTally.On) counted.end.tell { at -> StepHeld(StepSite.LoopCallback, held, bound, at) }
    }

    /** The loop that serves this link ran a deadline late ([report]): told to the observer as [LoopLate], nothing when none watches. */
    override fun late(report: LateLoop) {
        val counted = tally
        if (counted is LinkTally.On) counted.end.tell { at -> LoopLate(report.late, report.bound, at) }
    }

    /** [count] bytes of replies left through `receiveFrames`: counted as sent for the observer, as the send verbs count theirs. */
    fun repliesSent(count: Long) {
        val counted = tally
        if (counted is LinkTally.On) {
            counted.bytesOut.addAndFetch(count).let { }
            counted.writes.addAndFetch(1L).let { }
        }
    }

    /** The link's handler threw [cause]: its end is [End.Threw], told now, before the close that follows. */
    fun threw(cause: Throwable) {
        val counted = tally
        if (counted is LinkTally.On) counted.told(End.Threw(cause))
    }

    override fun failureOf(thrown: Throwable): TransferFailed? {
        val failure = (thrown as? TransportException)?.asFailure(ourSide) ?: return null
        val told = hook.load()
        return if (told is OnNetwork) told.named(failure) else failure
    }

    override fun closed(end: End) {
        val on = hook.load()
        val how = if (on is OnNetwork) on.lostOr(end) else end
        val counted = tally
        if (counted is LinkTally.On) counted.told(how)
        if (ended.compareAndSet(null, how)) runHook(how)
        if (counted is LinkTally.On) counted.loop.load().stopped()
    }

    /** The hook runs once. One of a chosen network stays, as it says how the link ended to whoever reads later. */
    private fun runHook(end: End) {
        val then = hook.load()
        if (then is OnNetwork) {
            then.over(end)
            return
        }
        val run = hook.exchange(NoHook)
        // Only [onEnded] fills it otherwise.
        @Suppress("UNCHECKED_CAST")
        if (run !== NoHook) (run as (End) -> Unit)(end)
    }

    override fun ourEnd(): End = hook.load().let { if (it is OnNetwork) it.lostOr(LinkFailures.weClosed) else LinkFailures.weClosed }

    private val ended = AtomicReference<End?>(null)

    /** [NoHook], what [onEnded] runs, or an [OnNetwork] that runs it: one field, as a connection with neither pays for neither. */
    private val hook = AtomicReference<Any>(NoHook)

    /** This link's connection was put on [network] by its choice: a loss of it names the network from now on. Before [onEnded]. */
    fun putOn(network: OnNetwork) {
        hook.store(network)
        ended.load()?.let(network::over)
    }

    /** [then] hears each VPN that comes up beside the network this link was put on ([OnNetwork.whenBesideVpn]); nothing for a link the system routes. */
    fun whenBesideVpn(then: (ConnectionNetwork, VpnSeen) -> Unit) {
        val on = hook.load()
        if (on is OnNetwork) on.whenBesideVpn(then)
    }

    /** A VPN, or what may be one, came up beside [network], which this link is on: told to the observer, nothing when none watches. */
    fun besideVpn(
        network: ConnectionNetwork,
        vpn: VpnSeen,
    ) {
        val counted = tally
        if (counted is LinkTally.On) counted.end.tell { at -> BesideVpn(network, vpn, at) }
    }

    /**
     * Runs [then] once, when this link is over (its final close ran), with how it ended; at once, on the caller's thread, when it
     * already is. One hook: the connection's owner. Any thread; [then] must not suspend or block.
     */
    fun onEnded(then: (End) -> Unit) {
        val first = hook.load()
        hook.store(if (first is OnNetwork) first.before(then) else then)
        // The end may have come between the two steps: whoever takes the hook runs it, so it runs once.
        val over = ended.load()
        if (over != null) runHook(over)
    }

    /** Told once [observe] has set the tally: what a transport's own subclass does when an observer is attached. */
    protected open fun attached() {}

    /** What this link's facts are named by, once an observer watches it. */
    val observedAt: Where.Link? get() = (tally as? LinkTally.On)?.at

    /**
     * [bytes], an owned read's, counted when an observer watches. Called inside the transport's read, after its own
     * resumption: counting here in [owned] measured +128 B a read under C2, observed or not (the read gains a frame).
     */
    override fun counted(bytes: ReadBuffer) {
        val counted = tally
        if (counted is LinkTally.On) {
            counted.bytesIn.addAndFetch(bytes.remaining().toLong()).let { }
            counted.reads.addAndFetch(1L).let { }
        }
    }

    /** What this link counted so far, or [LinkCounted.Off] when no observer watches it. Any thread. */
    fun counted(): LinkCounted {
        val counted = tally
        return if (counted is LinkTally.On) {
            LinkCounted.On(counted.bytesIn.load().bytes, counted.bytesOut.load().bytes, counted.reads.load(), counted.writes.load())
        } else {
            LinkCounted.Off
        }
    }

    /** [count] bytes were handed to the link by a send, once each however the write went: a transport that records its writes overrides it. */
    open fun wrote(count: Long) {}

    /** Who watches this link, for a transport's own facts of it (TCP's unsent limit): [LinkWatch.Unwatched] unless an observer does. */
    val linkWatch: LinkWatch get() = (tally as? LinkTally.On)?.view ?: LinkWatch.Unwatched
}

private object NoHook

/**
 * The network a connection was put on, as its reads and writes tell of it ([SocketReads.putOn]): once the connection [lost] it, that is what they answer.
 * Only a connection with a choice of networks has one.
 */
@InternalSocketApi
class OnNetwork(
    val hold: NetworkHold,
) {
    private sealed interface Standing {
        data object On : Standing

        class Lost(
            val end: End.Lost,
        ) : Standing
    }

    private val standing = AtomicReference<Standing>(Standing.On)
    private val next = AtomicReference<(End) -> Unit>(nobody)
    private val released = AtomicBoolean(false)

    /** As long as the link: its watch ends with it, also one that starts after the end. */
    private val life = Job()

    internal fun before(then: (End) -> Unit): OnNetwork = also { it.next.store(then) }

    /** Each VPN that came up beside the network: the link goes on there, and nothing new is to begin on it. */
    private val beside = LastSaid<VpnSeen>()

    /**
     * Watches the network until the link is over. A VPN that comes up beside it, which the link may not go around, is [told], once for each, and ends nothing.
     * When the device left the network, [end] ends the link: it cannot move. Its reads and writes then answer [TransportFailure.Closed.NetworkLost].
     */
    fun watchOn(
        dispatcher: CoroutineDispatcher,
        told: (ConnectionNetwork, VpnSeen) -> Unit,
        end: suspend () -> Unit,
    ) {
        CoroutineScope(dispatcher + life).launch(CoroutineName("chosen-network"), CoroutineStart.UNDISPATCHED) {
            var stands: NetworkStands = NetworkStands.Yet
            var last: NetworkStands = NetworkStands.Yet
            while (true) {
                stands = hold.changed(stands)
                when (val now = stands) {
                    NetworkStands.Yet -> Unit
                    is NetworkStands.BesideVpn -> {
                        // The same VPN, off and on again, is no news.
                        if (now != last) {
                            told(network, now.vpn)
                            beside.say(now.vpn)
                        }
                        last = now
                    }
                    is NetworkStands.Ended -> {
                        val _ = lost(now.why)
                        return@launch end()
                    }
                }
            }
        }
    }

    /**
     * [then] hears the network and each VPN that comes up beside it, now of the last one if one did ([NetworkStands.BesideVpn]): on any thread, and it must not
     * wait. One listener: whoever the link was handed to.
     */
    internal fun whenBesideVpn(then: (ConnectionNetwork, VpnSeen) -> Unit) = beside.whenSaid { then(network, it) }

    private val network: ConnectionNetwork
        get() =
            hold.route.network.traits
                .asConnectionNetwork()

    /** The network is over for the connection, for [why]; whoever says so ends the connection next. The first word stands. */
    fun lost(why: NetworkEnd): End.Lost {
        val mine =
            Standing.Lost(
                TransportFailure.Closed
                    .NetworkLost(network, why)
                    .asEnd(),
            )
        if (standing.compareAndSet(Standing.On, mine)) return mine.end
        return when (val first = standing.load()) {
            is Standing.Lost -> first.end
            Standing.On -> mine.end
        }
    }

    /** What the network's loss was told as, or [end] when it was not lost. */
    fun lostOr(end: End): End =
        when (val now = standing.load()) {
            is Standing.Lost -> now.end
            Standing.On -> end
        }

    /** [failure], or the loss of the network when that is what it came of: said before, or the system's own word that the device left it. */
    internal fun named(failure: TransferFailed): TransferFailed {
        val now = standing.load()
        if (now is Standing.Lost) return now.end
        if (failure !is End.Lost || failure.cause !== LossCause.Unnamed) return failure
        return when (failure.why) {
            LossKind.NetworkGone, LossKind.DestroyedByOs, LossKind.PeerUnanswered ->
                when (val stands = hold.now()) {
                    is NetworkStands.Ended -> lost(stands.why)
                    NetworkStands.Yet, is NetworkStands.BesideVpn -> failure
                }
            else -> failure
        }
    }

    /** The link is over, with [end], or was never made. */
    fun over(end: End) {
        if (released.compareAndSet(expectedValue = false, newValue = true)) hold.release()
        life.cancel()
        next.exchange(nobody)(end)
    }

    private companion object {
        val nobody: (End) -> Unit = {}
    }
}

/** Whether an observer watches a link: told to by `watch.tell(layer, level) { ... }` with [Watched.at], building nothing otherwise. */
@InternalSocketApi
sealed interface LinkWatch {
    data object Unwatched : LinkWatch

    class Watched(
        val watch: Watch.On,
        val at: Where.Link,
    ) : LinkWatch
}

/** What a link counted for its observer: nothing ([Off], no observer watches), or its bytes and operations each way. */
@InternalSocketApi
sealed interface LinkCounted {
    data object Off : LinkCounted

    class On(
        val bytesIn: ByteCount,
        val bytesOut: ByteCount,
        val reads: Long,
        val writes: Long,
    ) : LinkCounted
}

/** What an observed link counts: nothing ([Off]), or its bytes each way and its [end]. */
internal sealed class LinkTally {
    object Off : LinkTally()

    class On(
        val end: LinkEnd,
        val memory: BufferFactory,
        val watch: Watch.On,
        val at: Where.Link,
        val layer: Layer<SocketObserved>,
    ) : LinkTally() {
        val view: LinkWatch.Watched = LinkWatch.Watched(watch, at)

        /** Whether a close was asked of this link already: it is told once. */
        val asked = AtomicBoolean(false)

        /** Its place among those that hear of the loop that serves it. */
        val loop = AtomicReference(GaugeTicket { })

        val bytesIn = AtomicLong(0L)
        val bytesOut = AtomicLong(0L)
        val reads = AtomicLong(0L)
        val writes = AtomicLong(0L)

        /** The most unsent bytes the kernel held for this link, as its seat saw them. */
        private val peakUnsent = AtomicLong(0L)

        fun noteUnsent(unsent: Long) {
            while (true) {
                val seen = peakUnsent.load()
                if (unsent <= seen || peakUnsent.compareAndSet(seen, unsent)) return
            }
        }

        /** The link ended with [end]: told once, with the counts so far. */
        fun told(end: End) {
            this.end.end(end, bytesIn.load(), bytesOut.load(), peakUnsent.load())
            BufferSeat.finish(memory)
        }
    }
}

/** The scoped reads of a socket that answers [source]'s buffers. */
@Suppress("ktlint:standard:function-naming")
@InternalSocketApi
fun ScopedReads(
    source: ChunkReads,
    leases: LeaseTable = Leases,
    unreadBound: ByteCount = DEFAULT_MAX_FRAME_BYTES,
): SocketReads = SocketReads(source, leases, unreadBound)

/** The scoped reads of a socket that answers [source]'s buffers, its bounded waits measured on [clock]. */
@Suppress("ktlint:standard:function-naming")
@InternalSocketApi
fun ScopedReads(
    source: ChunkReads,
    leases: LeaseTable,
    unreadBound: ByteCount,
    clock: Clock,
    memory: BufferFactory = BufferPool.io,
): SocketReads = SocketReads(source, leases, unreadBound, clock, memory)

/** The app asked this socket's link to close, waiting for [waits]: told to the observer of a watched [SocketReads], else nothing. */
@InternalSocketApi
fun com.ditchoom.io.ScopedReads.askedClose(
    waits: CloseWaits,
    by: CloseAsker = CloseAsker.App,
) {
    // The end is ours from the ask, before anything told or waited for: a read that meets the peer's cut meanwhile answers ours.
    if (this is ChunkedReads) closing()
    if (this is SocketReads) closeAsked(by, waits)
}

/**
 * The app's graceful close of a socket whose link is [this] and whose reads are [reads]: what is owed leaves first, in the
 * background, and then [closeNow] closes the link; with nothing owed it closes at once. The ask is told to the observer of
 * [reads] before the background close can start, with what the close waits for.
 */
@InternalSocketApi
suspend fun com.ditchoom.io.ScopedSends.closeGracefully(
    reads: com.ditchoom.io.ScopedReads,
    policy: com.ditchoom.io.Deadline,
    closeNow: suspend () -> Unit,
) {
    if (closeAfterFlush(policy, owed = { reads.askedClose(CloseWaits.OwedWrites) }, then = closeNow)) return
    reads.askedClose(CloseWaits.Nothing)
    closeNow()
}
