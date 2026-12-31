@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dialed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How a connect paces its attempts across the addresses a name resolved to. */
sealed interface ConnectPacing {
    /** One attempt at a time: the next starts only once the previous one has failed. */
    data object Sequential : ConnectPacing

    /**
     * Every candidate at once. RFC 8305 §5 staggers so a race costs at most one extra connection per
     * delay, which is the right trade when the candidates are one server's addresses. It is the wrong
     * trade when the first packet to each candidate is doing work of its own: a peer-to-peer connect
     * sends to every candidate simultaneously so each NAT sees an outbound packet before the peer's
     * arrives, and a stagger would delay exactly the punches it depends on.
     */
    data object Simultaneous : ConnectPacing

    /**
     * RFC 8305 §5. The next attempt starts [attemptDelay] after the previous one unless that one has
     * already completed, a failure starts the next at once, the first success wins, and every other
     * attempt is cancelled. One that completes after losing is closed, never leaked.
     *
     * The delay is within RFC 8305 section 5's bounds, [MIN] (10 ms) to [MAX] (2 s): below the lower bound the stagger
     * becomes a flood, above the upper one the fallback never comes in time. A value outside them is refused by [of], not
     * adjusted. [Simultaneous] is the one pacing outside the RFC.
     */
    @Value
    class Staggered private constructor(
        val attemptDelay: Duration,
    ) : ConnectPacing {
        /** What [of] made: the pacing, or the refusal of a delay outside RFC 8305 section 5's bounds. */
        sealed interface Made {
            /** [pacing] is the pacing asked for. */
            @Value
            class Ok(
                val pacing: Staggered,
            ) : Made

            /**
             * The delay was below [MIN]; [given] is what was asked for. Below it the stagger becomes a flood; [Simultaneous]
             * starts every attempt at once.
             */
            @Value
            class TooShort(
                val given: Duration,
            ) : Made

            /** The delay was above [MAX]; [given] is what was asked for. Above it the fallback never comes in time; [Sequential] waits for a failure instead. */
            @Value
            class TooLong(
                val given: Duration,
            ) : Made
        }

        companion object {
            /** RFC 8305 section 5's Minimum Connection Attempt Delay. */
            val MIN: Duration = 10.milliseconds

            /** RFC 8305 section 5's Maximum Connection Attempt Delay. */
            val MAX: Duration = 2.seconds

            /** The RFC's recommended Connection Attempt Delay. */
            val RECOMMENDED: Staggered = Staggered(250.milliseconds)

            /** The pacing of [attemptDelay], or [Made.TooShort] or [Made.TooLong]. */
            fun of(attemptDelay: Duration): Made =
                when {
                    attemptDelay < MIN -> Made.TooShort(attemptDelay)
                    attemptDelay > MAX -> Made.TooLong(attemptDelay)
                    else -> Made.Ok(Staggered(attemptDelay))
                }
        }
    }
}

/** What one attempt's failure means for the others. */
sealed interface AttemptVerdict {
    /** This address did not answer; another may. */
    data object TryOthers : AttemptVerdict

    /** The failure is about the peer, not the path: no other address can do better, and the race ends with it. */
    data object Fatal : AttemptVerdict

    companion object {
        /**
         * [Fatal] recurs on every address: a definitely bad certificate, and a choice of networks that cannot be made here. A network that is only not
         * here may be another one for the next address's family. Any other failure is [TryOthers].
         */
        fun of(error: Throwable): AttemptVerdict {
            if (error !is TransportException) return TryOthers
            val failure = error.failure
            return when {
                failure.kind is FailureKind.NotSecure -> Fatal
                failure is TransportFailure.Connect.NoAllowedNetwork && failure.why != NetworkRefusal.NoneIsHere -> Fatal
                else -> TryOthers
            }
        }
    }
}

/**
 * One connect over [candidates] under [pacing]; [dialedOf] says where a candidate's failure happened. [attempt] opens one connection to one candidate and
 * owns its own cleanup on failure or cancellation; [verdict] says whether a failure ends the race;
 * [close] releases a connection that completed after the race was decided, and its own failure
 * never costs the winner. The first success is the answer; the last failure is the error, and an address a [DialCheck] refused
 * is the error only when every one was: a refusal never hides what dialing an allowed address came to.
 *
 * Every attempt that has not completed when the race is decided is cancelled, and one that completes
 * anyway is handed to [close] — so an attempt is either the answer, closed, or cancelled, and there
 * is no fourth thing for a connection to be.
 *
 * Shared among the transports because the QUIC handshake races the same way a TCP connect does: it is the same mechanism
 * over a different attempt, and a second copy of it would be a second set of lifetime bugs.
 */
@InternalSocketApi
suspend fun <C, T> connectRace(
    candidates: List<C>,
    dialedOf: (C) -> Dialed,
    pacing: ConnectPacing,
    verdict: (Throwable) -> AttemptVerdict,
    close: suspend (T) -> Unit,
    attempt: suspend (C) -> T,
): T {
    require(candidates.isNotEmpty()) { "a connect needs at least one address" }
    return when (pacing) {
        ConnectPacing.Sequential -> firstReachable(candidates, dialedOf, verdict, attempt)
        // Zero delay is the simultaneous case exactly: the pacer's per-attempt wait returns at once,
        // so the loop launches every candidate in one pass without any of them having started.
        ConnectPacing.Simultaneous -> staggered(candidates, dialedOf, Duration.ZERO, verdict, close, attempt)
        is ConnectPacing.Staggered -> staggered(candidates, dialedOf, pacing.attemptDelay, verdict, close, attempt)
    }
}

/**
 * One attempt per candidate, in order. A cancelled scope leaves at once; a single attempt's own
 * deadline does not.
 */
@OptIn(InternalSocketApi::class)
internal suspend fun <C, T> firstReachable(
    candidates: List<C>,
    dialedOf: (C) -> Dialed,
    verdict: (Throwable) -> AttemptVerdict,
    attempt: suspend (C) -> T,
): T {
    val log = currentCoroutineContext().attemptLog()
    val attempts = candidates.iterator()
    val failures = ArrayList<Throwable>(candidates.size)
    while (true) {
        val candidate = attempts.next()
        log.started(candidate)
        try {
            return attempt(candidate).also { log.ended(candidate, AttemptResult.Won) }
        } catch (e: Throwable) {
            log.ended(candidate, lostOrCancelled(e, dialedOf(candidate)))
            currentCoroutineContext().ensureActive()
            if (verdict(e) is AttemptVerdict.Fatal) throw e
            failures += e
            if (!attempts.hasNext()) throw failures.told()
        }
    }
}

/**
 * The failure a race whose every attempt failed is told as: the last of a dial that was made; when none was, the last check that did not
 * answer in time, as another try may do better; else the last refusal.
 */
private fun List<Throwable>.told(): Throwable = asReversed().maxBy { it.reached() }

/** How far an attempt that failed got. */
private enum class Reached { Refused, Unanswered, Dialled }

private fun Throwable.reached(): Reached =
    when {
        this !is TransportException -> Reached.Dialled
        failure is TransportFailure.Connect.NotAllowed || failure is TransportFailure.Connect.NoAllowedNetwork -> Reached.Refused
        failure is TransportFailure.Timeout.CheckingAddress -> Reached.Unanswered
        else -> Reached.Dialled
    }

/** What an attempt that threw [e] came to: cancelled when its coroutine was, else lost with the dial's failure. */
private suspend fun lostOrCancelled(
    e: Throwable,
    dialed: Dialed,
): AttemptResult = if (!currentCoroutineContext().isActive) AttemptResult.Cancelled else AttemptResult.Lost(dialEnd(e, dialed))

/**
 * What the network said about one attempt of a [ConnectPacing.Staggered] race, as the attempt's own coroutine context carries
 * it: an attempt reads it with `currentCoroutineContext()[AttemptHint]`.
 *
 * A hint is not a failure. An ICMP port-unreachable can be forged, and a port that refuses now may answer a moment later, so
 * [portUnreachable] never ends the attempt that heard it: it only starts the next address now, where the race would have waited
 * out the attempt delay. With no address left to start it changes nothing: the attempt keeps its own time limit, which is why a
 * connect to one closed port ends in a timeout and not in a refusal.
 */
@InternalSocketApi
class AttemptHint(
    private val hurried: CompletableDeferred<Unit>,
) : AbstractCoroutineContextElement(Key) {
    /** The network answered this attempt's datagrams with port unreachable. Any thread, any number of times. */
    fun portUnreachable() {
        hurried.complete(Unit)
    }

    /** Completes once [portUnreachable] was called. */
    val hurry: CompletableDeferred<Unit> get() = hurried

    companion object Key : CoroutineContext.Key<AttemptHint>
}

/** Why the pacer stopped waiting on an attempt: it ended with [Done.outcome], or the network hinted its address is closed. */
private sealed interface Paused<out T> {
    class Done<T>(
        val outcome: Outcome<T, Failure>,
    ) : Paused<T>

    data object Hinted : Paused<Nothing>
}

private sealed interface Outcome<out T, Failure> {
    data class Connected<T>(
        val value: T,
    ) : Outcome<T, Failure>

    data class Failed(
        val cause: Throwable,
    ) : Outcome<Nothing, Failure>
}

@OptIn(InternalSocketApi::class)
private suspend fun <C, T> staggered(
    candidates: List<C>,
    dialedOf: (C) -> Dialed,
    attemptDelay: Duration,
    verdict: (Throwable) -> AttemptVerdict,
    close: suspend (T) -> Unit,
    attempt: suspend (C) -> T,
): T {
    val winner = CompletableDeferred<T>()
    return try {
        decided(winner, candidates, dialedOf, attemptDelay, verdict, close, attempt)
    } catch (e: CancellationException) {
        // The race was decided and then its caller cancelled: the scope throws and drops the answer, so the connection that won
        // is closed here, or nobody would.
        if (winner.isCompleted && !winner.isCancelled) {
            @OptIn(ExperimentalCoroutinesApi::class)
            val won = winner.getCompleted()
            withContext(NonCancellable) { runCatching { close(won) } }
        }
        throw e
    }
}

@OptIn(InternalSocketApi::class)
private suspend fun <C, T> decided(
    winner: CompletableDeferred<T>,
    candidates: List<C>,
    dialedOf: (C) -> Dialed,
    attemptDelay: Duration,
    verdict: (Throwable) -> AttemptVerdict,
    close: suspend (T) -> Unit,
    attempt: suspend (C) -> T,
): T =
    coroutineScope {
        val log = currentCoroutineContext().attemptLog()
        // One slot per attempt, written once by that attempt: nothing here is shared between attempts.
        val outcomes = List(candidates.size) { CompletableDeferred<Outcome<T, Failure>>() }

        // The pacer: the next attempt after the delay, sooner once the previous one has failed, none
        // once one has connected.
        launch {
            for ((index, candidate) in candidates.withIndex()) {
                val hint = AttemptHint(CompletableDeferred())
                launch(hint) {
                    log.started(candidate)
                    val outcome =
                        try {
                            Outcome.Connected(attempt(candidate))
                        } catch (e: Throwable) {
                            log.ended(candidate, lostOrCancelled(e, dialedOf(candidate)))
                            currentCoroutineContext().ensureActive()
                            Outcome.Failed(e)
                        }
                    when (outcome) {
                        is Outcome.Connected ->
                            // Decided already, by another attempt or by a fatal failure: this one lost.
                            if (winner.complete(outcome.value)) {
                                log.ended(candidate, AttemptResult.Won)
                            } else {
                                log.ended(candidate, AttemptResult.Cancelled)
                                withContext(NonCancellable) {
                                    runCatching {
                                        reportingStall(WaitKind.LosingAttemptClose) { close(outcome.value) }
                                    }
                                }
                            }
                        is Outcome.Failed ->
                            if (verdict(outcome.cause) is AttemptVerdict.Fatal) winner.completeExceptionally(outcome.cause)
                    }
                    outcomes[index].complete(outcome)
                }
                // The delay ends at the attempt's failure, or at the network's hint that its address is closed.
                val early =
                    withTimeoutOrNull(attemptDelay) {
                        select<Paused<T>> {
                            outcomes[index].onAwait { Paused.Done(it) }
                            hint.hurry.onAwait { Paused.Hinted }
                        }
                    }
                if (early is Paused.Done && early.outcome is Outcome.Connected) break
            }
        }

        // Exhaustion: every attempt failed, and the last failure is the error.
        launch {
            val failures =
                outcomes.map { outcome ->
                    when (val decided = outcome.await()) {
                        is Outcome.Connected -> return@launch
                        is Outcome.Failed -> decided.cause
                    }
                }
            winner.completeExceptionally(failures.told())
        }

        try {
            winner.await()
        } finally {
            coroutineContext.cancelChildren()
        }
    }
