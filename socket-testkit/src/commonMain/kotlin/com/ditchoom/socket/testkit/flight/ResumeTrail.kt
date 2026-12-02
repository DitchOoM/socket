package com.ditchoom.socket.testkit.flight

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** The resumes and suspensions of every coroutine under one recorded test body, where the platform can follow them. */
internal interface ResumeTrail {
    /** What the body's context gains so that every coroutine launched under it records into this trail. */
    val element: CoroutineContext

    /** The trail as a failure writes it, each coroutine's job state read now. */
    fun dump(): ResumesDump

    /** Stops recording: what came before stays, and what the body's cancellation does after is not kept. */
    fun freeze()
}

/** How many events a body's ring keeps unless its context holds a [ResumeTrailEvents]. */
internal const val DEFAULT_TRAIL_EVENTS = 4096

/**
 * How many resumes and suspensions a recorded body's ring keeps, given in the context passed to `recordedBlocking` or
 * [recordedTest]: a body whose coroutines resume thousands of times a second needs more than the default 4096 to hold
 * the seconds before its failure. Each event takes about 40 bytes.
 */
class ResumeTrailEvents(
    val events: Int,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ResumeTrailEvents>
}

/** The ring size [context] asks for, at least one event. */
internal fun trailEventsOf(context: CoroutineContext): Int =
    when (val asked = context[ResumeTrailEvents]) {
        null -> DEFAULT_TRAIL_EVENTS
        else -> asked.events.coerceAtLeast(1)
    }

/** A recorded body's trail, as a failure writes it. */
internal sealed interface ResumesDump {
    /** [text]: per coroutine, its events in order and its last one. */
    class Taken(
        val text: String,
    ) : ResumesDump

    /** No coroutine but the body's own ran. */
    data object Empty : ResumesDump

    /** Nothing was followed, for [reason]. */
    class Unavailable(
        val reason: String,
    ) : ResumesDump
}

/** A trail that follows nothing, for [reason]. */
internal class NoTrail(
    private val reason: String,
) : ResumeTrail {
    override val element: CoroutineContext get() = EmptyCoroutineContext

    override fun dump(): ResumesDump = ResumesDump.Unavailable(reason)

    override fun freeze() = Unit
}

/**
 * A trail of [events] for the recorded body about to run: a ring where this platform has thread context elements and
 * the run asks for one.
 */
internal expect fun startResumeTrail(events: Int): ResumeTrail
