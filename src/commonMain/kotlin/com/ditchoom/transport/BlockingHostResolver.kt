@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * A [HostResolver] over a platform lookup that blocks its thread (`getaddrinfo`, `InetAddress.getAllByName`), which a caller can still
 * cancel.
 *
 * Neither call can be interrupted: a thread inside it stays there until the system's resolver answers, which with a DNS server that is
 * gone takes 20 to 80 seconds, longer than a connect waits. So the lookup runs in a scope of its own on [threads] and its callers only
 * await it: a cancelled caller leaves at once, and the lookup finishes in the background.
 *
 * Callers that ask for one name on one network while its lookup runs share it, so a name that does not answer holds one thread however
 * often it is asked for. [networkNow] tells the networks apart: a lookup that is stuck on a network the device has left does not answer
 * for the next one. At most [LOOKUP_THREADS] names are looked up at once; a caller with a [NameWait] is told when its name never was.
 */
internal class BlockingHostResolver(
    private val threads: CoroutineContext,
    private val networkNow: suspend () -> AskedOn,
    private val lookup: (name: Host.Name) -> Resolution,
) : HostResolver {
    private val underWay = AtomicReference(emptyMap<Question, SharedLookup>())

    override suspend fun resolve(name: Host.Name): Resolution {
        val shared = joined(Question(name, networkNow()))
        currentCoroutineContext()[NameWait]?.waitsFor(shared)
        try {
            return shared.answer.await()
        } catch (e: CancellationException) {
            shared.left()
            throw e
        }
    }

    /** The lookup that answers [question]: the one under way, or one that is queued for a thread now. */
    internal fun joined(question: Question): SharedLookup {
        while (true) {
            val now = underWay.load()
            now[question]?.let { if (it.joined()) return it }
            val fresh = SharedLookup()
            if (underWay.compareAndSet(now, now + (question to fresh))) {
                CoroutineScope(threads).launch { answer(question, fresh) }
                return fresh
            }
        }
    }

    /** On a lookup thread: a lookup whose callers all left while it was queued is never made. */
    private fun answer(
        question: Question,
        shared: SharedLookup,
    ) {
        if (!shared.begun()) return over(question, shared)
        val answer = runCatching { lookup(question.name) }
        // Before anyone hears the answer: a caller that asks after it gets a lookup of its own.
        over(question, shared)
        answer.fold(shared.answer::complete, shared.answer::completeExceptionally).let { }
    }

    private fun over(
        question: Question,
        shared: SharedLookup,
    ) {
        while (true) {
            val now = underWay.load()
            if (now[question] !== shared || underWay.compareAndSet(now, now - question)) return
        }
    }

    internal data class Question(
        val name: Host.Name,
        val on: AskedOn,
    )
}

/** The network a name was asked on, as far as this device can tell it from another. */
internal sealed interface AskedOn {
    /**
     * The default network, on which this device sends to a public address of each family from [sources]: none without a network. Another
     * network gives it another address, so callers before and after a move do not share a lookup.
     */
    data class DefaultNetwork(
        val sources: Set<IpAddress>,
    ) : AskedOn

    /** The system did not say. */
    data object Unseen : AskedOn

    companion object {
        /** A public address of each family. A datagram connect towards one sends nothing: the system only picks the source address. */
        val towards: List<String> = listOf("8.8.8.8", "2000::")

        const val DNS_PORT: Int = 53
    }
}

/** One lookup and the callers that wait for it. */
internal class SharedLookup {
    val answer = CompletableDeferred<Resolution>()
    private val state = AtomicReference<State>(State.Queued(callers = 1))

    /** Takes one more caller; false when the last one left before the lookup began, so it will never be made. */
    fun joined(): Boolean = moved { if (it is State.Queued) State.Queued(it.callers + 1) else it } != State.Dropped

    /** A caller stops waiting. */
    fun left() {
        moved {
            when (it) {
                is State.Queued -> if (it.callers == 1) State.Dropped else State.Queued(it.callers - 1)
                State.Asked, State.Dropped -> it
            }
        }
    }

    /** A thread is there: whether the lookup is to be made. */
    fun begun(): Boolean = moved { if (it is State.Queued) State.Asked else it } == State.Asked

    /** What a caller whose time is up is told. */
    fun unanswered(): ResolveFailure =
        when (state.load()) {
            State.Asked -> ResolveFailure.TimedOut
            is State.Queued, State.Dropped -> ResolveFailure.NotAsked
        }

    private inline fun moved(to: (State) -> State): State {
        while (true) {
            val now = state.load()
            val next = to(now)
            if (next === now || state.compareAndSet(now, next)) return next
        }
    }

    private sealed interface State {
        class Queued(
            val callers: Int,
        ) : State

        data object Asked : State

        data object Dropped : State
    }
}

/** One caller's bounded wait for a name: a resolver that queues its lookups says here which one the caller waits for. */
internal class NameWait : AbstractCoroutineContextElement(NameWait) {
    private val waited = AtomicReference<() -> ResolveFailure>({ ResolveFailure.TimedOut })

    fun waitsFor(lookup: SharedLookup) {
        waited.store(lookup::unanswered)
    }

    /** Why there is no answer, once the wait has ended without one. */
    fun unanswered(): ResolveFailure = waited.load()()

    companion object : CoroutineContext.Key<NameWait>
}

/**
 * How many names a blocking resolver looks up at once. A thread is made when a lookup needs one and given back afterwards. Chromium allows
 * 64 (it found no router left that more than 6 questions at once would break) and OkHttp 64 calls; fewer do here, as callers of one name
 * share its lookup, and each may hold its thread for over a minute.
 */
internal const val LOOKUP_THREADS = 16
