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

    fun freeze()
}

class ResumeTrailEvents(
    val events: Int,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ResumeTrailEvents>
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

/** A trail for the recorded body about to run: a ring where this platform has thread context elements and the run asks for one. */
internal expect fun startResumeTrail(): ResumeTrail
