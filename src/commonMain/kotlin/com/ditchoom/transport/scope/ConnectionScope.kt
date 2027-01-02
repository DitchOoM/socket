@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, ExperimentalContracts::class)

package com.ditchoom.transport

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.sansio.tell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Owns connections, servers, links and pools. Everything opened on it ends when it ends: [shutdown], the end of the
 * [CoroutineScope] it was made from, or the end of a [connectionScope] block. No `@DslMarker`: a connection's block must be
 * able to open on its owner.
 *
 * ```kotlin given="host: String, port: Int, serviceScope: CoroutineScope"
 * connectionScope { connectTcp(Dial(host, port), TlsConfig.Default) }  // ends with the block, gracefully, and waits
 * val net = ConnectionScope(serviceScope)                  // a stored owner
 * net.shutdown(Shutdown.Graceful(5.seconds))               // Clean, or Incomplete with what did not arrive
 * ```
 */
class ConnectionScope private constructor(
    given: TransportConfig,
    /** What a throw in a block or handler opened here cuts, unless the open says otherwise. */
    val onThrow: OnThrow,
    /** How everything ends when the coroutine scope this was made from ends: in the background. */
    val whenScopeEnds: Shutdown,
    birth: ScopeState,
    private val parent: ConnectionScope?,
) {
    /** A stored owner of [scope]: when [scope] ends (its coroutines finished), everything on it ends as [whenScopeEnds] says, in the background. */
    constructor(
        scope: CoroutineScope,
        config: TransportConfig = TransportConfig.Default,
        onThrow: OnThrow = OnThrow.Cut,
        whenScopeEnds: Shutdown = Shutdown.Graceful(),
    ) : this(config, onThrow, whenScopeEnds, ScopeState.Open, null) {
        val job = scope.coroutineContext[Job]
        if (job != null) tie.store(job.invokeOnCompletion { begin(whenScopeEnds, EndMode.Asked(whenScopeEnds), ScopeEnd.Cancelled, null) })
    }

    /**
     * The config every open on this owner uses unless the open names its own: [given], with a [Releases] of this owner's own, so that what the
     * opens give back (a connection no interceptor answered) ends with this owner, within the bound of its end.
     */
    val config: TransportConfig = given.withOwnReleases()

    private val serial = serials.fetchAndAdd(1L)
    private val table = SlotTable()
    private val current = AtomicReference(birth)
    private val done = CompletableDeferred<ShutdownReport>()
    private val tie = AtomicReference<DisposableHandle?>(null)
    private val inParent = AtomicReference<Placed?>(null)

    /** Where this owner's ending work runs: the config's [TransportConfig.endWork]. */
    private val closers = CoroutineScope(SupervisorJob() + config.endWork + CoroutineName("scope-closers"))

    init {
        if (birth is ScopeState.Ended) {
            table.seal()
            done.complete(birth.report)
        }
    }

    /** Open, ending (and how), or ended (and what it reported). */
    val state: ScopeState get() = current.load()

    /** What this owner's endpoints hold open, summed: the sockets not yet closed and the connections not yet released. */
    @InternalSocketApi
    val facts: ScopeCounts = ScopeCounts()

    /** What this owner's facts are named by (`scope#3`). */
    private val at: Where get() = Where.Session("scope#$serial")

    /** A child owner: ends when this one ends, and on its own [shutdown] or [drain]. Never implied. */
    fun group(
        config: TransportConfig = this.config,
        onThrow: OnThrow = this.onThrow,
    ): ConnectionScope = makeChild(config, onThrow)

    /**
     * Ends everything on this owner [how], waits, and says what did not arrive. Called again, or from another coroutine: one
     * shutdown, the same report; the nearer limit wins and [Shutdown.Immediate] overtakes [Shutdown.Graceful]. A caller that
     * is cancelled leaves; the shutdown goes on.
     */
    suspend fun shutdown(how: Shutdown = Shutdown.Graceful()): ShutdownReport {
        begin(how, EndMode.Asked(how), ScopeEnd.ShutdownCalled, null)
        return done.await()
    }

    /**
     * Ends every connection gracefully, spread evenly over [over] (oldest first), each within [each]'s limit. Opens are
     * refused at once. Ends after at most [over] plus [each]'s limit. Called on an owner that is already ending, it waits for
     * that end.
     */
    suspend fun drain(
        over: Duration,
        each: Shutdown.Graceful = Shutdown.Graceful(),
    ): ShutdownReport {
        begin(each, EndMode.Asked(each), ScopeEnd.Drained, over)
        return done.await()
    }

    /** Waits for this owner's end, however it came, and answers its report. */
    suspend fun awaitEnd(): ShutdownReport = done.await()

    // ---- the seam the transports open through ---------------------------------------------------------------------

    /** Why an open must not go on, or null while this owner is open: checked before anything is dialled. Lock-free. */
    @EngineApi
    fun refusal(): ScopeEnded? =
        when (val now = current.load()) {
            ScopeState.Open -> null
            is ScopeState.Ending -> ScopeEnded(now.by)
            is ScopeState.Ended -> ScopeEnded(now.by)
        }

    /**
     * Takes [owned] onto this owner after it was dialled: its place, which it must [leave] when it ends on its own, or null when
     * the owner began ending since the open's first check. Then the owner never ends it, and [refuse] answers the open. With a place it is
     * the owner's to end, which may be under way already: whatever its end waits for must run.
     */
    @EngineApi
    fun admit(owned: Owned): Placed? = table.add(owned)

    /**
     * Ends [owned], which [admit] refused, at once, and answers what the open answers: [ScopeEnded]. Nobody else ends it, and nothing
     * waits for it.
     */
    @EngineApi
    suspend fun refuse(owned: Owned): ScopeEnded {
        val by = refusal()?.by ?: ScopeEnd.ShutdownCalled
        try {
            owned.endImmediately(by, UnfinishedWhy.Immediate)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // The connection never reached the app: a close that fails changes nothing for the caller.
        }
        return ScopeEnded(by)
    }

    /**
     * The `onDrain` of [item], one of this owner's connections, threw [cause]: told to the observer as [ScopeDrainThrew]. The
     * connection's graceful end follows either way.
     */
    @InternalSocketApi
    fun drainThrew(
        item: Where.Link,
        cause: Throwable,
    ) {
        config.watch.tell(Scopes, Level.Warning) { ScopeDrainThrew(at, item, cause) }
    }

    /** [held] ended on its own: its place is free again. Nothing when the owner's end already took it. */
    @EngineApi
    fun leave(held: Placed) {
        table.leave(held)
    }

    /**
     * [held] ended on its own with [end]: its place is free again, and what it left is told. False when the owner's end took it before: nothing was
     * told then, and the owner hears [end] from [held] alone, as the answer to the end it asks for.
     */
    @InternalSocketApi
    fun leave(
        held: Placed,
        end: ShutdownReport,
    ): Boolean {
        val left = table.leave(held)
        if (left) tellUnfinished(end)
        return left
    }

    // ---- ending ---------------------------------------------------------------------------------------------------

    private fun makeChild(
        config: TransportConfig,
        onThrow: OnThrow,
    ): ConnectionScope {
        val child = ConnectionScope(config, onThrow, Shutdown.Graceful(), ScopeState.Open, this)
        val placed = admit(ChildOwned(child))
        if (placed != null) {
            child.inParent.store(placed)
            return child
        }
        // Opening on an owner that is ending: the child exists, already ended, and every open on it answers ScopeEnded.
        val by = refusal()?.by ?: ScopeEnd.ShutdownCalled
        return ConnectionScope(
            config,
            onThrow,
            Shutdown.Graceful(),
            ScopeState.Ended(ShutdownReport.Clean.Confirmed, ScopeEnd.ParentEnded(by)),
            this,
        )
    }

    /**
     * Starts the end, or makes a running one stricter: what an immediate one cuts of that says [overtaken]. The one place that moves [current] off
     * [ScopeState.Open].
     */
    private fun begin(
        how: Shutdown,
        mode: EndMode,
        by: ScopeEnd,
        spread: Duration?,
        overtaken: UnfinishedWhy = UnfinishedWhy.Overtaken,
    ) {
        while (true) {
            when (val now = current.load()) {
                ScopeState.Open -> {
                    val next = ScopeState.Ending(how, by, Run(mode, spread, config.clocks.monotonic.now()))
                    if (current.compareAndSet(now, next)) {
                        // Sealed on the caller's step: from here no dialled connection is taken onto this owner.
                        table.seal()
                        when (how) {
                            Shutdown.Immediate -> next.run.cutoff.complete(UnfinishedWhy.Immediate)
                            // A drain's last one starts within its spread, and has its own limit from there.
                            is Shutdown.Graceful -> arm(next.run, how.within + (spread ?: Duration.ZERO))
                        }
                        // Nothing ends [closers], so this always runs.
                        @Suppress("LAUNCH_WITHOUT_END")
                        closers.launch(CoroutineName("scope-closer")) { runEnd(next) }
                        return
                    }
                }
                is ScopeState.Ending -> return escalate(how, overtaken)
                is ScopeState.Ended -> return
            }
        }
    }

    /** The end that runs goes on as [how] says when that is the nearer one, whoever else moves it at the same time. */
    private fun escalate(
        how: Shutdown,
        overtaken: UnfinishedWhy,
    ) = current.overtaken(how) { run ->
        when (how) {
            Shutdown.Immediate -> run.cutoff.complete(overtaken).let { }
            is Shutdown.Graceful -> arm(run, how.within)
        }
    }

    /** At [within] from now, whatever is still ending is cut: the first limit to pass wins. An infinite one never does. */
    private fun arm(
        run: Run,
        within: Duration,
    ) {
        if (within.isInfinite()) return
        val clock = config.clocks.monotonic
        // Read here, on the caller's step, not in the background: the limit counts from the call.
        val deadline = clock.now().after(within)
        closers.launch(run.timers) {
            clock.sleepUntil(deadline)
            run.cutoff.complete(UnfinishedWhy.LimitReached)
        }
    }

    private suspend fun runEnd(ending: ScopeState.Ending) {
        val run = ending.run
        val clock = config.clocks.monotonic
        val began = run.began
        val how = ending.how
        val taken = table.takeAll()
        config.watch.tell(Scopes, Level.Info) { ScopeShutdownAsked(at, how, ending.by, taken.size) }
        closers.launch(run.timers) {
            clock.sleepUntil(Nanos(began.raw + STILL_WAITING_AFTER.inWholeNanoseconds))
            config.watch.tell(Scopes, Level.Warning) { ScopeStillEnding(at, STILL_WAITING_AFTER) }
        }
        val ends = endAll(run, ending.by, taken)
        // What the opens gave back and still runs: until this end cuts what is left, whoever moved that nearer meanwhile.
        config.releases.endBy(run.cutoff)
        val unfinished = ArrayList<Unfinished>()
        var unseen = 0
        for (end in ends) {
            unfinished.addAll(end.unfinishedList)
            unseen += end.unseenCount
        }
        val report = shutdownReportOf(unfinished, unseen)
        current.store(ScopeState.Ended(report, ending.by))
        val took = (clock.now().raw - began.raw).nanoseconds
        // Clean (Confirmed or HandedOver) is the normal end and is told as such; only a report with something missing is a warning.
        config.watch.tell(Scopes, if (report is ShutdownReport.Clean) Level.Info else Level.Warning) {
            ScopeShutdownEnded(at, unfinished.size, unseen, took)
        }
        run.timers.cancel()
        tie.exchange(null)?.dispose()
        parent?.let { p -> inParent.load()?.let { p.leave(it) } }
        done.complete(report)
    }

    /** Ends every taken one, in parallel, starting them in a fixed order; none waits for another. */
    private suspend fun endAll(
        run: Run,
        by: ScopeEnd,
        taken: List<Placed>,
    ): List<ShutdownReport> {
        val mode = run.mode
        val spread = run.spread
        // A shutdown starts the newest first and the nested scopes before the connections; a drain goes oldest first.
        val order =
            if (spread != null) taken else taken.sortedWith(compareBy<Placed> { it.owned !is ChildOwned }.thenByDescending { it.sequence })
        return coroutineScope {
            val pending = ArrayList<Deferred<ShutdownReport>>(order.size)
            val clock = config.clocks.monotonic
            val first = run.began
            for ((i, held) in order.withIndex()) {
                if (spread != null && i > 0) {
                    val start = Nanos(first.raw + spread.inWholeNanoseconds * i / order.size)
                    // The point in time is waited for, not a duration made from a look at the clock: whatever passes between that look and the
                    // timer's own is not waited for on top. An end that overtook this one waits for nobody's turn, and no timer is left.
                    val turn = async(start = CoroutineStart.UNDISPATCHED) { clock.sleepUntil(start) }
                    select {
                        turn.onAwait { }
                        run.cutoff.onAwait { }
                    }
                    turn.cancelAndJoin()
                }
                // Started before the next is: the order of the starts is the order above, on any dispatcher.
                pending.add(async(start = CoroutineStart.UNDISPATCHED) { endOne(held, run, by, mode) })
            }
            pending.map { it.await() }
        }
    }

    private suspend fun endOne(
        held: Placed,
        run: Run,
        by: ScopeEnd,
        mode: EndMode,
    ): ShutdownReport {
        val owned = held.owned
        val end =
            try {
                when (mode) {
                    is EndMode.Asked ->
                        when (val how = mode.how) {
                            Shutdown.Immediate -> owned.endImmediately(by, UnfinishedWhy.Immediate)
                            // A drain's limit counts from each one's own start; a shutdown's, from its call.
                            is Shutdown.Graceful ->
                                bounded(owned, run, by, if (run.spread != null) how.within else null) { it.endGracefully(by, how.within) }
                        }
                    EndMode.AfterThrow -> bounded(owned, run, by, null) { it.endAfterThrow(by) }
                }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                CloseFailedUnfinished.end(owned.at, e)
            } catch (t: Throwable) {
                CloseFailedUnfinished.end(owned.at, t)
            }
        table.finish(held)
        config.watch.tell(Scopes, if (end is ShutdownReport.Clean) Level.Info else Level.Warning) {
            ScopeItemEnded(at, owned.at, end.unfinishedList.size, end.unseenCount, end.unfinishedList.firstOrNull()?.why)
        }
        tellUnfinished(end)
        return end
    }

    /** Each thing [end] left, in its own typed account: one fact per thing, built only when somebody watches. */
    private fun tellUnfinished(end: ShutdownReport) {
        for (one in end.unfinishedList) config.watch.tell(Scopes, Level.Warning) { ScopeUnfinishedTold(at, one) }
    }

    /**
     * [graceful] until the owner's limit passes or an immediate end overtakes it; then it is cancelled and [Owned.endImmediately] runs. One that
     * still answered beside the cut did the work, and its answer is the only place that says what was left.
     */
    private suspend fun bounded(
        owned: Owned,
        run: Run,
        by: ScopeEnd,
        itemLimit: Duration?,
        graceful: suspend (Owned) -> ShutdownReport,
    ): ShutdownReport =
        supervisorScope {
            val own = CompletableDeferred<UnfinishedWhy>()
            if (itemLimit != null && itemLimit.isFinite()) {
                val clock = config.clocks.monotonic
                val deadline = clock.now().after(itemLimit)
                closers.launch(run.timers) {
                    clock.sleepUntil(deadline)
                    own.complete(UnfinishedWhy.LimitReached)
                }
            }
            val answered = CompletableDeferred<ShutdownReport>()
            val attempt = async(start = CoroutineStart.UNDISPATCHED) { graceful(owned).also { answered.complete(it) } }
            val cut: UnfinishedWhy? =
                select {
                    attempt.onAwait { null }
                    run.cutoff.onAwait { it }
                    own.onAwait { it }
                }
            if (cut == null) {
                attempt.await()
            } else {
                // The graceful end has unwound before the immediate one starts: two ends never run at once from here.
                attempt.cancelAndJoin()
                if (answered.isCompleted) answered.await() else owned.endImmediately(by, cut)
            }
        }

    /** The pieces of one end that outlive nobody: its mode, its limit's [cutoff] and the timers that fire it. */
    internal class Run(
        val mode: EndMode,
        val spread: Duration?,
        /** The clock's reading when the end began: what a drain's spread and the still-waiting report count from. */
        val began: Nanos,
    ) {
        /** Completed by the first of: a limit passing, an immediate end overtaking. What is left is cut as it says. */
        val cutoff = CompletableDeferred<UnfinishedWhy>()

        /** The timers of the limits armed for this end; cancelled when it is over. */
        val timers = Job()
    }

    /** What one end does to each thing. */
    internal sealed interface EndMode {
        class Asked(
            val how: Shutdown,
        ) : EndMode

        /** The block threw: each thing ends as its own [OnThrow] says. */
        data object AfterThrow : EndMode
    }

    /** A nested owner or group, held by its parent like a connection: it ends as the parent ends it. */
    private class ChildOwned(
        val child: ConnectionScope,
    ) : Owned {
        override val at: Where.Link get() = Where.Link("scope#${child.serial}")
        override val onThrow: OnThrow get() = child.onThrow

        override suspend fun endGracefully(
            by: ScopeEnd,
            within: Duration,
        ): ShutdownReport = child.endFor(EndMode.Asked(Shutdown.Graceful(within)), Shutdown.Graceful(within), ScopeEnd.ParentEnded(by))

        override suspend fun endImmediately(
            by: ScopeEnd,
            why: UnfinishedWhy,
        ): ShutdownReport = child.endFor(EndMode.Asked(Shutdown.Immediate), Shutdown.Immediate, ScopeEnd.ParentEnded(by), why)

        override suspend fun endAfterThrow(by: ScopeEnd): ShutdownReport =
            child.endFor(EndMode.AfterThrow, Shutdown.Graceful(), ScopeEnd.ParentEnded(by))
    }

    private suspend fun endFor(
        mode: EndMode,
        how: Shutdown,
        by: ScopeEnd,
        overtaken: UnfinishedWhy = UnfinishedWhy.Overtaken,
    ): ShutdownReport {
        begin(how, mode, by, null, overtaken)
        return done.await()
    }

    // ---- the block forms --------------------------------------------------------------------------------------------

    internal suspend fun <R> runBlock(
        whenCancelled: Shutdown,
        block: suspend ConnectionScope.() -> R,
    ): R {
        val result =
            try {
                block()
            } catch (e: CancellationException) {
                // The caller leaves at once; the goodbye goes on in the background, within the limit.
                begin(whenCancelled, EndMode.Asked(whenCancelled), ScopeEnd.Cancelled, null)
                throw e
            } catch (t: Throwable) {
                begin(Shutdown.Graceful(), EndMode.AfterThrow, ScopeEnd.BlockThrew, null)
                throw t
            }
        begin(Shutdown.Graceful(), EndMode.Asked(Shutdown.Graceful()), ScopeEnd.BlockReturned, null)
        try {
            done.await()
        } catch (e: CancellationException) {
            begin(whenCancelled, EndMode.Asked(whenCancelled), ScopeEnd.Cancelled, null)
            throw e
        }
        return result
    }

    internal companion object {
        private val serials = AtomicLong(0L)

        /** A shutdown still going after this long is told to the observer as a wait. */
        private val STILL_WAITING_AFTER: Duration = 30.seconds

        fun forBlock(
            config: TransportConfig,
            onThrow: OnThrow,
        ): ConnectionScope = ConnectionScope(config, onThrow, Shutdown.Graceful(), ScopeState.Open, null)
    }
}

/** An [Unfinished] for a close that threw: the one thing an owner can say about a connection it knows nothing of. */
private class CloseFailedUnfinished(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
) : Unfinished {
    /** What is told of a close that threw is its [why], which the fact carries. */
    override fun describe(out: FactWriter) = Unit

    companion object {
        fun end(
            at: Where.Link,
            cause: Throwable,
        ): ShutdownReport = shutdownReportOf(CloseFailedUnfinished(at, UnfinishedWhy.CloseFailed(End.Threw(cause))))
    }
}

/** [block] with a new owner; when [block] returns, everything opened on it ends gracefully, and this waits for that. */
suspend fun <R> connectionScope(
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    whenCancelled: Shutdown = Shutdown.Graceful(),
    block: suspend ConnectionScope.() -> R,
): R {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    return ConnectionScope.forBlock(config, onThrow).runBlock(whenCancelled, block)
}

/** A nested owner: a child of this one, with its settings unless named. Ends first; this owner's shutdown ends it too. */
suspend fun <R> ConnectionScope.connectionScope(
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    whenCancelled: Shutdown = Shutdown.Graceful(),
    block: suspend ConnectionScope.() -> R,
): R {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    val child = group(config, onThrow)
    return child.runBlock(whenCancelled, block)
}

/** Open, ending (and how), or ended (and what it reported). */
sealed interface ScopeState {
    data object Open : ScopeState

    @Value
    class Ending internal constructor(
        val how: Shutdown,
        val by: ScopeEnd,
        internal val run: ConnectionScope.Run,
    ) : ScopeState {
        override fun toString(): String = "Ending($how, $by)"
    }

    @Value
    class Ended internal constructor(
        val report: ShutdownReport,
        val by: ScopeEnd,
    ) : ScopeState {
        override fun toString(): String = "Ended($report, $by)"
    }
}

/** The end under way goes on as [how] says, and [moved] hears its run, when that is nearer than what it goes by: two that come at once leave the nearer. */
internal inline fun AtomicReference<ScopeState>.overtaken(
    how: Shutdown,
    moved: (ConnectionScope.Run) -> Unit,
) {
    while (true) {
        val now = load()
        if (now !is ScopeState.Ending || !how.nearerThan(now.how)) return
        if (compareAndSet(now, ScopeState.Ending(how, now.by, now.run))) return moved(now.run)
    }
}

internal fun Shutdown.nearerThan(running: Shutdown): Boolean =
    when (running) {
        Shutdown.Immediate -> false
        is Shutdown.Graceful ->
            when (this) {
                Shutdown.Immediate -> true
                is Shutdown.Graceful -> within < running.within
            }
    }
