@file:OptIn(ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.ObserverLane
import com.ditchoom.sansio.RecorderWorker
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Runs each observer lane's drain on [Dispatchers.Default]: never on a loop, the caller or a main thread. What an observer
 * throws is not caught: it fails that one job and goes, with its own stack, to the uncaught route of the thread it was
 * delivered on ([uncaughtOnThisThread]), never to a coroutine handler that might keep it.
 */
@InternalSocketApi
object ObserverDrains : DrainStart, RecorderWorker {
    private val scope =
        CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineName("observer") +
                CoroutineExceptionHandler { _, thrown -> uncaughtOnThisThread(thrown) },
        )

    override fun start(lane: ObserverLane) {
        scope.launch { lane.drain() }
    }

    /**
     * The drains of a config whose ending work runs on [work]: these, unless a simulation gave it a dispatcher of its own, which then
     * delivers the facts too, so that a test's virtual time sees them when it runs that dispatcher and not whenever a real thread
     * gets to them.
     */
    fun on(work: CoroutineDispatcher): DrainStart = if (work === blockingWork) this else DispatcherDrains(work)

    /** A [com.ditchoom.sansio.Recorder]'s hand-over: its [job] runs here, never on the thread that recorded. */
    override fun run(job: () -> Unit) {
        scope.launch { job() }
    }
}

/** Each observer lane's drain on [work], a simulation's dispatcher; what an observer throws goes to the uncaught route of the thread that runs it, as on [ObserverDrains]. */
private class DispatcherDrains(
    work: CoroutineDispatcher,
) : DrainStart {
    private val scope =
        CoroutineScope(
            SupervisorJob() + work + CoroutineName("observer") +
                CoroutineExceptionHandler { _, thrown -> uncaughtOnThisThread(thrown) },
        )

    override fun start(lane: ObserverLane) {
        scope.launch { lane.drain() }
    }
}

/** Hands [failure] to this thread's uncaught route: the JVM's uncaught-exception handler, Native's unhandled hook. */
internal expect fun uncaughtOnThisThread(failure: Throwable)

/** Names the links events are about, process-wide: `tcp#1`, `quic#2`. Called only when an observer watches. */
@EngineApi
object LinkNames {
    private val next = AtomicLong(1L)

    fun next(kind: String): Where.Link = Where.Link("$kind#${next.fetchAndIncrement()}")
}

/** What a connect race tells about its attempts; [Off] when nobody records the connect. */
@InternalSocketApi
interface AttemptLog {
    /** An attempt at [candidate] began. */
    fun started(candidate: Any?)

    /** The attempt at [candidate] came to [result]. */
    fun ended(
        candidate: Any?,
        result: AttemptResult,
    )

    object Off : AttemptLog {
        override fun started(candidate: Any?) = Unit

        override fun ended(
            candidate: Any?,
            result: AttemptResult,
        ) = Unit
    }
}

/** A candidate of a race that is not an [IpAddress] dialled on the connect's port: the address and port it dials. */
@InternalSocketApi
interface DialTarget {
    val dialAddress: IpAddress
    val dialPort: Int
}

/**
 * One observed connect: carried in the connect's coroutine context so resolving, racing and the handshake each tell
 * their phase as it starts and ends, and the connect its summary at the end. Made only when an observer watches.
 */
@InternalSocketApi
class ConnectRecorder(
    private val watch: Watch.On,
    /** The link the connect's events name. */
    val at: Where.Link,
    /** The port an [IpAddress] candidate is dialled on. */
    private val port: Int,
    /** Whether a TLS handshake follows the race's winner. */
    private val tlsFollows: Boolean,
    /** The clocks the connect's phases and summary are timed on. */
    clocks: Clocks = Clocks.System,
    /** The facts of the layer this connect belongs to: [LinkFacts.OfTcp] unless a layer above says its own. */
    private val facts: LinkFacts = LinkFacts.OfTcp,
) : AbstractCoroutineContextElement(Key),
    AttemptLog {
    companion object Key : CoroutineContext.Key<ConnectRecorder>

    private val began: TimeMark = clocks.marks.markNow()
    private val startedAt: Instant = clocks.wall.now()
    private val phases = AtomicReference(emptyList<ConnectPhase>())
    private val starts = AtomicReference(emptyList<Started>())

    private class Started(
        val attempt: Dialled,
        val since: Duration,
    )

    /** An attempt's address and port, from a race candidate: an [IpAddress] on the connect's port, or a [DialTarget]. */
    private data class Dialled(
        val address: IpAddress,
        val port: Int,
    ) {
        companion object {
            fun of(
                candidate: Any?,
                port: Int,
            ): Dialled? =
                when (candidate) {
                    is SocketAddress -> Dialled(candidate.ip, candidate.port.number)
                    is DialTarget -> Dialled(candidate.dialAddress, candidate.dialPort)
                    is IpAddress -> Dialled(candidate, port)
                    else -> null
                }
        }
    }

    private val won = AtomicReference<Winner>(Winner.None)

    private sealed interface Winner {
        object None : Winner

        /** The winning attempt began [began] into the connect and connected [connected] into it. */
        class At(
            val began: Duration,
            val connected: Duration,
        ) : Winner
    }

    private fun now(): Duration = began.elapsedNow()

    private fun instant(since: Duration): Instant = startedAt + since

    /** The watch the connect tells, so a layer running on it tells its own facts to the same routes. */
    val told: Watch.On get() = watch

    private fun tell(event: Fact) = watch.offer(event)

    private fun add(phase: ConnectPhase) {
        while (true) {
            val seen = phases.load()
            if (phases.compareAndSet(seen, seen + phase)) break
        }
        tell(facts.phaseEnded(phase, at))
    }

    /** Resolving [host] began; the answer goes to [resolved]. */
    fun resolving(host: String): Duration {
        val since = now()
        tell(facts.phaseStarted(PhaseKind.Resolve(host), instant(since), at))
        return since
    }

    /** [host] is looked up as the system does it, though the connect may use only [networks]. */
    fun lookedUpOffChoice(
        host: String,
        networks: AllowedNetworks,
    ) = tell(LookedUpOffChoice(host, networks, at))

    fun resolved(
        host: String,
        addresses: List<IpAddress>,
        since: Duration,
    ) = add(ConnectPhase.Resolve(host, addresses, instant(since), now() - since))

    override fun started(candidate: Any?) {
        val attempt = Dialled.of(candidate, port) ?: return
        val since = now()
        while (true) {
            val seen = starts.load()
            if (starts.compareAndSet(seen, seen + Started(attempt, since))) break
        }
        tell(facts.phaseStarted(PhaseKind.Attempt(attempt.address, attempt.port), instant(since), at))
    }

    override fun ended(
        candidate: Any?,
        result: AttemptResult,
    ) {
        val attempt = Dialled.of(candidate, port) ?: return
        val began = starts.load().last { it.attempt == attempt }.since
        val now = now()
        add(ConnectPhase.Attempt(attempt.address, attempt.port, result, instant(began), now - began))
        if (result is AttemptResult.Won && won.compareAndSet(Winner.None, Winner.At(began, now)) && tlsFollows) {
            tell(facts.phaseStarted(PhaseKind.Tls, instant(now), at))
        }
    }

    /** The connect answered a connection carrying [tls]: the TLS phase after the winning attempt, if one ran, then [Connected]. */
    fun connected(tls: Tls) {
        when (val winner = won.load()) {
            is Winner.At -> if (tls is Tls.Negotiated) add(ConnectPhase.Tls(tls, instant(winner.connected), now() - winner.connected))
            Winner.None -> Unit
        }
        tell(facts.connected(timing(), tls, at))
    }

    /** The QUIC handshake that won: its phase, the winning attempt's span. */
    fun handshook() {
        when (val winner = won.load()) {
            is Winner.At -> add(ConnectPhase.Handshake(instant(winner.began), winner.connected - winner.began))
            Winner.None -> Unit
        }
    }

    /** Something of this connect has been waited on for [after], for [what]. */
    fun stillWaiting(
        what: WaitKind,
        after: Duration,
    ) = tell(facts.stillWaiting(what, after, at))

    /** The connect failed with [failure]. */
    fun failed(failure: Failure) = tell(facts.failed(failure, timing(), at))

    /** The timing so far: for a QUIC connect, whose summary event is its own. */
    fun timing(): ConnectTiming = ConnectTiming(startedAt, now(), phases.load())
}

/** The [AttemptLog] of the connect this coroutine runs, or [AttemptLog.Off]. */
@InternalSocketApi
fun CoroutineContext.attemptLog(): AttemptLog = this[ConnectRecorder] ?: AttemptLog.Off

/**
 * The once-only end of an observed link: [arm]ed once the connection is up with what its [Ended] needs, [end]ed once,
 * by whichever of its close or its handler's throw comes first.
 */
internal class LinkEnd(
    private val marks: TimeSource,
    private val facts: LinkFacts = LinkFacts.OfTcp,
) {
    private val state = AtomicReference<State>(State.Unarmed)

    private sealed interface State {
        object Unarmed : State

        class Armed(
            val watch: Watch.On,
            val at: Where.Link,
            val since: TimeMark,
        ) : State

        object Told : State
    }

    /** Any thread, once: the link's end will be told to [watch]'s observer as about [at]. */
    fun arm(
        watch: Watch,
        at: Where.Link,
    ) {
        if (watch is Watch.On) state.compareAndSet(State.Unarmed, State.Armed(watch, at, marks.markNow())).let { }
    }

    /** Tells the fact [make] builds about this link when it is armed and not ended yet: nothing is built otherwise. */
    fun tell(make: (Where.Link) -> Fact) {
        val armed = state.load()
        if (armed is State.Armed) armed.watch.offer(make(armed.at))
    }

    /** Tells the link's end, once: [end] after [bytesIn] read and [bytesOut] sent. Nothing when unarmed or told. */
    fun end(
        end: End,
        bytesIn: Long,
        bytesOut: Long,
        peakUnsent: Long = 0L,
    ) {
        val armed = state.load()
        if (armed is State.Armed && state.compareAndSet(armed, State.Told)) {
            armed.watch.offer(
                facts.ended(end, LinkTotals(bytesIn.bytes, bytesOut.bytes, peakUnsent.bytes), armed.since.elapsedNow(), armed.at),
            )
        }
    }
}

/** For modules above: the one value an event's constructor makes that is this module's. */
@InternalSocketApi
object SocketEvents {
    fun lost(failure: Failure): AttemptResult = AttemptResult.Lost(failure)

    fun stream(id: Long): StepSite = StepSite.Stream(id)

    /** A TCP connection's [Defect]: a QUIC one's is its own layer's. */
    fun defect(
        cause: Throwable,
        at: Where,
    ): Fact = Defect(cause, at)
}
